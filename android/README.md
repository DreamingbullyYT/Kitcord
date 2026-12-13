# Kitcord Android

The Android application will use Kotlin + Jetpack Compose. Rust is built as an Android
`cdylib` for `arm64-v8a` and loaded through JNI.

## Current stage

- `kitcord-android-core` is the JNI boundary crate.
- Android owns lifecycle, UI, runtime permissions, camera, microphone and screen capture.
- Rust owns portable protocol/data logic and, later, selected networking components.
- No Discord sign-in or authenticated transport is exposed through JNI at this stage.

## Native library

The expected Rust output is `libkitcord_android_core.so`, packaged under
`jniLibs/arm64-v8a/`. The Kotlin JNI declarations currently target package
`dev.kitcord.app`.

The first milestone is a real Android app loading the library and displaying its version.
