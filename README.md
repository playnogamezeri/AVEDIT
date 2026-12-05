# AVEDIT

AVEDIT is an offline Android app for making one-hour YouTube music videos from a still cover image and your audio files. Select an image, add MP3, AAC/M4A, or WAV tracks, arrange them in the order you want, and tap **Export 1-hour video**. The playlist repeats when it runs out and stops at the hour mark. Mono and stereo tracks are exported as stereo audio.

The app writes a landscape 1280 × 720 H.264/AAC MP4 to **Movies/AVEDIT**. Use **Share latest MP4** or open YouTube and select the video from your phone. The app does not upload the video automatically. Input files must be readable by the phone, and cloud files should be downloaded before exporting offline.

Android 10 or later is required. Encoding stays on the device and can continue while AVEDIT is in the background. A one-hour render can take time, and saving temporarily requires room for both the rendered file and its copy in Movies.

## Build the test APK

Use JDK 17, Android SDK 35 and the Gradle wrapper.

```sh
./gradlew lintDebug assembleDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions also saves it as the **AVEDIT-Android** artifact. The APK uses a debug signing key and is intended for testing.
