//! 够用的那一小段 WebSocket 服务端（RFC 6455）：只听本机，只收不压缩的文本帧，
//! 够 velvo-mcp 的桥（Python websockets）用。压缩扩展不答应，桥就不会压缩。
use crate::hash::{base64, sha1};
use std::io;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};

const GUID: &str = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
/// 桥自己最多收 4 MiB 一条，这里照它。
const LIMIT: usize = 4 * 1024 * 1024;

pub enum Incoming {
    Text(String),
    /// 客户端要走了。
    Close,
}

pub struct WebSocket<S> {
    inner: BufReader<S>,
}

impl<S: AsyncRead + AsyncWrite + Unpin> WebSocket<S> {
    /// 把一条已经接下的 TCP 连接当 WebSocket 握手。请求头不是 Upgrade 就报错，由调用方断开。
    pub async fn accept(socket: S) -> io::Result<Self> {
        let mut inner = BufReader::new(socket);
        let mut first = String::new();
        let mut key = None;
        let mut upgrade = false;
        let mut connected = false;
        let mut version = None;
        let mut size = 0;
        loop {
            let mut line = Vec::new();
            let read = inner.read_until(b'\n', &mut line).await?;
            if read == 0 { return Err(bad("握手没读完")) }
            size += read;
            if size > 16 * 1024 { return Err(bad("请求头太大")) }
            let line = String::from_utf8_lossy(&line);
            let line = line.trim_end_matches(['\r', '\n']);
            if line.is_empty() { break }
            if first.is_empty() {
                first = line.to_owned();
                continue;
            }
            let Some((name, value)) = line.split_once(':') else { continue };
            let value = value.trim();
            match name.trim().to_ascii_lowercase().as_str() {
                "sec-websocket-key" => key = Some(value.to_owned()),
                "upgrade" => upgrade = value.eq_ignore_ascii_case("websocket"),
                "connection" => connected = value.split(',').any(|t| t.trim().eq_ignore_ascii_case("upgrade")),
                "sec-websocket-version" => version = Some(value.to_owned()),
                _ => {}
            }
        }
        // 请求行是「GET 路径 HTTP/1.1」三段。
        let mut request = first.split_whitespace();
        if request.next() != Some("GET") || request.next().is_none() || request.next() != Some("HTTP/1.1")
            || key.is_none() || !upgrade || !connected || version.as_deref() != Some("13") {
            return Err(bad("不是 WebSocket 握手"));
        }
        let accept = base64(&sha1(format!("{}{}", key.unwrap_or_default(), GUID).as_bytes()));
        inner.get_mut().write_all(
            format!("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\
                     Sec-WebSocket-Accept: {accept}\r\n\r\n").as_bytes()).await?;
        Ok(Self { inner })
    }

    /// 下一条完整的文本消息。ping 当场回掉，pong 略过。
    pub async fn next(&mut self) -> io::Result<Incoming> {
        let mut message = None;
        loop {
            let (fin, opcode, payload) = self.frame().await?;
            match opcode {
                0x1 if message.is_none() => {
                    if fin { return text(payload) }
                    message = Some(payload);
                }
                0x0 if message.is_some() => {
                    let whole = message.as_mut().expect("上面刚判断过有值");
                    whole.extend_from_slice(&payload);
                    if whole.len() > LIMIT { return Err(bad("消息太大")) }
                    if fin { return text(message.take().expect("同上")) }
                }
                0x8 => return Ok(Incoming::Close),
                0x9 => self.plain(0xA, &payload).await?,
                0xA => {}
                _ => return Err(bad("只收文本")),
            }
        }
    }

    pub async fn send(&mut self, text: &str) -> io::Result<()> { self.plain(0x1, text.as_bytes()).await }

    /// 回一个关闭帧（1000 = 正常关闭）。
    pub async fn close(&mut self) -> io::Result<()> { self.plain(0x8, &1000u16.to_be_bytes()).await }

    async fn plain(&mut self, opcode: u8, payload: &[u8]) -> io::Result<()> {
        let mut head = vec![0x80 | opcode];
        match payload.len() {
            n @ 0..=125 => head.push(n as u8),
            n @ 126..=65535 => { head.push(126); head.extend_from_slice(&(n as u16).to_be_bytes()) }
            n => { head.push(127); head.extend_from_slice(&(n as u64).to_be_bytes()) }
        }
        let socket = self.inner.get_mut();
        socket.write_all(&head).await?;
        socket.write_all(payload).await
    }

    /// 一个帧：(是否最后一片, 操作码, 解开掩码的内容)。客户端的帧必须带掩码。
    async fn frame(&mut self) -> io::Result<(bool, u8, Vec<u8>)> {
        let mut head = [0u8; 2];
        self.inner.read_exact(&mut head).await?;
        if head[0] & 0x70 != 0 { return Err(bad("没答应过任何扩展")) }
        let length = match head[1] & 0x7f {
            n @ 0..=125 => u64::from(n),
            126 => {
                let mut bytes = [0u8; 2];
                self.inner.read_exact(&mut bytes).await?;
                u64::from(u16::from_be_bytes(bytes))
            }
            _ => {
                let mut bytes = [0u8; 8];
                self.inner.read_exact(&mut bytes).await?;
                u64::from_be_bytes(bytes)
            }
        };
        if length > LIMIT as u64 { return Err(bad("帧太大")) }
        if head[1] & 0x80 == 0 { return Err(bad("客户端的帧要带掩码")) }
        let mut key = [0u8; 4];
        self.inner.read_exact(&mut key).await?;
        let mut payload = vec![0u8; length as usize];
        self.inner.read_exact(&mut payload).await?;
        for (i, byte) in payload.iter_mut().enumerate() { *byte ^= key[i % 4]; }
        Ok((head[0] & 0x80 != 0, head[0] & 0x0f, payload))
    }
}

fn text(bytes: Vec<u8>) -> io::Result<Incoming> {
    String::from_utf8(bytes).map(Incoming::Text).map_err(|_| bad("不是 UTF-8"))
}

fn bad(message: &'static str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, message) }
