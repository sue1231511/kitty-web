//! 只认「已经选好的那一台」的通信管理器：不后台扫描、不自动去连旁边的设备。
use buttplug_core::{ButtplugResultFuture, errors::ButtplugDeviceError};
use buttplug_server::device::hardware::communication::{
    HardwareCommunicationManager as Comm, HardwareCommunicationManagerBuilder as Builder,
    HardwareCommunicationManagerEvent as Event,
};
use tokio::sync::mpsc::Sender;

pub(crate) struct Single(Option<Event>);
impl Single {
    /// 只认这一台：扫描一开始就把它报上去。
    pub(crate) fn found(event: Event) -> Self { Single(Some(event)) }
    /// 没有设备可报、只负责说「扫描结束了」的那一个：本机 Intiface 入口没连设备时用。
    pub(crate) fn idle() -> Self { Single(None) }
}
struct OneShot(Sender<Event>, Option<Event>);
impl Builder for Single {
    fn finish(&mut self, tx: Sender<Event>) -> Box<dyn Comm> { Box::new(OneShot(tx, self.0.take())) }
}
impl Comm for OneShot {
    fn name(&self) -> &'static str { "SelectedAndroidBLE" }
    fn can_scan(&self) -> bool { self.1.is_some() }
    fn start_scanning(&mut self) -> ButtplugResultFuture {
        let tx = self.0.clone();
        let event = self.1.take();
        Box::pin(async move {
            if let Some(event) = event {
                tx.send(event).await.map_err(|_| ButtplugDeviceError::DeviceConnectionError("进程内设备服务连接失败".into()))?;
            }
            let _ = tx.send(Event::ScanningFinished).await;
            Ok(())
        })
    }
    fn stop_scanning(&mut self) -> ButtplugResultFuture { Box::pin(async { Ok(()) }) }
}
