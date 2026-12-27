# Android runtime validation plan

## Scope

This branch targets a native Android ARM64 build of the Xbox 360 edition of FIFA 17 using the pinned Xeo/Xenia runtime. It is not cloud streaming. The game image must be supplied by the user from a legally obtained copy; commercial game images are not stored in this repository or CI artifacts.

## What CI can establish

The Android workflow is expected to:
- initialize the pinned Xeo runtime source;
- build the ARM64 native library and Android application;
- run JVM unit tests and Android lint;
- verify that the APK contains `lib/arm64-v8a/libxeo.so`.

A successful workflow does **not** prove that a phone can initialize Vulkan, boot FIFA 17, render a match, or save career progress.

## Device compatibility checks

The Java preflight checks ARM64, Android's reported Vulkan 1.0 feature level, and presence of the packaged native library. These are preliminary checks only. Android's package-manager feature list does not expose the complete `VkPhysicalDeviceFeatures` structure. In particular, it cannot establish `independentBlend`. The Xeo native Vulkan initialization must perform the authoritative physical-device feature query and return a clear failure if a required feature is absent.

Do not report a device as fully compatible merely because `RuntimeBridge.isReady()` returns true.

## Required physical-device acceptance sequence

Record device model, Android version, GPU, Vulkan driver version, APK SHA-256, game-region/title-ID result, and each outcome:

1. Install the ARM64 debug APK and open the F17 home screen.
2. Import a user-owned FIFA 17 Xbox 360 ISO through Android's document picker.
3. Confirm the app retains read permission after force-stop and relaunch.
4. Confirm the verifier identifies FIFA 17 title ID `0x454109F4`; reject unrelated or malformed images.
5. Launch and capture native startup logs, including Vulkan physical-device feature checks.
6. Reach the game's main menu without a crash or black screen.
7. Start a quick match; verify both teams render, players animate, the ball moves, and audio works.
8. Test pause/resume, Android Back, app background/foreground, and clean exit.
9. Enter Career Mode, create a career, save in-game, close the app, relaunch, and verify the career can be resumed.
10. Run a sustained session and record frame pacing, thermal behaviour, memory use, and crashes.

## Release gates

- **Build gate:** CI build, unit tests, lint, and packaged ARM64 library all pass.
- **Boot gate:** a physical Android device reaches the FIFA 17 main menu.
- **Gameplay gate:** a match is playable with stable rendering and input.
- **Career gate:** in-game Career Mode save and reload both succeed.

Until a gate has been tested and its evidence recorded, keep it marked unverified. Save-state support is separate from FIFA 17's own in-game career save system.
