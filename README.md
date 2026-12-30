# Goodview

[![Build Status](https://github.com/mogeldev/Goodview/actions/workflows/build.yml/badge.svg)](https://github.com/mogeldev/Goodview/actions/workflows/build.yml)

Android viewer for [Cryptomator](https://github.com/cryptomator/cryptomator) vaults.
Opens password vaults (format 8) on a WebDAV server or SMB share and shows the photos, GIFs and videos inside.

- **Images:** JPEG, PNG, WebP, GIF (animated), BMP, HEIC/HEIF, AVIF (Android 12+). Swipe between files, pinch or double-tap to zoom.
- **Video:** libmpv with FFmpeg: hardware decoding where possible, software decoding otherwise (MP4, MKV, WebM, AVI, MOV, WMV, FLV, TS and more).
- **Storage:** WebDAV (Basic auth; plain `http://` only for local network addresses), SMB, and folders on the phone (picked with Android's folder picker: phone storage, SD cards, apps that share their files; no storage permission). Save several servers, each with several vaults; the server password can be remembered (encrypted with an Android Keystore key), the vault password never is.
- **Privacy:** files are decrypted one at a time into app-private storage and deleted when you leave them. Screenshots are blocked. The vault locks after 5 minutes in the background.

Add files with **+** (they are encrypted on the phone before upload) and delete a file with a long press. Nothing else in the vault is changed: no folders are created or deleted, no file is renamed or overwritten. Cryptomator Hub vaults are not supported.

## Build

Needs JDK 17+ and the Android SDK (platform 37.1). Set `sdk.dir` in `local.properties`, then:

```
./gradlew assembleDebug testDebugUnitTest
```

The APK is in `app/build/outputs/apk/debug/`. It is built for 64-bit ARM (`arm64-v8a`) only.

Releases are `./gradlew assembleRelease` (not debuggable), signed with a key kept outside the repo. Create the key once with `keytool -genkeypair -keystore <path>/goodview-release.jks -alias goodview -keyalg RSA -keysize 4096 -validity 10000`, back it up, and describe it in a properties file outside the repo, named by `goodview.keystore=<path>` in `~/.gradle/gradle.properties` (or a git-ignored `keystore.properties` next to `settings.gradle.kts`):

```
storeFile=<path>/goodview-release.jks
storePassword=...
keyAlias=goodview
keyPassword=...
```

Every update must be signed with the same key, or Android refuses to install it.

## License

[AGPL-3.0](LICENSE). Goodview builds on cryptolib (AGPL-3.0) and libmpv (GPL-3.0), so it uses a licence compatible with both.

## Built on

[cryptolib](https://github.com/cryptomator/cryptolib) (Cryptomator's crypto library, AGPL-3.0), [libmpv](https://github.com/jarnedemeulemeester/libmpv-android) (GPL-3.0), [smbj](https://github.com/hierynomus/smbj), OkHttp, Jetpack Compose. Headings use [Space Grotesk](https://github.com/floriankarsten/space-grotesk) (SIL Open Font License, see `licenses/`).
