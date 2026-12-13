//! Android-facing boundary for Kitcord.
//!
//! Android owns lifecycle, permissions and device capture. Rust owns the reusable protocol,
//! call transport and bounded media queues. The Android app supplies ephemeral voice-server
//! credentials after a call has been joined; account login credentials are not accepted here.

mod media;

use client_core::voice::{Secret as VoiceSecret, VoiceConnection};
use jni::{
	JNIEnv,
	objects::{JByteArray, JObject, JShortArray, JString},
	sys::{jint, jlong, jstring},
};
use model::Id;

pub const CORE_VERSION: &str = env!("CARGO_PKG_VERSION");

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(i32)]
pub enum CoreState {
	Stopped = 0,
	Starting = 1,
	Ready = 2,
	Failed = 3,
}

impl CoreState {
	pub const fn label(self) -> &'static str {
		match self {
			Self::Stopped => "Stopped",
			Self::Starting => "Starting",
			Self::Ready => "Ready",
			Self::Failed => "Failed",
		}
	}
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeVersion(
	mut env: JNIEnv,
	_this: JObject,
) -> jstring {
	env.new_string(CORE_VERSION)
		.expect("JNI string allocation failed")
		.into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeInitialState(
	mut env: JNIEnv,
	_this: JObject,
) -> jstring {
	env.new_string(CoreState::Stopped.label())
		.expect("JNI string allocation failed")
		.into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeProtocolModuleCount(
	_env: JNIEnv,
	_this: JObject,
) -> i32 {
	let _wire_limit = discord_protocol::MAX_WIRE;
	1
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeOpenMediaSession(
	_env: JNIEnv,
	_this: JObject,
) -> jlong {
	media::create_session()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeCloseMediaSession(
	_env: JNIEnv,
	_this: JObject,
	handle: jlong,
) {
	media::close_session(handle);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeStartVoice(
	mut env: JNIEnv,
	_this: JObject,
	handle: jlong,
	channel: jlong,
	guild: jlong,
	user: jlong,
	peer: jlong,
	session: JString,
	token: JString,
	endpoint: JString,
) -> jint {
	let Some(media_session) = media::get_session(handle) else {
		return media::STATUS_INVALID_HANDLE;
	};
	if channel <= 0 || user <= 0 {
		return media::STATUS_INVALID_CREDENTIALS;
	}
	let session = match env.get_string(&session) {
		Ok(value) => value.to_string_lossy().into_owned(),
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	let token = match env.get_string(&token) {
		Ok(value) => value.to_string_lossy().into_owned(),
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	let endpoint = match env.get_string(&endpoint) {
		Ok(value) => value.to_string_lossy().into_owned(),
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	if endpoint.is_empty() || endpoint.len() > 2048 || endpoint.contains('\0') {
		return media::STATUS_INVALID_CREDENTIALS;
	}
	let session = match VoiceSecret::new(session) {
		Ok(secret) => secret,
		Err(_) => return media::STATUS_INVALID_CREDENTIALS,
	};
	let token = match VoiceSecret::new(token) {
		Ok(secret) => secret,
		Err(_) => return media::STATUS_INVALID_CREDENTIALS,
	};
	let credentials = VoiceConnection {
		channel: Id(channel as u64),
		guild: (guild > 0).then_some(Id(guild as u64)),
		user: Id(user as u64),
		peer: (peer > 0).then_some(Id(peer as u64)),
		session,
		token,
		endpoint,
		request: 0,
	};
	match media_session.start_voice(credentials) {
		Ok(()) => media::STATUS_OK,
		Err(status) => status,
	}
}

/// Starts the Android Go Live stream using the existing call's shared DAVE identity.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeStartScreenStream(
	mut env: JNIEnv,
	_this: JObject,
	handle: jlong,
	channel: jlong,
	guild: jlong,
	user: jlong,
	peer: jlong,
	session: JString,
	token: JString,
	endpoint: JString,
	width: jint,
	height: jint,
	fps: jint,
) -> jint {
	let Some(media_session) = media::get_session(handle) else {
		return media::STATUS_INVALID_HANDLE;
	};
	if channel <= 0 || user <= 0 || width <= 0 || height <= 0 || fps <= 0 {
		return media::STATUS_INVALID_CREDENTIALS;
	}
	let session = match env.get_string(&session) {
		Ok(value) => value.to_string_lossy().into_owned(),
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	let token = match env.get_string(&token) {
		Ok(value) => value.to_string_lossy().into_owned(),
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	let endpoint = match env.get_string(&endpoint) {
		Ok(value) => value.to_string_lossy().into_owned(),
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	if endpoint.is_empty() || endpoint.len() > 2048 || endpoint.contains('\0') {
		return media::STATUS_INVALID_CREDENTIALS;
	}
	let session = match VoiceSecret::new(session) {
		Ok(secret) => secret,
		Err(_) => return media::STATUS_INVALID_CREDENTIALS,
	};
	let token = match VoiceSecret::new(token) {
		Ok(secret) => secret,
		Err(_) => return media::STATUS_INVALID_CREDENTIALS,
	};
	let credentials = VoiceConnection {
		channel: Id(channel as u64),
		guild: (guild > 0).then_some(Id(guild as u64)),
		user: Id(user as u64),
		peer: (peer > 0).then_some(Id(peer as u64)),
		session,
		token,
		endpoint,
		request: 0,
	};
	match media_session.start_screen_stream(
		credentials,
		width as u32,
		height as u32,
		fps as u32,
	) {
		Ok(()) => media::STATUS_OK,
		Err(status) => status,
	}
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeScreenStreamStatus(
	_env: JNIEnv,
	_this: JObject,
	handle: jlong,
) -> jint {
	media::get_session(handle).map_or(media::STATUS_INVALID_HANDLE, |session| {
		session.screen_status()
	})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeStopScreenStream(
	_env: JNIEnv,
	_this: JObject,
	handle: jlong,
) {
	if let Some(session) = media::get_session(handle) {
		session.stop_screen_stream();
	}
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeVoiceStatus(
	_env: JNIEnv,
	_this: JObject,
	handle: jlong,
) -> jint {
	media::get_session(handle).map_or(media::STATUS_INVALID_HANDLE, |session| {
		session.voice_status()
	})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeSetCameraGeneration(
	_env: JNIEnv,
	_this: JObject,
	handle: jlong,
	generation: jlong,
) -> jint {
	media::get_session(handle).map_or(media::STATUS_INVALID_HANDLE, |session| {
		session.set_camera_generation(generation)
	})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeStopVoice(
	_env: JNIEnv,
	_this: JObject,
	handle: jlong,
) {
	if let Some(session) = media::get_session(handle) {
		session.stop_voice();
	}
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativePushMicrophonePcm16(
	mut env: JNIEnv,
	_this: JObject,
	handle: jlong,
	samples: JShortArray,
) -> jint {
	let Some(session) = media::get_session(handle) else {
		return media::STATUS_INVALID_HANDLE;
	};
	let length = match env.get_array_length(&samples) {
		Ok(length) => length,
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	if length as usize != media::AUDIO_SAMPLES_PER_FRAME {
		return media::STATUS_INVALID_FRAME;
	}
	let mut pcm = vec![0_i16; length as usize];
	if env.get_short_array_region(&samples, 0, &mut pcm).is_err() {
		return media::STATUS_JNI_ERROR;
	}
	match session.push_microphone_pcm16(&pcm) {
		Ok(()) => media::STATUS_OK,
		Err(media::PushError::InvalidFrame) => media::STATUS_INVALID_FRAME,
		Err(media::PushError::QueueFull) => media::STATUS_QUEUE_FULL,
	}
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativePullPlaybackPcm16(
	mut env: JNIEnv,
	_this: JObject,
	handle: jlong,
	samples: JShortArray,
) -> jint {
	let Some(session) = media::get_session(handle) else {
		return media::STATUS_INVALID_HANDLE;
	};
	let length = match env.get_array_length(&samples) {
		Ok(length) => length,
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	if length as usize != media::AUDIO_SAMPLES_PER_FRAME {
		return media::STATUS_INVALID_FRAME;
	}
	let mut pcm = [0_i16; media::AUDIO_SAMPLES_PER_FRAME];
	let available = match session.pull_playback_pcm16(&mut pcm) {
		Ok(available) => available,
		Err(media::PushError::InvalidFrame) => return media::STATUS_INVALID_FRAME,
		Err(media::PushError::QueueFull) => return media::STATUS_QUEUE_FULL,
	};
	if env.set_short_array_region(&samples, 0, &pcm).is_err() {
		return media::STATUS_JNI_ERROR;
	}
	if available {
		media::AUDIO_SAMPLES_PER_FRAME as jint
	} else {
		0
	}
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativePushCameraRgb(
	mut env: JNIEnv,
	_this: JObject,
	handle: jlong,
	width: jint,
	height: jint,
	pixels: JByteArray,
) -> jint {
	let Some(session) = media::get_session(handle) else {
		return media::STATUS_INVALID_HANDLE;
	};
	if width <= 0 || height <= 0 {
		return media::STATUS_INVALID_FRAME;
	}
	let expected = (width as usize)
		.checked_mul(height as usize)
		.and_then(|size| size.checked_mul(3));
	let Some(expected) = expected.filter(|size| *size <= media::MAX_VIDEO_BYTES) else {
		return media::STATUS_INVALID_FRAME;
	};
	let length = match env.get_array_length(&pixels) {
		Ok(length) => length,
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	if length as usize != expected {
		return media::STATUS_INVALID_FRAME;
	}
	let mut bytes = vec![0_i8; expected];
	if env.get_byte_array_region(&pixels, 0, &mut bytes).is_err() {
		return media::STATUS_JNI_ERROR;
	}
	let data = bytes.into_iter().map(|byte| byte as u8).collect();
	match session.push_camera_rgb(width as u32, height as u32, data) {
		Ok(()) => media::STATUS_OK,
		Err(media::PushError::InvalidFrame) => media::STATUS_INVALID_FRAME,
		Err(media::PushError::QueueFull) => media::STATUS_QUEUE_FULL,
	}
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativePushScreenRgba(
	mut env: JNIEnv,
	_this: JObject,
	handle: jlong,
	width: jint,
	height: jint,
	stride: jint,
	pixels: JByteArray,
) -> jint {
	let Some(session) = media::get_session(handle) else {
		return media::STATUS_INVALID_HANDLE;
	};
	if width <= 0 || height <= 0 || stride <= 0 {
		return media::STATUS_INVALID_FRAME;
	}
	let expected = (stride as usize).checked_mul(height as usize);
	let Some(expected) = expected.filter(|size| *size <= media::MAX_VIDEO_BYTES) else {
		return media::STATUS_INVALID_FRAME;
	};
	let length = match env.get_array_length(&pixels) {
		Ok(length) => length,
		Err(_) => return media::STATUS_JNI_ERROR,
	};
	if length as usize != expected {
		return media::STATUS_INVALID_FRAME;
	}
	let mut bytes = vec![0_i8; expected];
	if env.get_byte_array_region(&pixels, 0, &mut bytes).is_err() {
		return media::STATUS_JNI_ERROR;
	}
	let data = bytes.into_iter().map(|byte| byte as u8).collect();
	match session.push_screen_rgba(width as u32, height as u32, stride as usize, data) {
		Ok(()) => media::STATUS_OK,
		Err(media::PushError::InvalidFrame) => media::STATUS_INVALID_FRAME,
		Err(media::PushError::QueueFull) => media::STATUS_QUEUE_FULL,
	}
}

#[cfg(test)]
mod tests {
	use super::*;

	#[test]
	fn lifecycle_labels_are_stable() {
		assert_eq!(CoreState::Stopped.label(), "Stopped");
		assert_eq!(CoreState::Ready.label(), "Ready");
	}

	#[test]
	fn version_is_present() {
		assert!(!CORE_VERSION.is_empty());
	}
}
