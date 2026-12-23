# Android Screen Recorder

A standalone Kotlin-first Android Native screen recorder project focused on sustained frame pacing, hardware video encoding and low overhead.

## Project principles

- Native Android SDK and Kotlin; no Electron, WebView or cross-platform recording layer.
- MediaProjection capture with explicit user consent.
- MediaCodec hardware encoder selection (AVC first; HEVC when supported).
- MediaMuxer output to MediaStore.
- Foreground service and optional floating WindowManager controller.
- Conservative AUTO OPTIMIZE: capability-based configuration, never a theoretical FPS promise.

## Build

Open this repository in Android Studio (JDK 17), allow Gradle sync, then run the app on an Android device or emulator.
- Android Gradle Plugin 8.7.3
- Kotlin 2.0.21
- compileSdk 35 / targetSdk 35 / minSdk 26

## Roadmap

1. Native project foundation and capability discovery.
2. MediaProjection + MediaCodec input-surface + MediaMuxer recording pipeline.
3. Device-validated resolution/FPS/bitrate/AVC/HEVC controls.
4. Floating controls and pause/resume.
5. Optional microphone and eligible playback audio capture.
6. Sustained-performance tests, thermal/storage handling and release APK.

## Platform limitations

Android does not provide a universal public API to predict sustained GPU throughput or storage write speed. Codec capability declarations do not guarantee sustained real-world FPS. Secure/DRM surfaces and apps that disallow capture may be blank. Audio playback capture is subject to Android version, app policy and user consent. Thermal status is advisory; the app cannot override thermal throttling.

This repository is an initial buildable foundation, not yet a completed recorder. See the roadmap and commit history for implemented milestones.
