//! The online relay (relay.copylee.cn, protocol §13): reaching phones that aren't on this LAN.
//!
//! While signed in, the PC keeps one control stream (`/v1/listen`) open to the relay. When a
//! phone signed in to the same account asks for this PC, the relay sends `incoming`; the PC
//! opens `/v1/accept` and serves it like a LAN connection. The session on top is the usual
//! end-to-end encrypted one (§3), so the relay only forwards ciphertext.

use crate::engine::{Engine, Event};
use crate::frame::{read_plain, write_plain};
use anyhow::{anyhow, bail, Context, Result};
use serde_json::{json, Value};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::Notify;
use tokio_native_tls::{native_tls, TlsStream};

pub const HOST: &str = "relay.copylee.cn";
const CONTROL_IDLE: Duration = Duration::from_secs(90);

pub type Stream = TlsStream<TcpStream>;

/// A relay reply that isn't a stream: its status and JSON body (`detail` holds the message).
#[derive(Debug)]
pub struct Reply {
    pub status: u16,
    pub body: Value,
}

impl Reply {
    pub fn detail(&self) -> String {
        self.body.get("detail").and_then(Value::as_str).map(str::to_owned).unwrap_or_else(|| format!("中继返回 {}", self.status))
    }
}

async fn tls() -> Result<Stream> {
    let tcp = tokio::time::timeout(Duration::from_secs(10), TcpStream::connect((HOST, 443)))
        .await
        .map_err(|_| anyhow!("连接中继超时"))?
        .context("无法连接中继")?;
    let _ = tcp.set_nodelay(true);
    let connector = tokio_native_tls::TlsConnector::from(native_tls::TlsConnector::new()?);
    Ok(tokio::time::timeout(Duration::from_secs(10), connector.connect(HOST, tcp)).await.map_err(|_| anyhow!("连接中继超时"))??)
}

fn head(method: &str, path: &str, token: Option<&str>, extra: &str, len: usize) -> String {
    let auth = token.map(|t| format!("Authorization: Bearer {t}\r\n")).unwrap_or_default();
    format!(
        "{method} {path} HTTP/1.1\r\nHost: {HOST}\r\nUser-Agent: SyncBoard/{}\r\n{auth}{extra}Content-Length: {len}\r\n\r\n",
        env!("CARGO_PKG_VERSION")
    )
}

/// Reads the status line and headers one byte at a time, so nothing after them is consumed.
async fn read_head<R: AsyncRead + Unpin>(r: &mut R) -> Result<(u16, Vec<(String, String)>)> {
    let mut buf = Vec::with_capacity(256);
    while !buf.ends_with(b"\r\n\r\n") {
        if buf.len() > 16 * 1024 {
            bail!("中继应答过长");
        }
        buf.push(r.read_u8().await?);
    }
    let text = String::from_utf8_lossy(&buf);
    let mut lines = text.split("\r\n");
    let status = lines.next().and_then(|l| l.split(' ').nth(1)).and_then(|c| c.parse().ok()).ok_or_else(|| anyhow!("中继应答无效"))?;
    let headers = lines
        .filter_map(|l| l.split_once(':'))
        .map(|(k, v)| (k.trim().to_ascii_lowercase(), v.trim().to_string()))
        .collect();
    Ok((status, headers))
}

async fn read_body<R: AsyncRead + Unpin>(r: &mut R, headers: &[(String, String)]) -> Result<Vec<u8>> {
    let get = |k: &str| headers.iter().find(|(h, _)| h == k).map(|(_, v)| v.as_str());
    if get("transfer-encoding").is_some_and(|v| v.eq_ignore_ascii_case("chunked")) {
        let mut out = Vec::new();
        loop {
            let mut line = Vec::new();
            while !line.ends_with(b"\r\n") {
                line.push(r.read_u8().await?);
            }
            let size = usize::from_str_radix(String::from_utf8_lossy(&line).trim().split(';').next().unwrap_or("0"), 16)?;
            let mut chunk = vec![0; size + 2];
            r.read_exact(&mut chunk).await?;
            if size == 0 {
                return Ok(out);
            }
            out.extend_from_slice(&chunk[..size]);
            if out.len() > 1 << 20 {
                bail!("中继应答过长");
            }
        }
    }
    match get("content-length").and_then(|v| v.parse::<usize>().ok()) {
        Some(n) if n <= 1 << 20 => {
            let mut body = vec![0; n];
            r.read_exact(&mut body).await?;
            Ok(body)
        }
        Some(_) => bail!("中继应答过长"),
        None => {
            let mut body = Vec::new();
            r.take(1 << 20).read_to_end(&mut body).await?;
            Ok(body)
        }
    }
}

/// A JSON request to the relay (login, logout, account info).
pub async fn request(method: &str, path: &str, token: Option<&str>, body: Option<&Value>) -> Result<Reply> {
    let mut s = tls().await?;
    let data = body.map(|b| serde_json::to_vec(b).unwrap()).unwrap_or_default();
    let extra = "Content-Type: application/json\r\nConnection: close\r\n";
    s.write_all(head(method, path, token, extra, data.len()).as_bytes()).await?;
    s.write_all(&data).await?;
    s.flush().await?;
    let work = async {
        let (status, headers) = read_head(&mut s).await?;
        let body = read_body(&mut s, &headers).await?;
        Ok::<_, anyhow::Error>(Reply { status, body: serde_json::from_slice(&body).unwrap_or(Value::Null) })
    };
    tokio::time::timeout(Duration::from_secs(20), work).await.map_err(|_| anyhow!("中继没有响应"))?
}

/// Opens an upgraded byte stream (`/v1/listen`, `/v1/connect`, `/v1/accept`). A refusal comes
/// back as `Err(Reply)` so callers can tell "signed out" (401) from other trouble.
pub async fn open(path: &str, token: &str) -> Result<std::result::Result<Stream, Reply>> {
    let mut s = tls().await?;
    let extra = "Connection: Upgrade\r\nUpgrade: syncboard-relay\r\n";
    s.write_all(head("GET", path, Some(token), extra, 0).as_bytes()).await?;
    s.flush().await?;
    let (status, headers) = tokio::time::timeout(Duration::from_secs(25), read_head(&mut s)).await.map_err(|_| anyhow!("中继没有响应"))??;
    if status == 101 {
        return Ok(Ok(s));
    }
    let body = tokio::time::timeout(Duration::from_secs(10), read_body(&mut s, &headers)).await.unwrap_or(Ok(Vec::new())).unwrap_or_default();
    Ok(Err(Reply { status, body: serde_json::from_slice(&body).unwrap_or(Value::Null) }))
}

/// Keeps this PC reachable through the relay while signed in and switched on.
pub struct RelayClient {
    engine: Arc<Engine>,
    wake: Notify,
    state: Mutex<(String, String)>,
}

impl RelayClient {
    pub fn start(engine: Arc<Engine>) -> Arc<RelayClient> {
        let c = Arc::new(RelayClient { engine, wake: Notify::new(), state: Mutex::new(("off".into(), String::new())) });
        let me = c.clone();
        tokio::spawn(async move { me.run().await });
        c
    }

    /// Re-reads the login and the switch now (after signing in or out, or toggling).
    pub fn refresh(&self) {
        self.wake.notify_one();
    }

    /// `(state, detail)`, as in [`Event::RelayStatus`].
    pub fn status(&self) -> (String, String) {
        self.state.lock().unwrap().clone()
    }

    fn set(&self, state: &str, detail: &str) {
        let mut cur = self.state.lock().unwrap();
        if cur.0 == state && cur.1 == detail {
            return;
        }
        *cur = (state.into(), detail.into());
        drop(cur);
        self.engine.emit(Event::RelayStatus { state: state.into(), detail: detail.into() });
    }

    fn config(&self) -> Option<String> {
        self.engine.with_store(|s| {
            let on = s.config.settings.relay_enabled;
            let has_peers = s.config.peers.iter().any(|p| p.app.is_none());
            s.config.relay.token.clone().filter(|_| on && has_peers)
        })
    }

    async fn run(self: Arc<Self>) {
        let mut backoff = 2u64;
        loop {
            let Some(token) = self.config() else {
                self.set("off", "");
                self.wake.notified().await;
                continue;
            };
            self.set("connecting", "");
            let path = format!("/v1/listen?pc={}", self.engine.device_id());
            let result = tokio::select! {
                r = self.listen(&path, &token) => r,
                _ = self.wake.notified() => { backoff = 2; continue }
            };
            match result {
                Ok(()) => backoff = 2,
                Err(ListenError::SignedOut(detail)) => {
                    // The login was revoked (password changed, removed on the web...).
                    self.engine.with_store(|s| {
                        if s.config.relay.token.as_deref() == Some(token.as_str()) {
                            s.config.relay.token = None;
                            let _ = s.save();
                        }
                    });
                    self.set("signedOut", &detail);
                    // Stay in this state (the UI asks to sign in again) until something changes.
                    self.wake.notified().await;
                    continue;
                }
                Err(ListenError::Other(detail)) => self.set("error", &detail),
            }
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(backoff)) => {}
                _ = self.wake.notified() => {}
            }
            backoff = (backoff * 2).min(60);
        }
    }

    async fn listen(self: &Arc<Self>, path: &str, token: &str) -> std::result::Result<(), ListenError> {
        let mut stream = match open(path, token).await {
            Ok(Ok(s)) => s,
            Ok(Err(reply)) if reply.status == 401 => return Err(ListenError::SignedOut(reply.detail())),
            Ok(Err(reply)) => return Err(ListenError::Other(reply.detail())),
            Err(e) => return Err(ListenError::Other(format!("{e:#}"))),
        };
        self.set("online", "");
        loop {
            let frame = match tokio::time::timeout(CONTROL_IDLE, read_plain(&mut stream)).await {
                Ok(Ok(f)) => f,
                Ok(Err(_)) => return Err(ListenError::Other("与中继的连接断开".into())),
                Err(_) => return Err(ListenError::Other("中继没有响应".into())),
            };
            match frame.get("t").and_then(Value::as_str) {
                Some("ping") => {
                    if write_plain(&mut stream, &json!({"t":"pong"})).await.is_err() {
                        return Err(ListenError::Other("与中继的连接断开".into()));
                    }
                }
                Some("incoming") => {
                    let conn = frame.get("conn").and_then(Value::as_str).unwrap_or_default().to_string();
                    let (engine, token) = (self.engine.clone(), token.to_string());
                    tokio::spawn(async move {
                        match open(&format!("/v1/accept?conn={conn}"), &token).await {
                            Ok(Ok(s)) => {
                                if let Err(e) = engine.serve_relayed(s).await {
                                    eprintln!("[relay] session: {e:#}");
                                }
                            }
                            Ok(Err(reply)) => eprintln!("[relay] accept refused: {}", reply.detail()),
                            Err(e) => eprintln!("[relay] accept: {e:#}"),
                        }
                    });
                }
                _ => {}
            }
        }
    }
}

enum ListenError {
    SignedOut(String),
    Other(String),
}

/// Starts a browser login (device code): returns `user_code`, `url`, `device_code`, `interval`.
pub async fn login_start(name: &str) -> Result<Value> {
    let r = request("POST", "/v1/login/start", None, Some(&json!({"name": name, "platform": "windows"}))).await?;
    if r.status != 200 {
        bail!("{}", r.detail());
    }
    Ok(r.body)
}

/// One poll of a browser login: Ok(None) while the user hasn't confirmed yet,
/// Ok(Some((token, "name · email"))) once they have.
pub async fn login_poll(device_code: &str) -> Result<Option<(String, String)>> {
    let r = request("POST", "/v1/login/poll", None, Some(&json!({"device_code": device_code}))).await?;
    match r.status {
        202 => Ok(None),
        200 => {
            let token = r.body.get("token").and_then(Value::as_str).ok_or_else(|| anyhow!("登录应答无效"))?.to_string();
            let user = &r.body["user"];
            let name = user.get("name").and_then(Value::as_str).unwrap_or_default();
            let email = user.get("email").and_then(Value::as_str).unwrap_or_default();
            Ok(Some((token, if name.is_empty() { email.to_string() } else { format!("{name} · {email}") })))
        }
        _ => bail!("{}", r.detail()),
    }
}

pub async fn logout(token: &str) {
    let _ = request("POST", "/v1/logout", Some(token), None).await;
}
