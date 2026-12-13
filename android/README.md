# Kitcord Android

The Android app is Kotlin + Jetpack Compose, with a Rust JNI library compiled for
`arm64-v8a`. The current Compose screen is only a bootstrap check; product UI work is
intentionally deferred until the Android core and media adapters are ready.

## Build requirements

- JDK 17
- Android SDK platform 37 and build tools 36.0.0
- Android NDK `30.0.16248370`
- Rust stable with target `aarch64-linux-android`
- `cargo-ndk 4.1.2`
- Gradle 9.6.0 (the checked-in wrapper downloads it)

## Build

From this directory:

```sh
rustup target add aarch64-linux-android
cargo install cargo-ndk --version 4.1.2 --locked
./gradlew :app:assembleDebug
```

The Gradle pre-build task compiles `kitcord-android-core` and places the resulting
`libkitcord_android_core.so` under the generated JNI library directory. The APK includes
only the `arm64-v8a` ABI at this stage.

## Android boundary

- Android owns lifecycle, runtime permissions, camera, microphone and MediaProjection capture.
- Rust owns portable data/protocol logic and will own selected networking/media processing where
  the upstream dependencies are Android-compatible.
- JNI currently reports the native core version and a protocol linkage probe only.
- Discord authentication, gateway transport, camera, microphone and screen sharing are not yet
  connected to the Android application.
