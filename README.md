# MediaDeck

[![Download MediaDeck](https://img.shields.io/badge/Download-MediaDeck-2ea44f?style=for-the-badge&logo=android)](https://github.com/okkysatria/MediaDeck/releases/latest/download/MediaDeck.apk)

MediaDeck is an Android app for browsing and playing media stored in device folders or Samba (SMB) shares. It combines a comic reader, photo and video gallery, and movie player. The interface is available in English and Bahasa Indonesia. Library data and viewing progress are stored locally.

## Screenshots

| Comics library                                                                                    | Gallery library                                                                                           | Movies library                                                                  |
|---------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------|
| <img src="screenshots/comics-library.jpg" width="190" alt="Comics library">                       | <img src="screenshots/gallery-library.jpg" width="190" alt="Gallery library">                             | <img src="screenshots/movies-library.jpg" width="190" alt="Movies library">     |
| Comic reader (vertical)                                                                           | Comic reader (Page Curl effect)                                                                           | Photo viewer                                                                    |
| <img src="screenshots/comic-reader-vertical.jpg" width="190" alt="Comic reader in vertical mode"> | <img src="screenshots/comic-reader-double-page.jpg" width="190" alt="Comic reader with Page Curl effect"> | <img src="screenshots/photo-viewer.jpg" width="190" alt="Photo viewer">         |
| Video player                                                                                      | Comics options                                                                                            | General settings                                                                |
| <img src="screenshots/video-player.jpg" width="190" alt="Video player">                           | <img src="screenshots/comics-options.jpg" width="190" alt="Comics options">                               | <img src="screenshots/general-settings.jpg" width="190" alt="General settings"> |
| Scan settings                                                                                     | Data settings                                                                                             |                                                                                 |
| <img src="screenshots/scan-settings.jpg" width="190" alt="Scan settings">                         | <img src="screenshots/data-settings.jpg" width="190" alt="Data settings">                                 |                                                                                 |

## Features

### Comics

- Scan folders of images and CBZ/ZIP archives from local storage or SMB shares.
- Read vertically, one page at a time, or in double-page spreads with Page Curl, Slide, or Fade transitions and volume key navigation.
- Track reading progress, favorites, read later, history, and filter by tags or folders.

### Gallery

- Browse photos and videos in grid, staggered grid, or list layouts and group items by folder.
- Filter by media type (photos/videos), favorites, tags, search query, and sort/shuffle options.
- View images full-screen with zoom gestures and play videos directly in the viewer.
- Generate and cache downsampled `480px` thumbnails for smooth scrolling.

### Movies

- Browse flat lists or grouped folders and stream local or SMB-hosted videos on demand with AndroidX Media3.
- Resume playback, adjust playback speed, load subtitles, use Picture-in-Picture (PiP), and control playback with gestures.
- Extract video thumbnails with MPEG-TS middle-slice fallback and track permanent decode failures on disk so un-decodable files are not retried on every launch.

### SMB libraries

- Configure a Samba host, port, timeouts, SMB1/SMB2/3 options, and credentials encrypted via Android Keystore (`AES/GCM`) in Settings.
- Browse available shares and folders, then scan a selected location as Comics, Gallery, or Movies.
- Automatically detect offline SMB servers, hide offline network items when configured, and throttle concurrent SMB transfers cleanly.

### Scanning, navigation, and preferences

- Run media scans and thumbnail generation in a foreground service with pause, resume, stop controls, and folder-level progress.
- Switch tabs instantly with eager library state flows, initial loading indicators, `BackHandler`-backed folder/multi-select navigation, and `android:enableOnBackInvokedCallback="true"`.
- Defer startup auto-scan and use lazy `ContentProvider` initialization (`SmbContentProvider`, `ZipContentProvider`) to keep cold startup responsive.
- Choose English or Bahasa Indonesia, light/dark/system theme, and reader, gallery, and player preferences.
- Store library metadata, settings, and progress in a local indexed Room database (`WAL` mode).

### Supported media

- **Images:** JPG, JPEG, PNG, WebP, GIF, BMP, HEIC, HEIF
- **Comic archives:** CBZ and ZIP containing image pages
- **Videos:** 3G2, 3GP, ASF, AVI, F4V, FLV, M2T, M2TS, M2V, M4V, MKV, MOV, MP4, MPE, MPEG, MPG, MPV, MTS, MXF, OGV, TS, VOB, WebM, WMV

Video playback also depends on the codecs available on the Android device.

## Project structure

```text
app/src/main/java/com/mediadeck/app/
├── MainActivity.kt                 Activity and app entry point
├── MediaDeckApp.kt                 Application setup and Coil ImageLoader cache
├── data/                           Room database, entities, DAOs, repository
│   ├── comic/                      Comic data and DAO
│   ├── gallery/                    Gallery data and DAO
│   ├── movie/                      Movie data and DAO
│   └── settings/                   App settings and scanned folders
├── di/                             Database and repository dependency injection
├── service/                        Background media scanning service
├── ui/
│   ├── components/                 Reusable Compose UI and media components
│   ├── navigation/                 App navigation
│   ├── screens/                    Comic, gallery, movie, player, and settings screens
│   │   └── settings/               Settings sections and SMB browser
│   └── theme/                      Compose colors, typography, and theme
├── util/
│   ├── cache/                      Disk cache helpers
│   ├── i18n/                       English and Indonesian localization
│   ├── media/                      Media identity, formatting, and thumbnails
│   ├── scan/                       Local scanning and media processing
│   ├── smb/                        SMB connections, scanning, and content provider
│   └── zip/                        ZIP/CBZ reading and page extraction
└── viewmodel/                      Screen state and application actions
```

Android resources and the manifest are under `app/src/main`. Local JVM/Robolectric tests are under `app/src/test`; instrumented tests are under `app/src/androidTest`.

## Technology and requirements

- Kotlin 2.4.21, Android Gradle Plugin 9.5.3, and Gradle Wrapper 9.9.3
- Jetpack Compose (BOM 2026.09.00) with Material 3, Navigation Compose 2.10.2, Lifecycle 2.11.1, and Kotlin Coroutines 1.11.0
- Room 2.8.5 (indexed schema + WAL mode) for library data and settings
- Hilt 2.61 for dependency injection and AndroidX Security Crypto 1.1.0 + Android Keystore for encrypted SMB credentials
- Coil 3.6.3 for downsampled image loading and disk/memory caching
- AndroidX Media3 1.11.1 for video playback
- jcifs-ng 3.0.5 for SMB access
- Android SDK Platform 37 (`compileSdk = 37`, `targetSdk = 37`); minimum Android version API 24 (Android 7.0)
- JDK 25 for the configured Gradle daemon; Java source and target compatibility are 17

For local folders, the app uses Android's system folder picker and the user grants access to the selected location. Network access is needed for SMB browsing and streaming. Background scanning uses a foreground service and may show a notification.

## Build and test

Build a debug APK:

```bash
./gradlew :app:assembleDebug
```

On Windows, run `gradlew.bat :app:assembleDebug`.

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. The `assembleDebug` task also copies it to `app/build/outputs/apk/MediaDeck/MediaDeck.apk`.

Run local unit and Robolectric tests:

```bash
./gradlew :app:testDebugUnitTest
```

On Windows, run `gradlew.bat :app:testDebugUnitTest`.

Run instrumented tests on a connected Android device or emulator:

```bash
./gradlew :app:connectedDebugAndroidTest
```

On Windows, run `gradlew.bat :app:connectedDebugAndroidTest`.

