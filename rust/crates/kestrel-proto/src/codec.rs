use bitflags::bitflags;
use bytes::{Buf, BufMut, Bytes, BytesMut};
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const MAGIC: [u8; 4] = *b"KST1";
pub const PROTOCOL_VERSION: u8 = 1;
pub const HEADER_LEN: usize = 16;
pub const MAX_FRAME_PAYLOAD: usize = 16 * 1024 * 1024; // 16 MiB cap

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("invalid frame magic: {0:?}")]
    InvalidMagic([u8; 4]),
    #[error("unsupported protocol version: {0}")]
    UnsupportedVersion(u8),
    #[error("unknown channel id: {0}")]
    UnknownChannel(u8),
    #[error("payload length {0} exceeds maximum {MAX_FRAME_PAYLOAD}")]
    PayloadTooLarge(usize),
    #[error("protobuf decode error: {0}")]
    Decode(#[from] prost::DecodeError),
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("connection closed")]
    Closed,
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Channel {
    Control = 1,
    Pty = 2,
    Clipboard = 3,
    Audio = 4,
    PortForward = 5,
    FilesystemSaf = 6,
    UsbIp = 7,
    DisplayControl = 8,
}

impl TryFrom<u8> for Channel {
    type Error = ProtocolError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            1 => Ok(Self::Control),
            2 => Ok(Self::Pty),
            3 => Ok(Self::Clipboard),
            4 => Ok(Self::Audio),
            5 => Ok(Self::PortForward),
            6 => Ok(Self::FilesystemSaf),
            7 => Ok(Self::UsbIp),
            8 => Ok(Self::DisplayControl),
            other => Err(ProtocolError::UnknownChannel(other)),
        }
    }
}

bitflags! {
    #[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
    pub struct FrameFlags: u16 {
        const NONE        = 0x0000;
        const OPEN_STREAM = 0x0001;
        const CLOSE_STREAM = 0x0002;
        const ACK         = 0x0004;
        const COMPRESSED  = 0x0008;
        const PRIORITY    = 0x0010;
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameHeader {
    pub version: u8,
    pub channel: Channel,
    pub flags: FrameFlags,
    pub stream_id: u32,
    pub payload_len: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub header: FrameHeader,
    pub payload: Bytes,
}

impl Frame {
    pub fn new(
        channel: Channel,
        stream_id: u32,
        flags: FrameFlags,
        payload: impl Into<Bytes>,
    ) -> Self {
        let payload = payload.into();
        Self {
            header: FrameHeader {
                version: PROTOCOL_VERSION,
                channel,
                flags,
                stream_id,
                payload_len: payload.len() as u32,
            },
            payload,
        }
    }

    pub fn from_prost<M: prost::Message>(
        channel: Channel,
        stream_id: u32,
        flags: FrameFlags,
        msg: &M,
    ) -> Self {
        let mut buf = BytesMut::with_capacity(msg.encoded_len());
        msg.encode(&mut buf)
            .expect("encoding to BytesMut cannot fail");
        Self::new(channel, stream_id, flags, buf.freeze())
    }

    pub fn decode_prost<M: prost::Message + Default>(&self) -> Result<M, ProtocolError> {
        Ok(M::decode(self.payload.as_ref())?)
    }

    pub fn encode_to_bytes(&self) -> Result<Bytes, ProtocolError> {
        if self.payload.len() > MAX_FRAME_PAYLOAD {
            return Err(ProtocolError::PayloadTooLarge(self.payload.len()));
        }
        let mut buf = BytesMut::with_capacity(HEADER_LEN + self.payload.len());
        buf.put_slice(&MAGIC);
        buf.put_u8(self.header.version);
        buf.put_u8(self.header.channel as u8);
        buf.put_u16(self.header.flags.bits());
        buf.put_u32(self.header.stream_id);
        buf.put_u32(self.payload.len() as u32);
        buf.put_slice(&self.payload);
        Ok(buf.freeze())
    }

    pub async fn write_to<W: AsyncWrite + Unpin>(
        &self,
        writer: &mut W,
    ) -> Result<(), ProtocolError> {
        let encoded = self.encode_to_bytes()?;
        writer.write_all(&encoded).await?;
        writer.flush().await?;
        Ok(())
    }

    pub async fn read_from<R: AsyncRead + Unpin>(reader: &mut R) -> Result<Self, ProtocolError> {
        let mut hdr = [0u8; HEADER_LEN];
        match reader.read_exact(&mut hdr).await {
            Ok(_) => {}
            Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => {
                return Err(ProtocolError::Closed);
            }
            Err(e) => return Err(ProtocolError::Io(e)),
        }

        let mut cursor = &hdr[..];
        let mut magic = [0u8; 4];
        cursor.copy_to_slice(&mut magic);
        if magic != MAGIC {
            return Err(ProtocolError::InvalidMagic(magic));
        }

        let version = cursor.get_u8();
        if version != PROTOCOL_VERSION {
            return Err(ProtocolError::UnsupportedVersion(version));
        }

        let channel = Channel::try_from(cursor.get_u8())?;
        let flags = FrameFlags::from_bits_truncate(cursor.get_u16());
        let stream_id = cursor.get_u32();
        let payload_len = cursor.get_u32() as usize;

        if payload_len > MAX_FRAME_PAYLOAD {
            return Err(ProtocolError::PayloadTooLarge(payload_len));
        }

        let mut payload = vec![0u8; payload_len];
        if payload_len > 0 {
            reader.read_exact(&mut payload).await?;
        }

        Ok(Self {
            header: FrameHeader {
                version,
                channel,
                flags,
                stream_id,
                payload_len: payload_len as u32,
            },
            payload: Bytes::from(payload),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::messages::{PingRequest, PingResponse};

    #[tokio::test]
    async fn roundtrip_frame_over_duplex() {
        let (mut client, mut server) = tokio::io::duplex(4096);
        let req = PingRequest {
            client_timestamp_ms: 1735291200000,
            nonce: "kestrel-hello".to_string(),
        };
        let frame = Frame::from_prost(Channel::Control, 42, FrameFlags::PRIORITY, &req);
        frame.write_to(&mut client).await.unwrap();

        let received = Frame::read_from(&mut server).await.unwrap();
        assert_eq!(received.header.channel, Channel::Control);
        assert_eq!(received.header.stream_id, 42);
        assert!(received.header.flags.contains(FrameFlags::PRIORITY));
        let decoded: PingRequest = received.decode_prost().unwrap();
        assert_eq!(decoded, req);

        let resp = PingResponse {
            client_timestamp_ms: decoded.client_timestamp_ms,
            guest_timestamp_ms: 1735291200005,
            uptime_ms: 12345,
            guest_version: "1.0.0-alpha.1".to_string(),
            nonce: decoded.nonce,
        };
        Frame::from_prost(Channel::Control, 42, FrameFlags::ACK, &resp)
            .write_to(&mut server)
            .await
            .unwrap();

        let reply = Frame::read_from(&mut client).await.unwrap();
        let decoded_resp: PingResponse = reply.decode_prost().unwrap();
        assert_eq!(decoded_resp, resp);
    }
}
