//! One actor owns the selected link. No JNI thread holds a lock over BLE I/O.
#![cfg_attr(not(test), deny(unsafe_op_in_unsafe_fn))]
#[cfg(not(any(test, all(target_os = "android", target_arch = "aarch64"))))]
compile_error!("otter_ble targets aarch64-linux-android only");

mod hash;
mod intiface;
mod link;
mod scan;
mod stop;
mod ws;

type BleResult<T> = Result<T, &'static str>;

#[cfg(target_os = "android")]
mod android {
use super::{intiface, link};
use btleplug::api::BDAddr;
use futures::FutureExt;
use jni::{EnvUnowned, errors::ThrowRuntimeExAndDefault, objects::{JObject, JString}};
use link::Link;
use serde_json::json;
use std::{panic::AssertUnwindSafe, sync::{Mutex, MutexGuard, mpsc}, time::Duration};
use tokio::{sync::mpsc as queue, time::{sleep, timeout}};

struct Request {
    disconnect: bool,
    reply: mpsc::Sender<String>,
}

struct State {
    phase: &'static str,
    message: &'static str,
    address: String,
    name: String,
    stopped: bool,
    tx: Option<queue::Sender<Request>>,
}
impl State {
    fn render(&self, phase: &str, message: &str, stopped: bool) -> String {
        json!({"state":phase,"name":self.name,"message":message,"stopped":stopped,"address":self.address}).to_string()
    }
    fn status(&self) -> String { self.render(self.phase, self.message, self.stopped) }
    fn fail(&self, message: &str) -> String { self.render("error", message, false) }
    fn update(&mut self, phase: &'static str, message: &'static str, stopped: bool) -> String {
        self.phase = phase;
        self.message = message;
        self.stopped = stopped;
        self.status()
    }
}
static STATE: Mutex<State> = Mutex::new(State {
    phase: "idle", message: "请选择设备", address: String::new(), name: String::new(), stopped: false, tx: None,
});
fn state() -> MutexGuard<'static, State> { STATE.lock().unwrap_or_else(|e| e.into_inner()) }

pub(super) fn parse_address(text: &str) -> Option<BDAddr> {
    let addr = BDAddr::from_str_delim(text).ok()?;
    (addr.to_string().eq_ignore_ascii_case(text) && addr != BDAddr::default()
        && addr != BDAddr::from([255u8; 6])).then_some(addr)
}

fn connect(text: &str, env: &mut jni::Env<'_>) -> String {
    let Some(address) = parse_address(text) else { return state().fail("蓝牙地址无效") };
    let mut s = state();
    if s.tx.is_some() { return s.fail("已有设备正在连接或使用，请先断开") }
    // Must resolve Java bridge classes from the caller's application classloader.
    if btleplug::platform::init(env).is_err() {
        env.exception_clear();
        return s.fail("蓝牙桥初始化失败，请检查权限和设备蓝牙支持");
    }
    let (tx, rx) = queue::channel(1);
    s.address = address.to_string();
    s.name.clear();
    s.tx = Some(tx);
    let result = s.update("connecting", "正在查找并连接所选设备", false);
    // A session owns its runtime: detached upstream notification/actuator
    // tasks must not survive disconnect or interfere with a later selection.
    let spawned = std::thread::Builder::new().name("otter-ble".into()).stack_size(4 * 1024 * 1024).spawn(move || {
        let run = std::panic::catch_unwind(AssertUnwindSafe(|| {
            let runtime = tokio::runtime::Builder::new_current_thread().enable_all().build().ok()?;
            let exit = runtime.block_on(async move {
                let mut link = Link::default();
                let result = AssertUnwindSafe(session(&mut link, address, rx)).catch_unwind().await;
                let closed = AssertUnwindSafe(link.close()).catch_unwind().await.unwrap_or(false);
                (result, closed)
            });
            runtime.shutdown_background();
            Some(exit)
        }));
        let ((phase, message, stopped, reply), closed) = match run {
            Ok(Some((Ok(exit), closed))) => (exit, closed),
            _ => (("error", "蓝牙服务异常，未确认停止", false, None), true),
        };
        let mut s = state();
        s.tx = None;
        let answer = if closed { s.update(phase, message, stopped) } else {
            s.update("error", if stopped { "停止已写入，但无法确认断开" } else { "未确认停止或断开，请手动关闭设备" }, stopped)
        };
        if let Some(req) = reply { let _ = req.reply.send(answer); }
    });
    if spawned.is_err() {
        s.tx = None;
        return s.update("error", "无法启动蓝牙服务", false);
    }
    result
}

type Exit = (&'static str, &'static str, bool, Option<Request>);
async fn session(link: &mut Link, address: BDAddr, mut rx: queue::Receiver<Request>) -> Exit {
    let model = tokio::select! {
        biased;
        Some(req) = rx.recv() => {
            if req.disconnect {
                return ("disconnected", "已取消连接，设备未就绪，未写入停止指令", false, Some(req));
            }
            return ("error", "已取消连接，设备未就绪，无法写入停止指令", false, Some(req));
        }
        result = timeout(Duration::from_secs(30), link.open(address)) => match result {
            Ok(Ok(model)) => model,
            Ok(Err(message)) => return ("error", message, false, None),
            Err(_) => return ("error", "连接或型号识别超时，请检查设备", false, None),
        }
    };
    {
        let mut s = state();
        s.name = model;
        s.update("connected", "已连接，可发送停止指令", false);
    }
    // 从这一刻起本机的 Intiface 入口把这台设备交给桥；session 不管怎么退出都收回来。
    struct Published;
    impl Drop for Published {
        fn drop(&mut self) { intiface::retract(); }
    }
    if let Some(manager) = link.shared() { intiface::publish(manager); }
    let _published = Published;
    loop {
        tokio::select! {
            biased;
            Some(req) = rx.recv() => {
                state().update("connected", "正在写入停止指令", false);
                let result = link.stop().await;
                if req.disconnect {
                    return match result {
                        Ok(()) => ("disconnected", "停止指令已写入，已断开", true, Some(req)),
                        Err(_) => ("error", "未确认停止，已断开，请手动关闭设备", false, Some(req)),
                    };
                }
                let answer = match result {
                    Ok(()) => state().update("connected", "停止指令已写入", true),
                    // The transport is still owned: keep the stop/release controls live.
                    Err(message) => state().update("connected", message, false),
                };
                let _ = req.reply.send(answer);
            }
            _ = sleep(Duration::from_millis(400)) => {
                if !link.live().await { return ("disconnected", "蓝牙连接已断开，无法确认停止", false, None); }
            }
        }
    }
}

fn request(disconnect: bool) -> String {
    let (reply, response) = mpsc::channel();
    {
        let s = state();
        let Some(tx) = &s.tx else {
            return if disconnect { s.render("disconnected", "当前无连接，未写入停止指令", false) }
                else { s.fail("设备未连接，未写入停止指令") };
        };
        if tx.try_send(Request { disconnect, reply }).is_err() {
            return s.render(s.phase, "已有停止或断开请求正在处理，请稍后重试", false);
        }
    }
    // This is a blocking JNI API for Kotlin Dispatchers.IO, never the UI thread.
    response.recv_timeout(Duration::from_secs(if disconnect { 9 } else { 7 }))
        .unwrap_or_else(|_| state().fail("未收到蓝牙操作回执，请检查设备"))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_kitty_device_NativeBle_connect<'a>(
    mut env: EnvUnowned<'a>, _: JObject<'a>, address: JString<'a>,
) -> JString<'a> {
    env.with_env(|env| {
        let result = connect(&address.to_string(), env);
        JString::from_str(env, result)
    }).resolve::<ThrowRuntimeExAndDefault>()
}

macro_rules! native {
    ($name:ident, $operation:expr) => {
        #[unsafe(no_mangle)]
        pub extern "system" fn $name<'a>(mut env: EnvUnowned<'a>, _: JObject<'a>) -> JString<'a> {
            env.with_env(|env| JString::from_str(env, $operation)).resolve::<ThrowRuntimeExAndDefault>()
        }
    };
}
native!(Java_app_kitty_device_NativeBle_stop, request(false));
native!(Java_app_kitty_device_NativeBle_disconnect, request(true));
native!(Java_app_kitty_device_NativeBle_status, state().status());
// 本机的 Intiface 入口在不在听、有没有设备给桥用。
native!(Java_app_kitty_device_NativeBle_intiface, intiface::status());

fn failure(message: &str) -> String { json!({"state":"error","message":message}).to_string() }

native!(Java_app_kitty_device_NativeBle_unlisten, intiface::stop());

/// 仅接受本机固定端口，启动失败可手动重试。
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_kitty_device_NativeBle_listen<'a>(
    mut env: EnvUnowned<'a>, _: JObject<'a>, text: JString<'a>,
) -> JString<'a> {
    env.with_env(|env| {
        let answer = match text.to_string().trim().parse::<u16>() {
            Ok(intiface::PORT) => match intiface::start() { Ok(()) => intiface::status(), Err(message) => failure(message) },
            _ => failure("端口无效"),
        };
        JString::from_str(env, answer)
    }).resolve::<ThrowRuntimeExAndDefault>()
}
}
