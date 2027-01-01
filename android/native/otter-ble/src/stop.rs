//! The upstream device task coalesces repeated zeroes, ignores I/O errors and
//! acknowledges after 1 s even if the write is still pending. Use it as an
//! encoder only. Never treat a client Ok as a transport acknowledgement.
use crate::BleResult;
use buttplug_client::ButtplugClientDevice;
use buttplug_core::{errors::ButtplugDeviceError, message::OutputType};
use buttplug_server::device::hardware::{
    HardwareEvent, HardwareInternal, HardwareReadCmd, HardwareReading, HardwareSubscribeCmd,
    HardwareUnsubscribeCmd, HardwareWriteCmd,
};
use buttplug_server_device_config::Endpoint;
use futures::future::BoxFuture;
use std::sync::{Arc, Mutex, atomic::{AtomicBool, AtomicU64, Ordering}};
use tokio::sync::{broadcast, Mutex as Serial};
use buttplug_server::{device::ServerDeviceManager, message::spec_enums::ButtplugCheckedClientMessageV4};
use buttplug_core::message::StopCmdV4;

#[derive(Default)]
struct Lane {
    // One admission lock across all bridge connections; one writer across protocol and verified stop.
    stops: Serial<()>,
    commands: Serial<()>,
    writer: Serial<()>,
    epoch: AtomicU64,
    closed: AtomicBool,
}

impl Lane {
    fn epoch(&self) -> u64 { self.epoch.load(Ordering::SeqCst) }
    fn accepts(&self, epoch: u64) -> bool {
        epoch % 2 == 0 && self.epoch() == epoch && !self.closed.load(Ordering::SeqCst)
    }
}

struct Barrier(Arc<Lane>);
impl Drop for Barrier {
    fn drop(&mut self) { self.0.epoch.fetch_add(1, Ordering::SeqCst); }
}

// Only exact Lovense zero frames are replayable. A partial set of motor
// commands, unknown protocol, direction toggle, or empty stop fails closed.
fn valid_batch(outputs: &[OutputType], packets: &[&[u8]]) -> bool {
    use OutputType::{Constrict, Oscillate, Rotate, Vibrate};
    if outputs.is_empty() || packets.is_empty() {
        return false;
    }
    let has = |data: &[u8]| packets.contains(&data);
    let count = outputs.len();
    let vibrators = outputs.iter().filter(|&&t| t == Vibrate || t == Oscillate).count();
    match count {
        1 => packets.len() == 1 && vibrators == 1 && (has(b"Vibrate:0;") || has(b"Mply:0:0;")),
        2 if packets.len() == 2 && vibrators == 2 => has(b"Vibrate1:0;") && has(b"Vibrate2:0;"),
        2 if packets.len() == 2 && outputs.contains(&Vibrate) => {
            has(b"Vibrate:0;") && ((outputs.contains(&Rotate) && has(b"Rotate:0;"))
                || (outputs.contains(&Constrict) && has(b"Air:Level:0;")))
        }
        3 if packets.len() == 1 && vibrators >= 2 => has(b"Mply:0:0:0;"),
        _ => false,
    }
}

type Io<T = ()> = BoxFuture<'static, Result<T, ButtplugDeviceError>>;

// Protocol code only sees this HardwareInternal. Normal output goes through to the device
// (the local Intiface entry needs it); only the session itself writes the verified stop frames.
// No arbitrary write is exposed to JNI.
#[derive(Clone)]
pub struct Gate {
    transport: Arc<dyn HardwareInternal>,
    captured: Arc<Mutex<Option<Vec<HardwareWriteCmd>>>>,
    lane: Arc<Lane>,
}

impl Gate {
    pub fn new(transport: Arc<dyn HardwareInternal>) -> Self {
        Self { transport, captured: Arc::default(), lane: Arc::default() }
    }

    pub async fn encode(&self, device: &ButtplugClientDevice, manager: Arc<ServerDeviceManager>) -> BleResult<StopPlan> {
        use OutputType::{Constrict, Oscillate, Rotate, Vibrate};
        const UNSAFE: &str = "此型号尚无可验证的完整停止指令";
        let mut outputs = Vec::new();
        for feature in device.device_features().values().map(|f| f.feature()) {
            if !feature.contains_any_output() { continue; }
            outputs.push([Vibrate, Oscillate, Rotate, Constrict].into_iter()
                .find(|&t| feature.contains_output(t)).ok_or(UNSAFE)?);
        }
        *self.captured.lock().unwrap() = Some(Vec::new());
        let result = device.stop_features(false, true).await;
        let frames = self.captured.lock().unwrap().take().ok_or(UNSAFE)?;
        result.map_err(|_| UNSAFE)?;
        let bytes: Vec<_> = frames.iter().map(|cmd| cmd.data().as_slice()).collect();
        if !valid_batch(&outputs, &bytes) { return Err(UNSAFE); }
        Ok(StopPlan { gate: self.clone(), frames: Arc::new(frames), manager, index: device.index() })
    }
}

impl HardwareInternal for Gate {
    fn write_value(&self, cmd: &HardwareWriteCmd) -> Io {
        if cmd.endpoint() == Endpoint::Tx && !cmd.command_id().is_empty() {
            if let Some(batch) = self.captured.lock().unwrap().as_mut() {
                batch.push(cmd.clone());
                return Box::pin(async { Ok(()) });
            }
            let lane = self.lane.clone();
            let epoch = lane.epoch();
            let transport = self.transport.clone();
            let cmd = cmd.clone();
            return Box::pin(async move {
                // Check at creation and again at dispatch. Do not even construct the
                // transport future before taking the lane: it may enqueue synchronously.
                if !lane.accepts(epoch) { return Ok(()) }
                let _writer = lane.writer.lock().await;
                if !lane.accepts(epoch) { return Ok(()) }
                transport.write_value(&cmd).await
            });
        }
        Box::pin(async { Err(ButtplugDeviceError::DeviceConnectionError("已拦截未授权的设备指令".into())) })
    }
    fn event_stream(&self) -> broadcast::Receiver<HardwareEvent> { self.transport.event_stream() }
    fn disconnect(&self) -> Io { self.transport.disconnect() }
    fn read_value(&self, cmd: &HardwareReadCmd) -> Io<HardwareReading> { self.transport.read_value(cmd) }
    fn subscribe(&self, cmd: &HardwareSubscribeCmd) -> Io { self.transport.subscribe(cmd) }
    fn unsubscribe(&self, cmd: &HardwareUnsubscribeCmd) -> Io { self.transport.unsubscribe(cmd) }
}

#[derive(Clone)]
pub struct StopPlan {
    gate: Gate,
    frames: Arc<Vec<HardwareWriteCmd>>,
    manager: Arc<ServerDeviceManager>,
    index: u32,
}

impl StopPlan {
    pub fn epoch(&self) -> u64 { self.gate.lane.epoch() }
    pub fn retire(&self) { self.gate.lane.closed.store(true, Ordering::SeqCst); }

    pub async fn admit(&self, epoch: u64) -> Option<tokio::sync::MutexGuard<'_, ()>> {
        let lane = &self.gate.lane;
        let guard = lane.commands.lock().await;
        lane.accepts(epoch).then_some(guard)
    }

    pub async fn write(&self) -> BleResult<()> {
        let lane = &self.gate.lane;
        // Close admission before waiting for an in-flight parse. Its queued siblings
        // and all frames already in the bridge carry the previous generation.
        let _stop = lane.stops.lock().await;
        lane.epoch.fetch_add(1, Ordering::SeqCst);
        let _barrier = Barrier(lane.clone());
        let _commands = lane.commands.lock().await;
        let _writer = lane.writer.lock().await;
        // Drain Buttplug's separate fire-and-forget queue with output suppressed.
        // This also clears per-feature dedupe and combined actuator state. Its ack
        // is not proof of a GATT write: always replay our verified batch below.
        let reset = StopCmdV4::new(Some(self.index), None, false, true);
        let _ = self.manager.parse_message(ButtplugCheckedClientMessageV4::StopCmd(reset)).await;
        let mut ok = !self.frames.is_empty();
        for frame in self.frames.iter() {
            ok &= self.gate.transport.write_value(frame).await.is_ok();
        }
        if ok { Ok(()) } else { Err("停止写入失败，请手动关闭设备") }
    }
}

#[test]
fn batch_requires_exact_coverage_and_no_active_fields() {
    use OutputType::{Constrict, Oscillate, Rotate, Vibrate};
    assert!(valid_batch(&[Vibrate], &[b"Vibrate:0;"]));
    assert!(valid_batch(&[Vibrate, Rotate], &[b"Rotate:0;", b"Vibrate:0;"]));
    assert!(valid_batch(&[Vibrate, Constrict], &[b"Vibrate:0;", b"Air:Level:0;"]));
    assert!(valid_batch(&[Vibrate, Vibrate, Rotate], &[b"Mply:0:0:0;"]));
    assert!(!valid_batch(&[Vibrate], &[]));
    assert!(!valid_batch(&[Vibrate, Vibrate], &[b"Vibrate1:0;"]));
    assert!(!valid_batch(&[Vibrate, Rotate], &[b"Vibrate:0;", b"RotateChange;"]));
    assert!(!valid_batch(&[Oscillate], &[b"Mply:0:20;"]));
    assert!(!valid_batch(&[Vibrate], &[b"DeviceType;"]));
}
