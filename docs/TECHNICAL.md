# Photo Compressor — technical notes

## What it does, precisely

1. Scans the gallery for JPEG photos larger than 200 KB.
2. Compresses them to 80% JPEG quality, in place.
3. Preserves metadata (EXIF, XMP, IPTC): `Bitmap.compress()` strips it, so the original blocks are copied byte for byte
   into the compressed file (`Jpeg.kt`). The XMP of HDR photos is the exception: it describes the old file, and
   Android writes a new one.
4. Skips photos where the gain would be less than 10%, and motion photos (Samsung, Google), whose video would be lost.
5. Shows how much space was freed and how it compares to the total storage.

## Implementation details

- A photo is only replaced once its compressed version is complete, checked and saved in the app's private storage
  (`files/pending`). If the app is killed while writing the photo, the next analysis repairs it from that copy.
- The date of the file is restored after writing. Without a time zone in the EXIF (common), Android only trusts the
  capture date if it is close to the file's date; otherwise the photo would move to today in the gallery.
- Photos with no date in their EXIF (WhatsApp…) also get the date known by the gallery.
- `CompressionController` holds the whole process (scan, permission requests, batches) for the lifetime of the app
  process, not of the screen: reopening the app shows the running compression, and a second one cannot start.
- Compression runs as a foreground service (WorkManager `CoroutineWorker`), so it survives the app being
  backgrounded on large libraries.
- Photos are processed in batches of 2000, which keeps each write-permission request well under Android's Binder
  transaction limit.
- Compression failures (including out-of-memory) are counted and shown to the user instead of being silently
  swallowed.
- 32-bit decoding keeps gradients, wide colors (Display P3) and, on Android 14+, HDR gain maps. Photos too large for
  the available memory are counted as errors and left untouched.
- UI in English (default) and French (`values-fr`), picked from the phone's language.

## Requirements

| | |
|---|---|
| Min Android | 8.0 (API 26) |
| Target Android | 15 (API 35) |
| Language | Kotlin 2.2 |
| UI | Jetpack Compose + Material 3 |

## Permissions

| Permission | When |
|---|---|
| `READ_MEDIA_IMAGES` | Android 13+ |
| `READ_EXTERNAL_STORAGE` | Android 8–12 |
| `WRITE_EXTERNAL_STORAGE` | Android 8–10 (with `requestLegacyExternalStorage` on Android 10) |
| `ACCESS_MEDIA_LOCATION` | Android 10+, to keep the location of each photo (granted along with photo access) |

On Android 11+, a system dialog asks the user to authorise overwriting existing photos before compression starts
(one dialog per batch of 2000 photos).

## Build

```bash
git clone https://github.com/amandiofr/PhotoCompressor.git
cd PhotoCompressor
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Requires Android Studio Meerkat or later, or a local Android SDK with `ANDROID_HOME` set.

Release builds are signed if `keystore.properties` and its keystore file are present at the repo root (not included,
see `.gitignore`); without them the release APK is unsigned.

## Tests

```bash
# JPEG assembly, on the computer
./gradlew testDebugUnitTest

# Compression, metadata, HDR, repair: on an emulator (Android 13+)
./gradlew assembleDebug assembleDebugAndroidTest
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w com.amandiofr.photocompressor.test/androidx.test.runner.AndroidJUnitRunner
```

`./gradlew connectedDebugAndroidTest` also works, but installs the app on **every** connected device, phones included.
The device tests only use photos they create, and delete them afterwards.

## Tech stack

- **Architecture**: MVVM, `AndroidViewModel` + `StateFlow`
- **UI**: Jetpack Compose, `AnimatedContent`, `Canvas` for the disk bar
- **Background work**: WorkManager `CoroutineWorker` running as a foreground service
- **Storage access**: `MediaStore` + `ContentResolver`
- **Write permission**: `MediaStore.createWriteRequest()` (API 30+), requested per batch
- **Metadata**: blocks copied as is by `Jpeg.kt`; `androidx.exifinterface` only to add a missing date
- **Build**: AGP 8.13.2 · Gradle 8.13 · Compose BOM 2024.06.00
