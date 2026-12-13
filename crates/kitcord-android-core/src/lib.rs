//! Android-facing boundary for Kitcord.
//!
//! This crate deliberately starts with a small, testable JNI surface. Android owns UI,
//! permissions, camera/microphone capture and lifecycle; Rust owns portable application logic.
//! Network authentication and transport are not wired into this boundary yet.

use jni::{
    objects::{JClass, JString},
    sys::jstring,
    JNIEnv,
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
    _class: JClass,
) -> jstring {
    env.new_string(CORE_VERSION)
        .expect("JNI string allocation failed")
        .into_raw()
}

/// JNI: dev.kitcord.app.NativeCore.nativeInitialState()
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_kitcord_app_NativeCore_nativeInitialState(
    mut env: JNIEnv,
    _class: JClass,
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
    _class: JClass,
) -> i32 {
    // Referencing the protocol API makes this dependency part of the compiled core boundary.
    let _wire_limit = discord_protocol::MAX_WIRE;
    1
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
