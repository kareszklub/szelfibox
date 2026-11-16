use bytes::{Buf, BufMut, Bytes, BytesMut};
use serde::Deserialize;

pub const MAX_FRAME: usize = 64 * 1024 * 1024; // 64 MiB

const T_HELLO: u8 = 0x01;
const T_PREVIEW: u8 = 0x02;
const T_PHOTO: u8 = 0x03;
const T_ERROR: u8 = 0x04;
const T_TAKE_PHOTO: u8 = 0x10;

#[derive(Debug, Clone, Deserialize)]
pub struct Hello {
    pub proto: u32,
    pub device: String,
    pub preview: PreviewInfo,
    pub still: StillInfo,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PreviewInfo {
    pub codec: String,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
}

#[derive(Debug, Clone, Deserialize)]
pub struct StillInfo {
    pub codec: String,
    pub aspect: String,
}

/// Phone -> host messages.
#[derive(Debug)]
pub enum Message {
    Hello(Hello),
    Preview {
        seq: u32,
        jpeg: Bytes,
    },
    Photo {
        request_id: u32,
        width: u32,
        height: u32,
        jpeg: Bytes,
    },
    Error {
        request_id: u32,
        message: String,
    },
    Unknown(u8),
}

#[derive(Debug, thiserror::Error)]
pub enum ProtoError {
    #[error("empty frame")]
    Empty,
    #[error("truncated {0} frame")]
    Truncated(&'static str),
    #[error("bad HELLO json: {0}")]
    BadHello(#[from] serde_json::Error),
}

fn need(b: &Bytes, n: usize, what: &'static str) -> Result<(), ProtoError> {
    if b.remaining() < n {
        Err(ProtoError::Truncated(what))
    } else {
        Ok(())
    }
}

pub fn parse(mut frame: Bytes) -> Result<Message, ProtoError> {
    if !frame.has_remaining() {
        return Err(ProtoError::Empty);
    }
    match frame.get_u8() {
        T_HELLO => Ok(Message::Hello(serde_json::from_slice(&frame)?)),
        T_PREVIEW => {
            need(&frame, 4, "PREVIEW")?;
            let seq = frame.get_u32();
            Ok(Message::Preview { seq, jpeg: frame })
        }
        T_PHOTO => {
            need(&frame, 12, "PHOTO")?;
            let request_id = frame.get_u32();
            let width = frame.get_u32();
            let height = frame.get_u32();
            Ok(Message::Photo {
                request_id,
                width,
                height,
                jpeg: frame,
            })
        }
        T_ERROR => {
            need(&frame, 4, "ERROR")?;
            let request_id = frame.get_u32();
            let message = String::from_utf8_lossy(&frame).into_owned();
            Ok(Message::Error {
                request_id,
                message,
            })
        }
        other => Ok(Message::Unknown(other)),
    }
}

pub fn encode_take_photo(request_id: u32) -> Bytes {
    let mut b = BytesMut::with_capacity(5);
    b.put_u8(T_TAKE_PHOTO);
    b.put_u32(request_id);
    b.freeze()
}
