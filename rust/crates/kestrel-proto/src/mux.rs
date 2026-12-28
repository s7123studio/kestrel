#![allow(clippy::type_complexity, clippy::while_let_loop)]

use std::collections::HashMap;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Arc;

use bytes::Bytes;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::{mpsc, Mutex};

use crate::codec::{Channel, Frame, FrameFlags, ProtocolError};

const STREAM_QUEUE_DEPTH: usize = 128;

#[derive(Clone)]
pub struct MuxHandle {
    tx_out: mpsc::Sender<Frame>,
    streams: Arc<Mutex<HashMap<(Channel, u32), mpsc::Sender<Frame>>>>,
    next_stream_id: Arc<AtomicU32>,
}

pub struct MuxStream {
    channel: Channel,
    stream_id: u32,
    tx_out: mpsc::Sender<Frame>,
    rx_in: mpsc::Receiver<Frame>,
}

pub struct MuxConnection {
    handle: MuxHandle,
    incoming_rx: mpsc::Receiver<MuxStream>,
}

impl MuxConnection {
    pub fn spawn<IO>(io: IO, is_host: bool) -> Self
    where
        IO: AsyncRead + AsyncWrite + Send + Unpin + 'static,
    {
        let (mut reader, mut writer) = tokio::io::split(io);
        let (tx_out, mut rx_out) = mpsc::channel::<Frame>(256);
        let (incoming_tx, incoming_rx) = mpsc::channel::<MuxStream>(64);
        let streams: Arc<Mutex<HashMap<(Channel, u32), mpsc::Sender<Frame>>>> =
            Arc::new(Mutex::new(HashMap::new()));

        // Host uses odd stream IDs (1, 3, 5...); guest uses even stream IDs (2, 4, 6...)
        let start_id = if is_host { 1 } else { 2 };
        let handle = MuxHandle {
            tx_out: tx_out.clone(),
            streams: streams.clone(),
            next_stream_id: Arc::new(AtomicU32::new(start_id)),
        };

        // Writer loop
        tokio::spawn(async move {
            while let Some(frame) = rx_out.recv().await {
                if frame.write_to(&mut writer).await.is_err() {
                    break;
                }
            }
        });

        // Reader / demux loop
        let reader_tx_out = tx_out;
        let reader_streams = streams;
        tokio::spawn(async move {
            loop {
                match Frame::read_from(&mut reader).await {
                    Ok(frame) => {
                        let key = (frame.header.channel, frame.header.stream_id);
                        let is_close = frame.header.flags.contains(FrameFlags::CLOSE_STREAM);
                        let existing = {
                            let map = reader_streams.lock().await;
                            map.get(&key).cloned()
                        };

                        if let Some(tx) = existing {
                            let _ = tx.send(frame).await;
                            if is_close {
                                reader_streams.lock().await.remove(&key);
                            }
                        } else {
                            let (stx, srx) = mpsc::channel(STREAM_QUEUE_DEPTH);
                            let _ = stx.send(frame).await;
                            if !is_close {
                                reader_streams.lock().await.insert(key, stx);
                            }
                            let stream = MuxStream {
                                channel: key.0,
                                stream_id: key.1,
                                tx_out: reader_tx_out.clone(),
                                rx_in: srx,
                            };
                            if incoming_tx.send(stream).await.is_err() {
                                break;
                            }
                        }
                    }
                    Err(_) => break,
                }
            }
            reader_streams.lock().await.clear();
        });

        Self {
            handle,
            incoming_rx,
        }
    }

    pub fn handle(&self) -> MuxHandle {
        self.handle.clone()
    }

    pub async fn accept_stream(&mut self) -> Option<MuxStream> {
        self.incoming_rx.recv().await
    }
}

impl MuxHandle {
    pub async fn open_stream(&self, channel: Channel) -> Result<MuxStream, ProtocolError> {
        let stream_id = self.next_stream_id.fetch_add(2, Ordering::Relaxed);
        let (stx, srx) = mpsc::channel(STREAM_QUEUE_DEPTH);
        self.streams.lock().await.insert((channel, stream_id), stx);

        let open_frame = Frame::new(channel, stream_id, FrameFlags::OPEN_STREAM, Bytes::new());
        self.tx_out
            .send(open_frame)
            .await
            .map_err(|_| ProtocolError::Closed)?;

        Ok(MuxStream {
            channel,
            stream_id,
            tx_out: self.tx_out.clone(),
            rx_in: srx,
        })
    }
}

impl MuxStream {
    pub fn channel(&self) -> Channel {
        self.channel
    }

    pub fn stream_id(&self) -> u32 {
        self.stream_id
    }

    pub async fn send_bytes(&self, data: impl Into<Bytes>) -> Result<(), ProtocolError> {
        let frame = Frame::new(self.channel, self.stream_id, FrameFlags::NONE, data);
        self.tx_out
            .send(frame)
            .await
            .map_err(|_| ProtocolError::Closed)
    }

    pub async fn send_prost<M: prost::Message>(&self, msg: &M) -> Result<(), ProtocolError> {
        let frame = Frame::from_prost(self.channel, self.stream_id, FrameFlags::NONE, msg);
        self.tx_out
            .send(frame)
            .await
            .map_err(|_| ProtocolError::Closed)
    }

    pub async fn recv(&mut self) -> Option<Frame> {
        self.rx_in.recv().await
    }

    pub async fn close(self) -> Result<(), ProtocolError> {
        let frame = Frame::new(
            self.channel,
            self.stream_id,
            FrameFlags::CLOSE_STREAM,
            Bytes::new(),
        );
        self.tx_out
            .send(frame)
            .await
            .map_err(|_| ProtocolError::Closed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn multiplex_parallel_channels() {
        let (host_io, guest_io) = tokio::io::duplex(16 * 1024);
        let host_mux = MuxConnection::spawn(host_io, true);
        let mut guest_mux = MuxConnection::spawn(guest_io, false);

        let host_handle = host_mux.handle();
        let pty_stream = host_handle.open_stream(Channel::Pty).await.unwrap();
        pty_stream.send_bytes("ls -la\n").await.unwrap();

        let mut accepted = guest_mux.accept_stream().await.unwrap();
        assert_eq!(accepted.channel(), Channel::Pty);
        // First frame is OPEN_STREAM
        let open_f = accepted.recv().await.unwrap();
        assert!(open_f.header.flags.contains(FrameFlags::OPEN_STREAM));
        let data_f = accepted.recv().await.unwrap();
        assert_eq!(&data_f.payload[..], b"ls -la\n");
    }
}
