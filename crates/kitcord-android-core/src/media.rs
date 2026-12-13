//! Bounded Android media ingress/egress shared by Kotlin capture workers and Rust transports.
//!
//! Audio is normalized to 48 kHz mono, 20 ms frames. Video is handed over as bounded raw
//! frames; the existing voice crate remains responsible for encoding and packetization.

use std::{
    collections::HashMap,
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicI64, Ordering},
        mpsc::{self, Receiver, SyncSender, TryRecvError, TrySendError},
    },
};

pub const AUDIO_SAMPLES_PER_FRAME: usize = 960;
pub const AUDIO_QUEUE_FRAMES: usize = 8;
pub const VIDEO_QUEUE_FRAMES: usize = 1;
pub const MAX_VIDEO_WIDTH: u32 = 3840;
pub const MAX_VIDEO_HEIGHT: u32 = 2160;
pub const MAX_VIDEO_BYTES: usize = MAX_VIDEO_WIDTH as usize * MAX_VIDEO_HEIGHT as usize * 4;

pub const STATUS_OK: i32 = 0;
pub const STATUS_QUEUE_FULL: i32 = 1;
pub const STATUS_INVALID_HANDLE: i32 = -1;
pub const STATUS_INVALID_FRAME: i32 = -2;
pub const STATUS_JNI_ERROR: i32 = -3;

pub type AudioFrame = [f32; AUDIO_SAMPLES_PER_FRAME];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum VideoFormat {
    Rgb24,
    Rgba8888,
}

#[derive(Debug)]
pub struct VideoFrame {
    pub width: u32,
    pub height: u32,
    pub stride: usize,
    pub format: VideoFormat,
    pub data: Vec<u8>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PushError {
    InvalidFrame,
    QueueFull,
}

pub struct MediaSession {
    microphone_send: SyncSender<AudioFrame>,
    microphone_receive: Mutex<Option<Receiver<AudioFrame>>>,
    playback_send: SyncSender<AudioFrame>,
    playback_receive: Mutex<Receiver<AudioFrame>>,
    camera_send: SyncSender<VideoFrame>,
    camera_receive: Mutex<Option<Receiver<VideoFrame>>>,
    screen_send: SyncSender<VideoFrame>,
    screen_receive: Mutex<Option<Receiver<VideoFrame>>>,
}

impl MediaSession {
    fn new() -> Self {
        let (microphone_send, microphone_receive) = mpsc::sync_channel(AUDIO_QUEUE_FRAMES);
        let (playback_send, playback_receive) = mpsc::sync_channel(AUDIO_QUEUE_FRAMES);
        let (camera_send, camera_receive) = mpsc::sync_channel(VIDEO_QUEUE_FRAMES);
        let (screen_send, screen_receive) = mpsc::sync_channel(VIDEO_QUEUE_FRAMES);

        Self {
            microphone_send,
            microphone_receive: Mutex::new(Some(microphone_receive)),
            playback_send,
            playback_receive: Mutex::new(playback_receive),
            camera_send,
            camera_receive: Mutex::new(Some(camera_receive)),
            screen_send,
            screen_receive: Mutex::new(Some(screen_receive)),
        }
    }

    /// Converts one 20 ms PCM16 microphone block to the voice pipeline's float format.
    pub fn push_microphone_pcm16(&self, samples: &[i16]) -> Result<(), PushError> {
        if samples.len() != AUDIO_SAMPLES_PER_FRAME {
            return Err(PushError::InvalidFrame);
        }
        let frame = std::array::from_fn(|index| f32::from(samples[index]) / 32768.0);
        self.microphone_send.try_send(frame).map_err(|error| match error {
            TrySendError::Full(_) => PushError::QueueFull,
            TrySendError::Disconnected(_) => PushError::QueueFull,
        })
    }

    /// Takes the microphone receiver once; a voice transport owns it for the call lifetime.
    pub fn take_microphone_receiver(&self) -> Option<Receiver<AudioFrame>> {
        self.microphone_receive
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take()
    }

    /// A voice transport writes its mixed 20 ms frames here for Android AudioTrack.
    pub fn playback_sender(&self) -> SyncSender<AudioFrame> {
        self.playback_send.clone()
    }

    /// Fills one PCM16 output block. Returns false and writes silence when no voice frame is ready.
    pub fn pull_playback_pcm16(&self, output: &mut [i16]) -> Result<bool, PushError> {
        if output.len() != AUDIO_SAMPLES_PER_FRAME {
            return Err(PushError::InvalidFrame);
        }
        let frame = {
            let receiver = self
                .playback_receive
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            match receiver.try_recv() {
                Ok(frame) => Some(frame),
                Err(TryRecvError::Empty | TryRecvError::Disconnected) => None,
            }
        };
        let Some(frame) = frame else {
            output.fill(0);
            return Ok(false);
        };
        for (target, sample) in output.iter_mut().zip(frame) {
            let scaled = (sample.clamp(-1.0, 1.0) * 32768.0).round();
            *target = scaled.clamp(f32::from(i16::MIN), f32::from(i16::MAX)) as i16;
        }
        Ok(true)
    }

    pub fn take_camera_receiver(&self) -> Option<Receiver<VideoFrame>> {
        self.camera_receive
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take()
    }

    pub fn take_screen_receiver(&self) -> Option<Receiver<VideoFrame>> {
        self.screen_receive
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take()
    }

    pub fn push_camera_rgb(
        &self,
        width: u32,
        height: u32,
        data: Vec<u8>,
    ) -> Result<(), PushError> {
        let Some(expected) = packed_size(width, height, 3) else {
            return Err(PushError::InvalidFrame);
        };
        if data.len() != expected {
            return Err(PushError::InvalidFrame);
        }
        self.camera_send
            .try_send(VideoFrame {
                width,
                height,
                stride: width as usize * 3,
                format: VideoFormat::Rgb24,
                data,
            })
            .map_err(|_| PushError::QueueFull)
    }

    pub fn push_screen_rgba(
        &self,
        width: u32,
        height: u32,
        stride: usize,
        data: Vec<u8>,
    ) -> Result<(), PushError> {
        let Some(min_stride) = (width as usize).checked_mul(4) else {
            return Err(PushError::InvalidFrame);
        };
        let Some(expected) = valid_strided_size(width, height, stride, min_stride) else {
            return Err(PushError::InvalidFrame);
        };
        if data.len() != expected {
            return Err(PushError::InvalidFrame);
        }
        self.screen_send
            .try_send(VideoFrame {
                width,
                height,
                stride,
                format: VideoFormat::Rgba8888,
                data,
            })
            .map_err(|_| PushError::QueueFull)
    }

    /// Test/adapter hook for a platform audio output worker.
    pub fn push_playback_frame(&self, frame: AudioFrame) -> Result<(), PushError> {
        self.playback_send.try_send(frame).map_err(|_| PushError::QueueFull)
    }
}

fn packed_size(width: u32, height: u32, bytes_per_pixel: usize) -> Option<usize> {
    if width == 0 || height == 0 || width > MAX_VIDEO_WIDTH || height > MAX_VIDEO_HEIGHT {
        return None;
    }
    let bytes = (width as usize)
        .checked_mul(height as usize)?
        .checked_mul(bytes_per_pixel)?;
    (bytes <= MAX_VIDEO_BYTES).then_some(bytes)
}

fn valid_strided_size(
    width: u32,
    height: u32,
    stride: usize,
    min_stride: usize,
) -> Option<usize> {
    if width == 0
        || height == 0
        || width > MAX_VIDEO_WIDTH
        || height > MAX_VIDEO_HEIGHT
        || stride < min_stride
    {
        return None;
    }
    let bytes = stride.checked_mul(height as usize)?;
    (bytes <= MAX_VIDEO_BYTES).then_some(bytes)
}

fn registry() -> &'static Mutex<HashMap<i64, Arc<MediaSession>>> {
    static REGISTRY: OnceLock<Mutex<HashMap<i64, Arc<MediaSession>>>> = OnceLock::new();
    REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

pub fn create_session() -> i64 {
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    let session = Arc::new(MediaSession::new());
    registry()
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .insert(handle, session);
    handle
}

pub fn close_session(handle: i64) -> bool {
    registry()
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .remove(&handle)
        .is_some()
}

pub fn get_session(handle: i64) -> Option<Arc<MediaSession>> {
    registry()
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .get(&handle)
        .cloned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn microphone_pcm_is_converted_and_bounded() {
        let session = MediaSession::new();
        let receiver = session.take_microphone_receiver().unwrap();
        let input = std::array::from_fn::<_, AUDIO_SAMPLES_PER_FRAME, _>(|index| {
            if index == 0 { i16::MIN } else { i16::MAX }
        });
        session.push_microphone_pcm16(&input).unwrap();
        let frame = receiver.try_recv().unwrap();
        assert_eq!(frame[0], -1.0);
        assert!(frame[1] > 0.99);
        assert!(session.take_microphone_receiver().is_none());
    }

    #[test]
    fn microphone_queue_refuses_to_grow_without_bound() {
        let session = MediaSession::new();
        let input = [0_i16; AUDIO_SAMPLES_PER_FRAME];
        for _ in 0..AUDIO_QUEUE_FRAMES {
            session.push_microphone_pcm16(&input).unwrap();
        }
        assert_eq!(
            session.push_microphone_pcm16(&input),
            Err(PushError::QueueFull)
        );
    }

    #[test]
    fn playback_uses_silence_when_empty_and_clamps_samples() {
        let session = MediaSession::new();
        let mut output = [1_i16; AUDIO_SAMPLES_PER_FRAME];
        assert!(!session.pull_playback_pcm16(&mut output).unwrap());
        assert!(output.iter().all(|sample| *sample == 0));

        let mut frame = [0.0; AUDIO_SAMPLES_PER_FRAME];
        frame[0] = -1.0;
        frame[1] = 1.0;
        session.push_playback_frame(frame).unwrap();
        assert!(session.pull_playback_pcm16(&mut output).unwrap());
        assert_eq!(output[0], i16::MIN);
        assert_eq!(output[1], i16::MAX);
    }

    #[test]
    fn video_frames_are_validated_before_queueing() {
        let session = MediaSession::new();
        assert_eq!(
            session.push_camera_rgb(2, 2, vec![0; 11]),
            Err(PushError::InvalidFrame)
        );
        session.push_camera_rgb(2, 2, vec![0; 12]).unwrap();
        let frame = session.take_camera_receiver().unwrap().try_recv().unwrap();
        assert_eq!(frame.format, VideoFormat::Rgb24);
        assert_eq!(frame.stride, 6);
    }

    #[test]
    fn screen_frame_honors_pixel_stride_and_bounds() {
        let session = MediaSession::new();
        assert_eq!(
            session.push_screen_rgba(2, 2, 4, vec![0; 32]),
            Err(PushError::InvalidFrame)
        );
        session.push_screen_rgba(2, 2, 12, vec![0; 24]).unwrap();
        let frame = session.take_screen_receiver().unwrap().try_recv().unwrap();
        assert_eq!(frame.stride, 12);
        assert_eq!(frame.format, VideoFormat::Rgba8888);
    }

    #[test]
    fn registry_handles_are_unique_and_closable() {
        let first = create_session();
        let second = create_session();
        assert_ne!(first, second);
        assert!(get_session(first).is_some());
        assert!(close_session(first));
        assert!(get_session(first).is_none());
        assert!(close_session(second));
    }
}
