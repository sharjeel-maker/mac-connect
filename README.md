# Phone Cast

**Phone Cast** is a native Android application written in Kotlin (`minSdk 26`, `targetSdk 34`) that streams your Android phone's screen directly to a web browser on any Mac/PC over your local Wi-Fi network. **No software installation is required on the receiving computer.**

---

## Features

- **No Mac App Needed**: Stream directly to Safari, Chrome, Firefox, or Edge.
- **Pure Native & Lightweight**: Uses plain Java `ServerSocket` (no external web server dependencies or bloated frameworks).
- **Secure PIN**: A fresh, random 4-digit PIN is generated each time casting starts.
- **QR Code Convenience**: Instant QR code generation powered by ZXing for easy connection scanning.
- **Android 14 Compliant**: Uses MediaProjection with proper foreground service initialization (`mediaProjection` service type).
- **Smooth Streaming**: Efficient JPEG frame processing (~15 fps, 1280px max resolution, quality 60).
- **Double-Click Fullscreen**: Viewer web page supports double-click for browser full-screen toggle and auto-reconnection.

---

## How It Works

1. The Android app detects your Wi-Fi IPv4 address (preferring `wlan*`).
2. Pressing **Start Casting** generates a random 4-digit PIN and starts a `MediaProjection` foreground service with a plain HTTP server on port 8080.
3. On your Mac/PC, open `http://<phone-wifi-ip>:8080/?pin=<PIN>` or scan the QR code.
4. The HTTP server delivers:
   - `GET /`: Clean HTML5 viewer page with `object-fit: contain`, double-click full-screen, and auto-retry error handling.
   - `GET /stream`: Live `multipart/x-mixed-replace` MJPEG stream.

---

## Project Structure

```
phone-cast/
├── build.gradle.kts (Root build script)
├── settings.gradle.kts
├── gradle.properties
├── README.md
└── app/
    ├── build.gradle.kts
    └── src/
        └── main/
            ├── AndroidManifest.xml
            └── java/
                └── com/
                    └── phonecast/
                        └── app/
                            ├── MainActivity.kt (Programmatic UI, Wi-Fi IP, QR code)
                            └── CastService.kt (Foreground Service, MediaProjection, ServerSocket)
```

---

## Build & Run Instructions

### Prerequisites
- Android Studio Jellyfish / Koala (or Gradle 8.5+ with JDK 17)
- Android Device running Android 8.0+ (API 26+), ideally Android 14+ for testing.

### Steps
1. Open Android Studio and choose **Open** -> Select `/Users/sharjeelashraf/.gemini/antigravity/scratch/phone-cast`.
2. Allow Gradle to sync dependencies (`com.google.zxing:core:3.5.3` and `androidx.core:core-ktx`).
3. Connect your Android device via USB with ADB debugging enabled.
4. Click **Run** (`Shift + F10`) to build and install the APK on your device.

---

## Known Limits

1. **Wi-Fi Network Requirement**: Both phone and Mac/PC must be on the same Wi-Fi network. Guest networks with Client Isolation enabled will block communication between devices.
2. **DRM & Banking Apps**: Apps with `FLAG_SECURE` (e.g., banking apps, Netflix, Disney+) will display a black screen due to Android security restrictions.
3. **Audio & Remote Control**: This initial phase provides screen mirror streaming only (no audio forwarding or remote touch control).

---

## Phase 2 Roadmap
- **MediaCodec Hardware Acceleration**: H.264 stream over WebSockets decoded with WebCodecs in the browser for lower latency.
- **Audio Capture & Quality Settings**: In-app bitrate/resolution slider, audio capture on Android 10+, and video recording.
