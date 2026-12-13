//! Android-facing boundary for Kitcord.
//!
//! This crate deliberately starts with a small, testable JNI surface. Android owns UI,
//! permissions, camera/microphone capture and lifecycle; Rust owns portable application logic.
//! Network authentication and transport are not wired into this boundary yet.

mod media;

use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JShortArray},
    sys::{jint, jlong, jstring},
};

/// Version reported to the Kotlin application.
pub const CORE_VERSION: &str = env!("CARGO_PKG_VERSION");

/// Stable, UI-independent lifecycle states exposed to the Android layer.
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

/// JNI: dev.kitcord.app.NativeCore.nativeVersion()
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeVersion(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    env.new_string(CORE_VERSION)
        .expect("JNI string allocation failed")
        .into_raw()
}

/// JNI: dev.kitcord.app.NativeCore.nativeInitialState()
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeInitialState(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    env.new_string(CoreState::Stopped.label())
        .expect("JNI string allocation failed")
        .into_raw()
}

/// JNI: dev.kitcord.app.NativeCore.nativeProtocolModuleCount()
/// A small integration probe that ensures the protocol crate is linked into the Android core.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeProtocolModuleCount(
    _env: JNIEnv,
    _this: JObject,
) -> i32 {
    let _wire_limit = discord_protocol::MAX_WIRE;
    1
}

/// Opens one bounded media session for the current Android call/media workers.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeOpenMediaSession(
    _env: JNIEnv,
    _this: JObject,
) -> jlong {
    media::create_session()
}

/// Closes the handle. Any Rust worker retaining the session Arc can finish safely.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeCloseMediaSession(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    media::close_session(handle);
}

/// Submits exactly one 20 ms, 48 kHz mono PCM16 microphone block.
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

/// Pulls one mixed PCM16 output block, filling silence when the Rust output queue is empty.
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
    if available { media::AUDIO_SAMPLES_PER_FRAME as jint } else { 0 }
}

/// Camera ingress accepts packed RGB24 frames. Rust validates and queues one frame at a time.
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

/// Screen ingress accepts RGBA8888 with an explicit row stride from ImageReader/MediaProjection.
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
