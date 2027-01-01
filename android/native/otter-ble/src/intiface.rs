//! 本机 Intiface：只在显式启动后监听回环地址。一个监听线程拥有本次启动的所有连接。
use crate::{stop::StopPlan, ws::WebSocket};
use buttplug_core::message::serializer::{ButtplugMessageSerializer, ButtplugSerializedMessage};
use buttplug_server::{
  ButtplugServer, ButtplugServerBuilder,
  device::{ServerDeviceManager, ServerDeviceManagerBuilder},
  message::serializer::ButtplugServerJSONSerializer,
};
use buttplug_server_device_config::DeviceConfigurationManagerBuilder;
use futures::StreamExt;
use serde_json::json;
use std::{sync::{Arc, Mutex, MutexGuard}, thread::JoinHandle, time::Duration};
use tokio::{io::{AsyncRead, AsyncWrite}, net::TcpListener, sync::{mpsc, oneshot}, task::JoinSet, time::timeout};

pub const PORT: u16 = 12345;
#[derive(Clone)]
pub struct Bridge {
  pub manager: Arc<ServerDeviceManager>,
  pub plan: StopPlan,
}
static SHARED: Mutex<Option<Bridge>> = Mutex::new(None);
fn shared() -> MutexGuard<'static, Option<Bridge>> {
  SHARED.lock().unwrap_or_else(|e| e.into_inner())
}
pub fn publish(bridge: Bridge) { *shared() = Some(bridge); }
pub fn retract() {
  if let Some(bridge) = shared().take() { bridge.plan.retire(); }
}

struct Listener {
  cancel: oneshot::Sender<()>,
  thread: JoinHandle<()>,
}
static SERVICE: Mutex<Option<Listener>> = Mutex::new(None);
fn service() -> MutexGuard<'static, Option<Listener>> {
  SERVICE.lock().unwrap_or_else(|e| e.into_inner())
}

pub fn status() -> String {
  let service = service();
  let bound = service.as_ref().is_some_and(|s| !s.thread.is_finished());
  let mut status = json!({"listening": bound, "bound": bound, "port": if bound { PORT } else { 0 },
    "device": shared().is_some()});
  if !bound && service.is_some() { status["message"] = json!("本机服务已中断，请重新启动"); }
  status.to_string()
}

pub fn start() -> Result<(), &'static str> {
  let mut service = service();
  if service.as_ref().is_some_and(|s| !s.thread.is_finished()) { return Ok(()); }
  *service = None;
  *service = Some(Listener::bind(PORT)?);
  Ok(())
}

pub fn stop() -> String {
  let mut guard = service();
  if let Some(listener) = guard.take() { listener.shutdown(); }
  drop(guard);
  status()
}

impl Listener {
  fn bind(port: u16) -> Result<Self, &'static str> {
    const FAILED: &str = "无法启动本机服务";
    let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().map_err(|_| FAILED)?;
    let listener = runtime.block_on(TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, port)))
      .map_err(|_| "无法监听本机端口，请检查端口是否被占用")?;
    let (cancel, stop) = oneshot::channel();
    let thread = std::thread::Builder::new().name("otter-intiface".into()).stack_size(4 * 1024 * 1024)
      .spawn(move || runtime.block_on(accept_loop(listener, stop))).map_err(|_| FAILED)?;
    Ok(Self { cancel, thread })
  }

  fn shutdown(self) {
    let _ = self.cancel.send(());
    // A successful stop must release the port AND every accepted socket, including
    // partial upgrades and blocked writes, before a later start can succeed.
    let _ = self.thread.join();
  }
}

async fn accept_loop(listener: TcpListener, mut stop: oneshot::Receiver<()>) {
  let mut clients = JoinSet::new();
  loop {
    tokio::select! {
      biased;
      _ = &mut stop => break,
      _ = clients.join_next(), if !clients.is_empty() => (),
      accepted = listener.accept() => {
        let Ok((socket, _)) = accepted else { break };
        clients.spawn(async move {
          let Ok(Ok(stream)) = timeout(Duration::from_secs(5), WebSocket::accept(socket)).await else { return };
          let bridge = shared().clone();
          let server = match &bridge {
            Some(b) => ButtplugServerBuilder::with_shared_device_manager(b.manager.clone()).name("Otter BLE").finish()
              .map_err(|e| e.to_string()),
            None => empty(),
          };
          let Ok(server) = server else { return };
          let plan = bridge.map(|b| b.plan);
          serve(stream, &server, plan.as_ref()).await;
          if let Some(plan) = plan && server.connected() {
            let _ = timeout(Duration::from_secs(3), plan.write()).await;
          }
          let _ = timeout(Duration::from_secs(3), server.disconnect()).await;
        });
      }
    }
  }
  drop(listener);
  clients.shutdown().await;
  // Aborting clients bypasses their normal disconnect path. Stop any outstanding
  // output once, without tearing down the selected BLE session.
  let bridge = shared().clone();
  if let Some(bridge) = bridge {
    let _ = timeout(Duration::from_secs(3), bridge.plan.write()).await;
  }
}

fn empty() -> Result<ButtplugServer, String> {
  let config = DeviceConfigurationManagerBuilder::default().finish().map_err(|e| e.to_string())?;
  let manager = ServerDeviceManagerBuilder::new(config).comm_manager(crate::scan::Single::idle()).finish()
    .map_err(|e| e.to_string())?;
  ButtplugServerBuilder::new(manager).name("Otter BLE").finish().map_err(|e| e.to_string())
}

// 子任务均为当前连接的局部 future，关闭服务或断开时不会遗留能往设备投递命令的 worker。
async fn serve<S: AsyncRead + AsyncWrite + Unpin>(mut stream: WebSocket<S>, server: &ButtplugServer, plan: Option<&StopPlan>) {
  let protocol = ButtplugServerJSONSerializer::default();
  let (outgoing, mut queue) = mpsc::channel::<String>(64);
  let pump = async {
    let mut events = Box::pin(server.server_version_event_stream());
    while let Some(event) = events.next().await {
      if !server.connected() { continue; }
      let frame = protocol.serialize(&[event.into()]);
      if outgoing.send(frame.to_text()).await.is_err() { break }
    }
  };
  let (inbound, mut requests) = mpsc::channel::<(u64, String)>(8);
  let worker = async {
    while let Some((epoch, text)) = requests.recv().await {
      let Ok(messages) = protocol.deserialize(&ButtplugSerializedMessage::Text(text)) else { return };
      for message in messages {
        let reply = {
          let _admission = if let Some(plan) = plan {
            let Some(guard) = plan.admit(epoch).await else { continue };
            Some(guard)
          } else { None };
          server.parse_message(message).await
        };
        let frame = protocol.serialize(&[reply.unwrap_or_else(|error| error)]);
        if outgoing.send(frame.to_text()).await.is_err() { return }
      }
    }
  };
  let socket = async {
    loop {
      tokio::select! {
        incoming = stream.next() => match incoming {
          Ok(crate::ws::Incoming::Text(text)) => {
            let epoch = plan.map_or(0, StopPlan::epoch);
            if inbound.try_send((epoch, text)).is_err() { break }
          }
          Ok(crate::ws::Incoming::Close) => { let _ = stream.close().await; break }
          Err(_) => break,
        },
        text = queue.recv() => match text {
          Some(text) => if stream.send(&text).await.is_err() { break },
          None => break,
        },
      }
    }
  };
  tokio::select! { _ = pump => (), _ = worker => (), _ = socket => () }
}

trait Text { fn to_text(self) -> String; }
impl Text for ButtplugSerializedMessage {
  fn to_text(self) -> String {
    match self { Self::Text(text) => text, Self::Binary(_) => String::new() }
  }
}
