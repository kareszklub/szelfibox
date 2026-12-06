use anyhow::{Context, anyhow, bail};
use bytes::Bytes;
use futures_util::{SinkExt, StreamExt};
use log::{debug, info, warn};
use proto::Hello;
use std::time::Duration;
use std::{collections::HashMap, sync::Arc};
use tokio::time::sleep;
use tokio::{
    net::TcpStream,
    sync::{Mutex, broadcast, mpsc, oneshot, watch},
    time::timeout,
};
use tokio_util::codec::{Framed, LengthDelimitedCodec};

use crate::{adb, proto};

type Conn = Framed<TcpStream, LengthDelimitedCodec>;

#[derive(Debug, Clone)]
pub struct PreviewFrame {
    pub seq: u32,
    pub jpeg: Bytes,
}

#[derive(Debug, Clone)]
pub struct Photo {
    pub request_id: u32,
    pub width: u32,
    pub height: u32,
    pub jpeg: Bytes,
}

pub type PhotoReply = oneshot::Sender<Result<Photo, String>>;

pub enum Command {
    TakePhoto(PhotoReply),
}

#[derive(Debug, Clone)]
pub enum Event {
    Connected(Hello),
    Disconnected,
    PhonePhoto(Photo),
}

pub struct Io {
    commands: mpsc::Receiver<Command>,
    preview: watch::Sender<Option<PreviewFrame>>,
    events: broadcast::Sender<Event>,
}

#[derive(Clone)]
pub struct Handle {
    commands: mpsc::Sender<Command>,
    pub preview: watch::Receiver<Option<PreviewFrame>>,
    events: broadcast::Sender<Event>,
    capture_lock: Arc<Mutex<()>>,
}

pub fn channel() -> (Handle, Io) {
    let (commands, commands_rx) = mpsc::channel(8);
    let (preview_tx, preview) = watch::channel(None);
    let (events, _) = broadcast::channel(16);
    (
        Handle {
            commands,
            preview,
            events: events.clone(),
            capture_lock: Arc::default(),
        },
        Io {
            commands: commands_rx,
            preview: preview_tx,
            events,
        },
    )
}

impl Handle {
    pub fn subscribe(&self) -> broadcast::Receiver<Event> {
        self.events.subscribe()
    }

    pub async fn capture(&self) -> anyhow::Result<Photo> {
        let _one_at_a_time = self.capture_lock.lock().await;
        let (tx, rx) = oneshot::channel();
        self.commands
            .send(Command::TakePhoto(tx))
            .await
            .map_err(|_| anyhow!("device task has stopped"))?;
        timeout(Duration::from_secs(5), rx)
            .await
            .context("photo timed out")?
            .map_err(|_| anyhow!("connection to phone lost"))?
            .map_err(|e| anyhow!(e))
    }
}

pub async fn run(adb: &adb::Adb, port: u16, io: &mut Io) -> anyhow::Result<()> {
    adb.forward(port).await?;
    let stream = TcpStream::connect(("127.0.0.1", port)).await?;
    stream.set_nodelay(true)?;

    let mut conn = LengthDelimitedCodec::builder()
        .max_frame_length(proto::MAX_FRAME)
        .new_framed(stream);

    let hello = handshake(&mut conn).await?;
    info!(
        "phone connected, device: {:?}, preview: {:?}",
        hello.device, hello.preview
    );

    let _ = io.events.send(Event::Connected(hello));

    let mut pending: HashMap<u32, PhotoReply> = HashMap::new();
    let result = pump(&mut conn, io, &mut pending).await;

    for (_, tx) in pending.drain() {
        let _ = tx.send(Err("connection to phone lost".into()));
    }
    io.preview.send_replace(None);
    let _ = io.events.send(Event::Disconnected);
    result
}

pub async fn run_forever(adb: adb::Adb, port: u16, mut io: Io) {
    const MIN: Duration = Duration::from_millis(500);
    let mut backoff = MIN;

    loop {
        match run(&adb, port, &mut io).await {
            Ok(()) => {
                info!("phone disconnected");
                backoff = MIN;
            }
            Err(e) => {
                warn!("session failed: {e:#}");
                backoff = (backoff * 2).min(Duration::from_secs(5));
            }
        }

        while let Ok(Command::TakePhoto(tx)) = io.commands.try_recv() {
            let _ = tx.send(Err("phone not connected".into()));
        }
        sleep(backoff).await;
    }
}
async fn handshake(conn: &mut Conn) -> anyhow::Result<proto::Hello> {
    let frame = timeout(Duration::from_secs(1), conn.next())
        .await
        .context("no HELLO within 1 second (is the app running?)")?
        .ok_or_else(|| anyhow!("connection closed before HELLO"))?
        .context("read error before HELLO")?;

    match proto::parse(frame.freeze())? {
        proto::Message::Hello(h) => Ok(h),
        _ => bail!("first message was not HELLO"),
    }
}

async fn pump(
    conn: &mut Conn,
    io: &mut Io,
    pending: &mut HashMap<u32, PhotoReply>,
) -> anyhow::Result<()> {
    let mut next_id: u32 = 1;

    loop {
        tokio::select! {
            frame = conn.next() => {
                let Some(frame) = frame else { return Ok(()) };
                match proto::parse(frame?.freeze())? {
                    proto::Message::Preview { seq, jpeg } => {
                        io.preview.send_replace(Some(PreviewFrame { seq, jpeg }));
                    }
                    proto::Message::Photo { request_id, width, height, jpeg } => {
                        on_photo(io, pending, Photo { request_id, width, height, jpeg });
                    }
                    proto::Message::Error { request_id, message } => match pending.remove(&request_id) {
                        Some(tx) => { let _ = tx.send(Err(message)); }
                        None => warn!("phone reported an error ({}): {}", request_id, message),
                    },
                    proto::Message::Hello(_) => warn!("unexpected second HELLO"),
                    proto::Message::Unknown(t) => debug!("ignoring unknown message type: {}", t),
                }
            }

            cmd = io.commands.recv() => {
                let Some(Command::TakePhoto(reply)) = cmd else {
                    bail!("command channel closed (all handles dropped)");
                };
                if reply.is_closed() {
                    continue;
                }
                let id = next_id;
                next_id = next_id.checked_add(1).unwrap_or(1);
                pending.insert(id, reply);
                conn.send(proto::encode_take_photo(id)).await?;
            }
        }
    }
}

fn on_photo(io: &Io, pending: &mut HashMap<u32, PhotoReply>, photo: Photo) {
    if u64::from(photo.width) * 2 != u64::from(photo.height) * 3 {
        let msg = format!("photo is {}x{}, not 3:2", photo.width, photo.height);
        warn!("{msg}");
        if let Some(tx) = pending.remove(&photo.request_id) {
            let _ = tx.send(Err(msg));
        }
        return;
    }

    if photo.request_id == 0 {
        let _ = io.events.send(Event::PhonePhoto(photo));
    } else if let Some(tx) = pending.remove(&photo.request_id) {
        let _ = tx.send(Ok(photo));
    } else {
        debug!(
            "photo arrived with nobody waiting, id: {}",
            photo.request_id
        );
    }
}
