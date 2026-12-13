# Kitcord Android

The Android app is Kotlin + Jetpack Compose, with a Rust JNI library compiled for
`arm64-v8a`. The current Compose screen is only a bootstrap check; product UI work is
intentionally deferred until the Android core and media adapters are ready.

## Build requirements

- JDK 17
- Android SDK platform 36 and build tools 36.0.0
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

## Android media boundary

- `AndroidAudioEngine` captures 48 kHz mono PCM16 with `AudioRecord` and outputs PCM16 with
  `AudioTrack`. It starts only after the caller has obtained microphone permission.
- JNI exposes bounded 20 ms audio queues, RGB camera-frame ingress and stride-aware RGBA
  screen-frame ingress. Queue sizes and frame dimensions are validated in Rust.
- The Rust media queues are not yet connected to `discord-voice::transport::run`; that is the
  next integration step. CameraX/Camera2 and MediaProjection capture controllers are also not
  yet implemented.
- Discord authentication, gateway transport, camera, microphone and screen sharing are not yet
  connected to a live Discord session.
