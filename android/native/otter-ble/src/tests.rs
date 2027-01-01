//! Exercise the real database, server, Lovense identification, stop encoder,
//! and in-process client. Only the GATT boundary is replaced; no radio access.
use super::*;
use buttplug_server::device::hardware::{HardwareEvent, HardwareInternal, HardwareReadCmd,
    HardwareReading, HardwareSubscribeCmd, HardwareUnsubscribeCmd, HardwareWriteCmd};
use futures::future::BoxFuture;
use buttplug_core::message::{ButtplugClientMessageV4, ButtplugMessageSpecVersion, OutputCmdV4,
    OutputCommand, OutputValue, RequestServerInfoV4};
use buttplug_server::message::ButtplugClientMessageVariant;
use std::sync::{Mutex, atomic::{AtomicBool, Ordering}};
use tokio::sync::{Semaphore, broadcast};

type Io<T = ()> = BoxFuture<'static, Result<T, ButtplugDeviceError>>;
struct Transport {
    events: broadcast::Sender<HardwareEvent>,
    writes: Mutex<Vec<Vec<u8>>>,
    /// The last command the protocol handed over, kept for its command ids.
    last: Mutex<Option<HardwareWriteCmd>>,
    ack: Arc<Semaphore>,
    fail: AtomicBool,
}
impl HardwareInternal for Transport {
    fn event_stream(&self) -> broadcast::Receiver<HardwareEvent> { self.events.subscribe() }
    fn disconnect(&self) -> Io { Box::pin(async { Ok(()) }) }
    fn subscribe(&self, _: &HardwareSubscribeCmd) -> Io { Box::pin(async { Ok(()) }) }
    fn unsubscribe(&self, _: &HardwareUnsubscribeCmd) -> Io { Box::pin(async { Ok(()) }) }
    fn read_value(&self, _: &HardwareReadCmd) -> Io<HardwareReading> { panic!("unexpected read") }
    fn write_value(&self, cmd: &HardwareWriteCmd) -> Io {
        assert_eq!(cmd.endpoint(), Endpoint::Tx);
        *self.last.lock().unwrap() = Some(cmd.clone());
        if cmd.data().as_slice() == b"DeviceType;" {
            self.events.send(HardwareEvent::Notification("AA:BB:CC:DD:EE:01".into(),
                Endpoint::Rx, b"P:1:ABCDEF;".to_vec())).unwrap();
            return Box::pin(async { Ok(()) });
        }
        self.writes.lock().unwrap().push(cmd.data().clone());
        let ack = self.ack.clone();
        let fail = self.fail.swap(false, Ordering::Relaxed);
        Box::pin(async move {
            ack.acquire().await.unwrap().forget();
            if fail { Err(ButtplugDeviceError::DeviceConnectionError("GATT".into())) } else { Ok(()) }
        })
    }
}

#[tokio::test]
async fn first_stop_and_repeated_stops_reach_both_motors_and_wait_for_gatt() {
    let radio = Arc::new(Transport {
        events: broadcast::channel(16).0, writes: Mutex::default(), last: Mutex::default(),
        ack: Arc::new(Semaphore::new(0)), fail: AtomicBool::new(false),
    });
    let mut link = Link::default();
    let gate = Gate::new(radio.clone());
    let dcm = load_protocol_configs(&None, &None, false).unwrap().finish().unwrap();
    let spec = Spec::BluetoothLE(BluetoothLESpecifier::new_from_device("LVS-P01", &HashMap::new(), &[]));
    let hw = Hardware::new("LVS-P01", "AA:BB:CC:DD:EE:01", &[Endpoint::Rx, Endpoint::Tx],
        &None, false, Box::new(gate.clone()));
    let model = timeout(Duration::from_secs(5), link.bind(dcm, spec, hw, gate.clone())).await.unwrap().unwrap();
    assert_eq!(model, "Lovense Edge");
    assert!(gate.write_value(&HardwareWriteCmd::new(&[], Endpoint::Tx, b"invalid".to_vec(), false)).await.is_err());
    assert!(radio.writes.lock().unwrap().is_empty());
    {
        let mut first = Box::pin(link.stop());
        assert!(futures::poll!(&mut first).is_pending());
        radio.ack.add_permits(1);
        assert!(futures::poll!(&mut first).is_pending());
        radio.ack.add_permits(1);
        first.await.unwrap();
    }
    radio.ack.add_permits(4);
    link.stop().await.unwrap();
    radio.fail.store(true, Ordering::Relaxed);
    assert!(link.stop().await.is_err());
    assert!(link.close().await);
    let writes = radio.writes.lock().unwrap();
    assert_eq!(writes.len(), 6);
    for pair in writes.chunks_exact(2) {
        assert!(pair.contains(&b"Vibrate1:0;".to_vec()));
        assert!(pair.contains(&b"Vibrate2:0;".to_vec()));
    }
}

#[test]
fn selection_rejects_malformed_addresses_and_ambiguous_advertisements() {
    #[cfg(target_os = "android")]
    assert_eq!(crate::android::parse_address("aa:bb:cc:dd:ee:ff").unwrap().to_string(), "AA:BB:CC:DD:EE:FF");
    #[cfg(target_os = "android")]
    for bad in ["", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "AA:BB:CC:DD:EE:F", "AABBCCDDEEFF"] {
        assert!(crate::android::parse_address(bad).is_none());
    }
    assert!(matches_lovense("LVS-P01", None, false));
    assert!(matches_lovense("", None, true));
    assert!(matches_lovense("", Some(&vec![255, 33, 8]), false));
    assert!(!matches_lovense("other", Some(&vec![255]), false));
    assert!(!matches_lovense("LVS-*", None, false));
}

/// The same identification as above, with GATT replies granted immediately.
async fn harness(radio: Arc<Transport>) -> (Link, Gate) {
    let mut link = Link::default();
    let gate = Gate::new(radio.clone());
    let dcm = load_protocol_configs(&None, &None, false).unwrap().finish().unwrap();
    let spec = Spec::BluetoothLE(BluetoothLESpecifier::new_from_device("LVS-P01", &HashMap::new(), &[]));
    let hw = Hardware::new("LVS-P01", "AA:BB:CC:DD:EE:01", &[Endpoint::Rx, Endpoint::Tx],
        &None, false, Box::new(gate.clone()));
    let model = timeout(Duration::from_secs(5), link.bind(dcm, spec, hw, gate.clone())).await.unwrap().unwrap();
    assert_eq!(model, "Lovense Edge");
    (link, gate)
}

async fn settle(radio: &Transport, reached: impl Fn(&[Vec<u8>]) -> bool) {
    timeout(Duration::from_secs(5), async {
        loop {
            let done = reached(&radio.writes.lock().unwrap());
            if done { break }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    }).await.expect("指令没有到达设备");
}

#[tokio::test]
async fn stop_drops_queued_output_and_new_commands_including_repeats_still_work() {
    let radio = Arc::new(Transport {
        events: broadcast::channel(16).0, writes: Mutex::default(), last: Mutex::default(),
        ack: Arc::new(Semaphore::new(64)), fail: AtomicBool::new(false),
    });
    let (mut link, gate) = harness(radio.clone()).await;
    // A second server on the shared devices is what a connected bridge talks to.
    let bridge = Arc::new(ButtplugServerBuilder::with_shared_device_manager(link.shared.clone().unwrap())
        .name("test bridge").finish().unwrap());
    let events = tokio::spawn({
        let bridge = bridge.clone();
        async move { let mut events = Box::pin(bridge.server_version_event_stream()); while events.next().await.is_some() {} }
    });
    let send = {
        let bridge = bridge.clone();
        move |message: ButtplugClientMessageV4| {
            let bridge = bridge.clone();
            async move { bridge.parse_message(ButtplugClientMessageVariant::V4(message)).await.is_ok() }
        }
    };
    assert!(send(ButtplugClientMessageV4::RequestServerInfo(
        RequestServerInfoV4::new("test", ButtplugMessageSpecVersion::Version4, 0))).await);
    let vibrate = || ButtplugClientMessageV4::OutputCmd(
        OutputCmdV4::new(0, 0, OutputCommand::Vibrate(OutputValue::new(10))));
    let run = b"Vibrate1:10;".to_vec();
    assert!(send(vibrate()).await);
    settle(&radio, |writes| writes.last() == Some(&run)).await;
    let ids: Vec<_> = radio.last.lock().unwrap().as_ref().unwrap().command_id().iter().cloned().collect();

    let plan = link.plan.clone().unwrap();
    let before = plan.epoch();
    assert!(plan.admit(before).await.is_some());
    // Upstream created this write before the stop; dispatching it afterwards must not reach the radio.
    let stale = gate.write_value(&HardwareWriteCmd::new(&ids, Endpoint::Tx, run.clone(), false));
    link.stop().await.unwrap();
    stale.await.unwrap();
    let run = vec![run, b"Vibrate1:0;".to_vec(), b"Vibrate2:0;".to_vec()];
    assert_eq!(*radio.writes.lock().unwrap(), run);
    // Commands the bridge queued before the stop are refused; later ones are admitted again.
    assert!(plan.admit(before).await.is_none());
    assert!(plan.admit(plan.epoch()).await.is_some());
    // The protocol still believes the motors are at 10: the same value must not be skipped as a repeat.
    assert!(send(vibrate()).await);
    let again = run[0].clone();
    settle(&radio, |writes| writes.len() == 4 && writes[3] == again).await;
    events.abort();
    assert!(link.close().await);
}

#[tokio::test]
async fn stop_waits_for_the_write_on_the_wire_and_drops_what_was_queued_behind_it() {
    let radio = Arc::new(Transport {
        events: broadcast::channel(16).0, writes: Mutex::default(), last: Mutex::default(),
        ack: Arc::new(Semaphore::new(0)), fail: AtomicBool::new(false),
    });
    let (mut link, gate) = harness(radio.clone()).await;
    let ids: Vec<_> = radio.last.lock().unwrap().as_ref().unwrap().command_id().iter().cloned().collect();
    let frame = |data: &[u8]| HardwareWriteCmd::new(&ids, Endpoint::Tx, data.to_vec(), false);
    let writes = || radio.writes.lock().unwrap().clone();
    let one = vec![b"Vibrate1:10;".to_vec()];
    let two = [one[0].clone(), b"Vibrate1:0;".to_vec()];
    let three = [two[0].clone(), two[1].clone(), b"Vibrate2:0;".to_vec()];

    let mut flight = Box::pin(gate.write_value(&frame(b"Vibrate1:10;")));
    assert!(futures::poll!(&mut flight).is_pending());
    assert_eq!(writes(), one);
    let queued = {
        let (gate, ids) = (gate.clone(), ids.clone());
        tokio::spawn(async move { gate.write_value(&HardwareWriteCmd::new(&ids, Endpoint::Tx,
            b"Vibrate2:10;".to_vec(), false)).await })
    };
    let mut stopping = Box::pin(link.stop());
    // The stop must not overtake the write already on the wire.
    assert!(futures::poll!(&mut stopping).is_pending());
    radio.ack.add_permits(1);
    flight.await.unwrap();
    // What waited behind that write belongs to the stopped generation and is dropped.
    queued.await.unwrap().unwrap();
    assert_eq!(writes(), one);
    assert!(futures::poll!(&mut stopping).is_pending());
    assert_eq!(writes(), two);
    radio.ack.add_permits(1);
    assert!(futures::poll!(&mut stopping).is_pending());
    assert_eq!(writes(), three);
    radio.ack.add_permits(1);
    stopping.await.unwrap();
    assert_eq!(writes(), three);
    // Nothing stays locked: a write created after the stop goes straight through.
    let mut fresh = Box::pin(gate.write_value(&frame(b"Vibrate2:10;")));
    assert!(futures::poll!(&mut fresh).is_pending());
    assert_eq!(writes().len(), 4);
    radio.ack.add_permits(1);
    fresh.await.unwrap();
    assert!(link.close().await);
}

#[test]
fn local_service_listens_only_while_started_and_closes_its_sockets_on_stop() {
    use std::io::{Read, Write};
    let service = crate::intiface::PORT;
    let status = |listening: bool| {
        let reply: serde_json::Value = serde_json::from_str(&crate::intiface::status()).unwrap();
        assert_eq!(reply["listening"], listening, "{reply}");
        assert_eq!(reply["port"], if listening { service } else { 0 }, "{reply}");
    };
    status(false);
    crate::intiface::start().unwrap();
    status(true);
    // A connection that never finishes its handshake still belongs to this start.
    let mut old = std::net::TcpStream::connect(("127.0.0.1", service)).expect("本机服务应接受回环连接");
    old.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    old.write_all(b"GET / HTTP/1.1\r\n").unwrap();
    crate::intiface::start().unwrap();
    status(true);
    let stopped = crate::intiface::stop();
    assert!(!serde_json::from_str::<serde_json::Value>(&stopped).unwrap()["listening"].as_bool().unwrap());
    assert!(std::net::TcpStream::connect(("127.0.0.1", service)).is_err(), "停止后端口必须让出来");
    let mut byte = [0u8; 1];
    assert_eq!(old.read(&mut byte).unwrap_or(0), 0, "停止必须关掉已经接下的连接");
    crate::intiface::start().unwrap();
    status(true);
    let mut again = std::net::TcpStream::connect(("127.0.0.1", service)).expect("再次启动后应能连上");
    again.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    crate::intiface::stop();
    status(false);
    assert_eq!(again.read(&mut byte).unwrap_or(0), 0);
    assert!(std::net::TcpStream::connect(("127.0.0.1", service)).is_err());
}
