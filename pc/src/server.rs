//! The connection to the phone: a secure WebSocket that speaks the same protocol as server.py.

use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{watch, Semaphore};
use tokio::time::timeout;
use tokio_rustls::TlsAcceptor;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;
use tokio_tungstenite::tungstenite::protocol::{CloseFrame, WebSocketConfig};
use tokio_tungstenite::tungstenite::{http::StatusCode, Message};

use crate::audio::{JitterBuffer, Output};
use crate::pairing::{self, Identity};
use crate::net;

const MAX_MESSAGE: usize = 64 * 1024;
const HANDSHAKE: Duration = Duration::from_secs(5);
const SILENCE_LIMIT: Duration = Duration::from_secs(25); // the app pings every 10 s

pub struct Options {
    pub port: u16,
    pub data: PathBuf,
    pub audio: bool,
}

/// What the window shows.
#[derive(Clone, Serialize)]
pub struct Snapshot {
    pub view: &'static str, // starting, pair, error
    pub phone: &'static str, // none, live, muted
    pub level: f32,
    pub link: String,
    pub qr: Vec<String>,
    pub address: String,
    pub error: String,
}

struct Inner {
    snapshot: Snapshot,
    connection: u64, // which connection is current; 0 for none
    muted: bool,
    level: f32,
    heard: Instant,
}

pub struct Shared(Mutex<Inner>);

impl Default for Shared {
    fn default() -> Self {
        let snapshot = Snapshot {
            view: "starting",
            phone: "none",
            level: 0.0,
            link: String::new(),
            qr: Vec::new(),
            address: String::new(),
            error: String::new(),
        };
        Shared(Mutex::new(Inner { snapshot, connection: 0, muted: false, level: 0.0, heard: Instant::now() }))
    }
}

impl Shared {
    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn snapshot(&self) -> Snapshot {
        let inner = self.lock();
        let mut snapshot = inner.snapshot.clone();
        if inner.connection != 0 {
            snapshot.phone = if inner.muted { "muted" } else { "live" };
            if !inner.muted && inner.heard.elapsed() < Duration::from_millis(300) {
                snapshot.level = inner.level;
            }
        }
        snapshot
    }

    fn fail(&self, error: String) {
        let mut inner = self.lock();
        inner.snapshot.view = "error";
        inner.snapshot.error = error;
    }

    fn show_link(&self, link: String, address: String) {
        let qr = qr_rows(&link);
        let mut inner = self.lock();
        inner.snapshot.view = "pair";
        inner.snapshot.qr = qr;
        inner.snapshot.link = link;
        inner.snapshot.address = address;
    }
}

fn qr_rows(link: &str) -> Vec<String> {
    let Ok(code) = qrcode::QrCode::new(link.as_bytes()) else { return Vec::new() };
    let width = code.width();
    let cells = code.to_colors();
    let size = width + 4; // a two-module quiet zone
    (0..size)
        .map(|y| {
            (0..size)
                .map(|x| {
                    let inside = (2..width + 2).contains(&x) && (2..width + 2).contains(&y);
                    let dark = inside && cells[(y - 2) * width + (x - 2)] == qrcode::Color::Dark;
                    if dark { '1' } else { '0' }
                })
                .collect()
        })
        .collect()
}

/// 0..1 voice level, scaled like the phone's meter.
fn loudness(samples: &[i16]) -> f32 {
    if samples.is_empty() {
        return 0.0;
    }
    let sum: f64 = samples.iter().map(|&s| (s as f64) * (s as f64)).sum();
    let rms = (sum / samples.len() as f64).sqrt() / 32768.0;
    (rms.sqrt() * 1.6).min(1.0) as f32
}

fn same_secret(a: &str, b: &str) -> bool {
    // Compare digests in constant time, so response timing says nothing about the token.
    let digest = |s: &str| ring::digest::digest(&ring::digest::SHA256, s.as_bytes());
    let (a, b) = (digest(a), digest(b));
    a.as_ref().iter().zip(b.as_ref()).fold(0u8, |diff, (x, y)| diff | (x ^ y)) == 0
}

struct Context {
    shared: Arc<Shared>,
    identity: Identity,
    output: Output,
    /// Announces the newest connection, so an older one can step aside.
    newest: watch::Sender<u64>,
    counter: AtomicU64,
}

pub fn start(options: Options, shared: Arc<Shared>) {
    std::thread::spawn(move || {
        let runtime = match tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build() {
            Ok(runtime) => runtime,
            Err(error) => return shared.fail(format!("PhoneMic could not start: {error}")),
        };
        if let Err(error) = runtime.block_on(serve(options, shared.clone())) {
            shared.fail(error);
        }
    });
}

async fn serve(options: Options, shared: Arc<Shared>) -> Result<(), String> {
    // Take the port first: a second copy should say so, and nothing else.
    let listener = TcpListener::bind(("0.0.0.0", options.port)).await.map_err(|error| {
        if error.kind() == std::io::ErrorKind::AddrInUse {
            "PhoneMic is already running on this computer.".to_string()
        } else {
            format!("PhoneMic could not start: {error}")
        }
    })?;
    let output = if options.audio { Output::cable()? } else { Output::silent() };
    let identity = pairing::load(&options.data)?;
    let acceptor = TlsAcceptor::from(identity.tls.clone());
    let context = Arc::new(Context {
        shared: shared.clone(),
        identity,
        output,
        newest: watch::Sender::new(0),
        counter: AtomicU64::new(0),
    });

    // Keep the QR code current if the computer moves to another network.
    let watcher = context.clone();
    let port = options.port;
    tokio::spawn(async move {
        let mut shown = None;
        loop {
            let address = net::lan_address();
            if shown != Some(address) {
                shown = Some(address);
                let link = format!(
                    "https://{address}:{port}/#t={}&f={}",
                    watcher.identity.token, watcher.identity.fingerprint
                );
                watcher.shared.show_link(link, address.to_string());
            }
            tokio::time::sleep(Duration::from_secs(5)).await;
        }
    });

    let slots = Arc::new(Semaphore::new(16));
    loop {
        let Ok((stream, _)) = listener.accept().await else {
            tokio::time::sleep(Duration::from_millis(200)).await;
            continue;
        };
        let Ok(slot) = slots.clone().try_acquire_owned() else { continue };
        let (context, acceptor) = (context.clone(), acceptor.clone());
        tokio::spawn(async move {
            handle(context, acceptor, stream).await;
            drop(slot);
        });
    }
}

#[derive(Deserialize)]
struct Hello {
    token: String,
    rate: u32,
}

// The library fixes this callback's error type.
#[allow(clippy::result_large_err)]
fn only_ws(request: &Request, response: Response) -> Result<Response, ErrorResponse> {
    if request.uri().path() == "/ws" {
        return Ok(response);
    }
    let mut refusal = ErrorResponse::new(None);
    *refusal.status_mut() = StatusCode::NOT_FOUND;
    Err(refusal)
}

fn closing(code: u16, reason: &'static str) -> Message {
    Message::Close(Some(CloseFrame { code: CloseCode::from(code), reason: reason.into() }))
}

async fn handle(context: Arc<Context>, acceptor: TlsAcceptor, stream: TcpStream) {
    let _ = stream.set_nodelay(true);
    let Ok(Ok(secure)) = timeout(HANDSHAKE, acceptor.accept(stream)).await else { return };
    let mut limits = WebSocketConfig::default();
    limits.max_message_size = Some(MAX_MESSAGE);
    limits.max_frame_size = Some(MAX_MESSAGE);
    let upgrade = tokio_tungstenite::accept_hdr_async_with_config(secure, only_ws, Some(limits));
    let Ok(Ok(mut socket)) = timeout(HANDSHAKE, upgrade).await else { return };

    // The first message must prove the phone scanned this PC's code.
    let hello = match timeout(HANDSHAKE, socket.next()).await {
        Ok(Some(Ok(Message::Text(text)))) => serde_json::from_str::<Hello>(text.as_str()).ok(),
        _ => None,
    };
    let refusal = match &hello {
        None => Some(closing(4000, "bad hello")),
        Some(h) if !same_secret(&h.token, &context.identity.token) => Some(closing(4001, "bad token")),
        Some(h) if !(8_000..=96_000).contains(&h.rate) => Some(closing(4000, "bad rate")),
        Some(_) => None,
    };
    if let Some(close) = refusal {
        let _ = socket.send(close).await;
        let _ = timeout(HANDSHAKE, async { while let Some(Ok(_)) = socket.next().await {} }).await;
        return;
    }
    let Some(hello) = hello else { return };

    let id = context.counter.fetch_add(1, Ordering::SeqCst) + 1;
    let mut newest = context.newest.subscribe();
    context.newest.send_replace(id);
    newest.borrow_and_update();

    let buffer = Arc::new(Mutex::new(JitterBuffer::new(hello.rate)));
    // Starting the stream and claiming "current" happen together, so an older
    // connection that is closing can't stop the newer one's audio.
    let started = {
        let mut inner = context.shared.lock();
        let started = context.output.start(buffer.clone(), hello.rate);
        if started.is_ok() {
            inner.connection = id;
            inner.muted = false;
            inner.level = 0.0;
        }
        started
    };
    if let Err(error) = started {
        eprintln!("Audio device error: {error}");
        let _ = socket.send(closing(4003, "audio device error")).await;
        return;
    }

    let ready = json!({"type": "ready", "pc": net::computer_name(), "device": context.output.label});
    if socket.send(Message::text(ready.to_string())).await.is_ok() {
        let mut ping = tokio::time::interval(Duration::from_secs(10));
        let mut heard = Instant::now();
        loop {
            tokio::select! {
                _ = newest.changed() => {
                    let _ = socket.send(closing(4002, "replaced")).await;
                    let _ = timeout(HANDSHAKE, async { while let Some(Ok(_)) = socket.next().await {} }).await;
                    break;
                }
                _ = ping.tick() => {
                    if heard.elapsed() > SILENCE_LIMIT || socket.send(Message::Ping(Default::default())).await.is_err() {
                        break;
                    }
                }
                message = socket.next() => {
                    let Some(Ok(message)) = message else { break };
                    heard = Instant::now();
                    match message {
                        Message::Binary(bytes) => {
                            let samples: Vec<i16> =
                                bytes.chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]])).collect();
                            let level = loudness(&samples);
                            buffer.lock().unwrap_or_else(|e| e.into_inner()).push(samples.into_iter());
                            let mut inner = context.shared.lock();
                            if inner.connection == id {
                                inner.level = level;
                                inner.heard = Instant::now();
                                inner.muted = false; // a muted phone sends no audio
                            }
                        }
                        Message::Text(text) => {
                            let Ok(body) = serde_json::from_str::<serde_json::Value>(text.as_str()) else { continue };
                            match body["type"].as_str() {
                                Some("ping") => {
                                    let held = buffer.lock().unwrap_or_else(|e| e.into_inner()).ms();
                                    let pong = json!({"type": "pong", "t": body["t"], "buffer": held});
                                    if socket.send(Message::text(pong.to_string())).await.is_err() {
                                        break;
                                    }
                                }
                                Some("mute") => {
                                    buffer.lock().unwrap_or_else(|e| e.into_inner()).clear();
                                    let mut inner = context.shared.lock();
                                    if inner.connection == id {
                                        inner.muted = true;
                                    }
                                }
                                _ => {}
                            }
                        }
                        Message::Close(_) => break,
                        _ => {}
                    }
                }
            }
        }
    }

    let mut inner = context.shared.lock();
    if inner.connection == id {
        inner.connection = 0;
        context.output.stop();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn secrets_must_match_exactly() {
        assert!(same_secret("abc", "abc"));
        assert!(!same_secret("abc", "abd"));
        assert!(!same_secret("abc", "abcd"));
    }

    #[test]
    fn loudness_runs_from_silence_to_full() {
        assert_eq!(loudness(&[0; 960]), 0.0);
        assert!(loudness(&[8000; 960]) > 0.7);
        assert_eq!(loudness(&[i16::MAX; 960]), 1.0);
    }

    #[test]
    fn qr_code_is_square_with_a_quiet_zone() {
        let rows = qr_rows("https://192.168.1.2:8443/#t=x");
        assert!(rows.iter().all(|r| r.len() == rows.len()));
        assert!(rows[0].chars().all(|c| c == '0') && rows[2].starts_with("001111111"));
    }
}
