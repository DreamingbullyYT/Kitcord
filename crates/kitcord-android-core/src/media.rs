//! Bounded Android media ingress/egress shared by Kotlin capture workers and Rust transports.
//!
//! Audio is normalized to 48 kHz mono, 20 ms frames. Video is handed over as bounded raw
//! frames; the existing voice crate remains responsible for encoding and packetization.

use client_core::voice::{Secret as VoiceSecret, VoiceConnection};
use discord_voice::{
	Controls, Identity, PlaybackFrame, Status,
	camera::{AndroidEncoder, request_keyframe},
	camera_video::Frame as CameraVideoFrame,
	run_stream, run_with_identity, screen,
};
use model::Id;
use std::{
	collections::HashMap,
	sync::{
		Arc, Mutex, OnceLock,
		atomic::{AtomicBool, AtomicI32, AtomicI64, Ordering},
		mpsc::{self, Receiver, SyncSender, TryRecvError, TrySendError},
	},
	thread::{self, JoinHandle as ThreadJoinHandle},
	time::Duration,
};
use tokio::{
	runtime::{Builder, Runtime},
	sync::watch,
	task::JoinHandle,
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
pub const STATUS_VOICE_BUSY: i32 = -4;
pub const STATUS_INVALID_CREDENTIALS: i32 = -5;
pub const STATUS_VOICE_NOT_STARTED: i32 = -6;

pub const VOICE_STATUS_IDLE: i32 = 0;
pub const VOICE_STATUS_CONNECTING: i32 = 1;
pub const VOICE_STATUS_DISCOVERING: i32 = 2;
pub const VOICE_STATUS_TRANSPORT_READY: i32 = 3;
pub const VOICE_STATUS_SECURING: i32 = 4;
pub const VOICE_STATUS_WAITING: i32 = 5;
pub const VOICE_STATUS_READY: i32 = 6;
pub const VOICE_STATUS_REMOTE_AUDIO: i32 = 7;
pub const VOICE_STATUS_OTHER: i32 = 8;
pub const VOICE_STATUS_FAILED: i32 = 9;

pub const SCREEN_STATUS_IDLE: i32 = 0;
pub const SCREEN_STATUS_CONNECTING: i32 = 1;
pub const SCREEN_STATUS_SECURING: i32 = 2;
pub const SCREEN_STATUS_READY: i32 = 3;
pub const SCREEN_STATUS_FAILED: i32 = 4;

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
	voice_task: Mutex<Option<JoinHandle<()>>>,
	voice_bridge: Mutex<Option<ThreadJoinHandle<()>>>,
	voice_bridge_stop: Mutex<Option<Arc<AtomicBool>>>,
	voice_controls: Mutex<Option<watch::Sender<Controls>>>,
	voice_status: Arc<AtomicI32>,
	camera_generation: Arc<AtomicI64>,
	camera_bridge: Mutex<Option<ThreadJoinHandle<()>>>,
	camera_bridge_stop: Mutex<Option<Arc<AtomicBool>>>,
	voice_identity: Mutex<Option<Arc<Identity>>>,
	screen_task: Mutex<Option<JoinHandle<()>>>,
	screen_bridge: Mutex<Option<ThreadJoinHandle<()>>>,
	screen_bridge_stop: Mutex<Option<Arc<AtomicBool>>>,
	screen_status: Arc<AtomicI32>,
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
			voice_task: Mutex::new(None),
			voice_bridge: Mutex::new(None),
			voice_bridge_stop: Mutex::new(None),
			voice_controls: Mutex::new(None),
			voice_status: Arc::new(AtomicI32::new(VOICE_STATUS_IDLE)),
			camera_generation: Arc::new(AtomicI64::new(0)),
			camera_bridge: Mutex::new(None),
			camera_bridge_stop: Mutex::new(None),
			voice_identity: Mutex::new(None),
			screen_task: Mutex::new(None),
			screen_bridge: Mutex::new(None),
			screen_bridge_stop: Mutex::new(None),
			screen_status: Arc::new(AtomicI32::new(SCREEN_STATUS_IDLE)),
		}
	}

	/// Starts the existing voice transport with short-lived voice-server credentials.
	pub fn start_voice(&self, credentials: VoiceConnection) -> Result<(), i32> {
		let mut task_slot = self
			.voice_task
			.lock()
			.unwrap_or_else(|error| error.into_inner());
		if task_slot.as_ref().is_some_and(|task| !task.is_finished()) {
			return Err(STATUS_VOICE_BUSY);
		}
		task_slot.take();

		if let Some(stop) = self
			.voice_bridge_stop
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			stop.store(true, Ordering::Release);
		}
		if let Some(bridge) = self
			.voice_bridge
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			let _ = bridge.join();
		}
		let microphone = self
			.take_microphone_receiver()
			.ok_or(STATUS_VOICE_NOT_STARTED)?;
		let camera_input = self
			.take_camera_receiver()
			.ok_or(STATUS_VOICE_NOT_STARTED)?;
		let (camera_send, camera_receive) =
			mpsc::sync_channel::<CameraVideoFrame>(VIDEO_QUEUE_FRAMES + 1);
		let camera_generation = self.camera_generation.clone();
		let camera_bridge_stop = Arc::new(AtomicBool::new(false));
		let camera_stop_for_thread = camera_bridge_stop.clone();
		let camera_bridge = thread::Builder::new()
			.name("kitcord-android-camera-encoder".into())
			.spawn(move || {
				let Ok(mut encoder) = AndroidEncoder::new(Default::default()) else {
					return;
				};
				let origin = std::time::Instant::now();
				let mut sequence = 0_u64;
				while !camera_stop_for_thread.load(Ordering::Acquire) {
					let raw = match camera_input.recv_timeout(Duration::from_millis(50)) {
						Ok(frame) => frame,
						Err(mpsc::RecvTimeoutError::Timeout) => continue,
						Err(mpsc::RecvTimeoutError::Disconnected) => break,
					};
					let generation = camera_generation.load(Ordering::Acquire);
					if generation <= 0 {
						continue;
					}
					let encoded = match encoder.encode(raw.width, raw.height, raw.data) {
						Ok(frame) => frame,
						Err(_) => {
							request_keyframe();
							continue;
						}
					};
					if encoded.h264.is_empty() {
						continue;
					}
					let timestamp = (origin.elapsed().as_micros().saturating_mul(90) / 1_000)
						.min(u128::from(u32::MAX)) as u32;
					let frame = CameraVideoFrame {
						generation: generation as u64,
						sequence,
						keyframe: encoded.keyframe,
						timestamp,
						data: encoded.h264,
					};
					sequence = sequence.wrapping_add(1);
					if camera_send.try_send(frame).is_err() {
						request_keyframe();
					}
				}
			})
			.map_err(|_| STATUS_JNI_ERROR)?;
		let (playback_send, playback_receive) =
			mpsc::sync_channel::<PlaybackFrame>(AUDIO_QUEUE_FRAMES);
		let output = self.playback_send.clone();
		let bridge_stop = Arc::new(AtomicBool::new(false));
		let stop_for_thread = bridge_stop.clone();
		let bridge = thread::Builder::new()
			.name("kitcord-android-playback-bridge".into())
			.spawn(move || {
				while !stop_for_thread.load(Ordering::Acquire) {
					match playback_receive.recv_timeout(Duration::from_millis(50)) {
						Ok(frame) => {
							let _ = output.try_send(frame.samples);
						}
						Err(mpsc::RecvTimeoutError::Timeout) => {}
						Err(mpsc::RecvTimeoutError::Disconnected) => break,
					}
				}
			})
			.map_err(|_| STATUS_JNI_ERROR)?;

		let mut initial_controls = Controls::default();
		initial_controls.camera = self.camera_generation.load(Ordering::Acquire).max(0) as u64;
		let (control_send, control_receive) = watch::channel(initial_controls);
		let status = self.voice_status.clone();
		status.store(VOICE_STATUS_CONNECTING, Ordering::Release);
		let emit_status = status.clone();
		let identity = Identity::generate();
		let task_identity = identity.clone();
		let task = voice_runtime().spawn(async move {
			let result = run_with_identity(
				credentials,
				microphone,
				playback_send,
				control_receive,
				Some(camera_receive),
				None,
				[None, None],
				move |event| {
					emit_status.store(voice_status_code(event), Ordering::Release);
					Ok(())
				},
				task_identity,
			)
			.await;
			status.store(
				if result.is_ok() {
					VOICE_STATUS_IDLE
				} else {
					VOICE_STATUS_FAILED
				},
				Ordering::Release,
			);
		});

		*self
			.voice_controls
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(control_send);
		*self
			.voice_bridge_stop
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(bridge_stop);
		*self
			.voice_bridge
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(bridge);
		*self
			.camera_bridge_stop
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(camera_bridge_stop);
		*self
			.camera_bridge
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(camera_bridge);
		*self
			.voice_identity
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(identity);
		*task_slot = Some(task);
		Ok(())
	}

	pub fn stop_voice(&self) {
		self.stop_screen_stream();
		self.set_camera_generation(0);
		if let Some(task) = self
			.voice_task
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			task.abort();
		}
		self.voice_controls
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take();
		if let Some(stop) = self
			.voice_bridge_stop
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			stop.store(true, Ordering::Release);
		}
		if let Some(bridge) = self
			.voice_bridge
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			let _ = bridge.join();
		}
		if let Some(stop) = self
			.camera_bridge_stop
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			stop.store(true, Ordering::Release);
		}
		if let Some(bridge) = self
			.camera_bridge
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			let _ = bridge.join();
		}
		self.voice_identity
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take();
		self.voice_status
			.store(VOICE_STATUS_IDLE, Ordering::Release);
	}

	/// Starts the existing Go Live stream transport using the call's DAVE identity.
	/// The stream gateway has its own short-lived credentials returned by Discord.
	pub fn start_screen_stream(
		&self,
		credentials: VoiceConnection,
		width: u32,
		height: u32,
		fps: u32,
	) -> Result<(), i32> {
		if self
			.screen_task
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.as_ref()
			.is_some_and(|task| !task.is_finished())
		{
			return Err(STATUS_VOICE_BUSY);
		}
		let identity = self
			.voice_identity
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.clone()
			.ok_or(STATUS_VOICE_NOT_STARTED)?;
		let settings = screen::Settings {
			source: screen::SourceId::Display(1),
			width,
			height,
			fps,
			cursor: true,
			audio: false,
		};
		if !settings.valid() {
			return Err(STATUS_INVALID_FRAME);
		}
		let raw_frames = self
			.take_screen_receiver()
			.ok_or(STATUS_VOICE_NOT_STARTED)?;
		let (encoded_send, encoded_receive) = tokio::sync::mpsc::channel::<screen::EncodedFrame>(2);
		let (video, keyframe) =
			screen::android_video(settings, encoded_receive).map_err(|_| STATUS_INVALID_FRAME)?;
		let stop = Arc::new(AtomicBool::new(false));
		let stop_for_worker = stop.clone();
		let status = self.screen_status.clone();
		status.store(SCREEN_STATUS_CONNECTING, Ordering::Release);
		let worker = thread::Builder::new()
			.name("kitcord-android-screen-encoder".into())
			.spawn(move || {
				let mut encoder = match screen::AndroidEncoder::new(settings) {
					Ok(encoder) => encoder,
					Err(_) => {
						status.store(SCREEN_STATUS_FAILED, Ordering::Release);
						return;
					}
				};
				let origin = std::time::Instant::now();
				while !stop_for_worker.load(Ordering::Acquire) {
					let raw = match raw_frames.recv_timeout(Duration::from_millis(50)) {
						Ok(frame) => frame,
						Err(mpsc::RecvTimeoutError::Timeout) => continue,
						Err(mpsc::RecvTimeoutError::Disconnected) => break,
					};
					if raw.format != VideoFormat::Rgba8888 {
						status.store(SCREEN_STATUS_FAILED, Ordering::Release);
						break;
					}
					let frame = screen::RawFrame {
						width: raw.width,
						height: raw.height,
						stride: raw.stride,
						data: raw.data,
					};
					let force_keyframe = keyframe.swap(false, Ordering::AcqRel);
					let (data, is_keyframe) = match encoder.encode(&frame, force_keyframe) {
						Ok(encoded) => encoded,
						Err(_) => {
							keyframe.store(true, Ordering::Release);
							continue;
						}
					};
					if data.is_empty() {
						continue;
					}
					let timestamp = (origin.elapsed().as_micros().saturating_mul(90) / 1_000)
						.min(u128::from(u32::MAX)) as u32;
					let encoded = screen::EncodedFrame {
						data,
						timestamp,
						keyframe: is_keyframe,
						settings: None,
					};
					if encoded_send.try_send(encoded).is_err() {
						keyframe.store(true, Ordering::Release);
					}
				}
			})
			.map_err(|_| STATUS_JNI_ERROR)?;
		let stream_status = self.screen_status.clone();
		let event_status = stream_status.clone();
		let task = voice_runtime().spawn(async move {
			let result = run_stream(credentials, identity, video, move |event| {
				event_status.store(screen_status_code(event), Ordering::Release);
				Ok(())
			})
			.await;
			if result.is_err() {
				stream_status.store(SCREEN_STATUS_FAILED, Ordering::Release);
			} else {
				stream_status.store(SCREEN_STATUS_IDLE, Ordering::Release);
			}
		});
		*self
			.screen_bridge_stop
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(stop);
		*self
			.screen_bridge
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(worker);
		*self
			.screen_task
			.lock()
			.unwrap_or_else(|error| error.into_inner()) = Some(task);
		Ok(())
	}

	pub fn stop_screen_stream(&self) {
		if let Some(task) = self
			.screen_task
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			task.abort();
		}
		if let Some(stop) = self
			.screen_bridge_stop
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			stop.store(true, Ordering::Release);
		}
		if let Some(worker) = self
			.screen_bridge
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.take()
		{
			let _ = worker.join();
		}
		self.screen_status
			.store(SCREEN_STATUS_IDLE, Ordering::Release);
	}

	pub fn screen_status(&self) -> i32 {
		self.screen_status.load(Ordering::Acquire)
	}

	pub fn set_camera_generation(&self, generation: i64) -> i32 {
		if generation < 0 {
			return STATUS_INVALID_FRAME;
		}
		self.camera_generation.store(generation, Ordering::Release);
		if let Some(controls) = self
			.voice_controls
			.lock()
			.unwrap_or_else(|error| error.into_inner())
			.as_ref()
		{
			controls.send_modify(|current| current.camera = generation as u64);
		}
		STATUS_OK
	}

	pub fn voice_status(&self) -> i32 {
		self.voice_status.load(Ordering::Acquire)
	}

	/// Converts one 20 ms PCM16 microphone block to the voice pipeline's float format.
	pub fn push_microphone_pcm16(&self, samples: &[i16]) -> Result<(), PushError> {
		if samples.len() != AUDIO_SAMPLES_PER_FRAME {
			return Err(PushError::InvalidFrame);
		}
		let frame = std::array::from_fn(|index| f32::from(samples[index]) / 32768.0);
		self.microphone_send
			.try_send(frame)
			.map_err(|error| match error {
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

	pub fn push_camera_rgb(&self, width: u32, height: u32, data: Vec<u8>) -> Result<(), PushError> {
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
		self.playback_send
			.try_send(frame)
			.map_err(|_| PushError::QueueFull)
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

fn valid_strided_size(width: u32, height: u32, stride: usize, min_stride: usize) -> Option<usize> {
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
	let Some(session) = registry()
		.lock()
		.unwrap_or_else(|error| error.into_inner())
		.remove(&handle)
	else {
		return false;
	};
	session.stop_voice();
	true
}

fn voice_runtime() -> &'static Runtime {
	static RUNTIME: OnceLock<Runtime> = OnceLock::new();
	RUNTIME.get_or_init(|| {
		Builder::new_multi_thread()
			.worker_threads(2)
			.thread_name("kitcord-voice")
			.enable_all()
			.build()
			.expect("Kitcord voice runtime could not start")
	})
}

fn screen_status_code(status: Status) -> i32 {
	match status {
		Status::Connecting => SCREEN_STATUS_CONNECTING,
		Status::Securing => SCREEN_STATUS_SECURING,
		Status::Ready { .. } | Status::RemoteAudio => SCREEN_STATUS_READY,
		_ => SCREEN_STATUS_READY,
	}
}

fn voice_status_code(status: Status) -> i32 {
	match status {
		Status::Connecting => VOICE_STATUS_CONNECTING,
		Status::Discovering => VOICE_STATUS_DISCOVERING,
		Status::TransportReady => VOICE_STATUS_TRANSPORT_READY,
		Status::Securing => VOICE_STATUS_SECURING,
		Status::WaitingForPeer => VOICE_STATUS_WAITING,
		Status::Ready { .. } => VOICE_STATUS_READY,
		Status::RemoteAudio => VOICE_STATUS_REMOTE_AUDIO,
		_ => VOICE_STATUS_OTHER,
	}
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
