# SNAP for Android

SNAP is a free anime catalog, tracker and player for Android 9 or later on ARM64 and x86-64. The first public APK is in preparation.

## Build

Use JDK 17, Gradle 8.11.1 and Android SDK 36. Set `ANDROID_HOME` to your SDK. For a local build without MyAnimeList, run the following from this directory.

```sh
gradle :android:app:assembleDebug -PSNAP_ALLOW_UNCONFIGURED_MAL=true -PSNAP_SOURCE_SHA="$(cat SOURCE-REVISION)"
```

To use the catalog, set `ORG_GRADLE_PROJECT_MAL_CLIENT_ID` to your registered application ID and omit `-PSNAP_ALLOW_UNCONFIGURED_MAL=true`. Use `-PSNAP_LIBVLC_AAR=/path/to/libvlc-all.aar` to substitute a compatible local SDK. For a release build, set your own `SNAP_RELEASE_KEYSTORE`, `SNAP_RELEASE_STORE_PASSWORD`, `SNAP_RELEASE_KEY_ALIAS` and `SNAP_RELEASE_KEY_PASSWORD` and run `gradle :android:app:assembleRelease -PSNAP_PUBLIC_RELEASE=true` with the same source revision.

## Source and licenses

Copyright © SNAP contributors. The Android client and build scripts use [GPL-3.0-or-later](LICENSE). The [deployed service source](server/) uses [AGPL-3.0-or-later](server/LICENSE).

For local use, run PocketBase 0.39.9 from `server/` with `pocketbase migrate up` and `pocketbase serve --http=127.0.0.1:8090`. The optional catalog needs Python 3.10+ with SQLite FTS5. Run `python3 nyaa_snapshot.py --db releases.sqlite refresh` every five minutes and `python3 nyaa_snapshot.py --db releases.sqlite serve` for local searches.

Third-party components retain their [own licenses](android/app/src/main/assets/licenses/). Native build references include [LibVLC 3.7.7](https://code.videolan.org/videolan/libvlcjni/-/tree/0b8dc65efb203c86a0476bc337ddd99ecf1c0ef6) and [libtorrent4j 2.1.0-39](https://github.com/aldenml/libtorrent4j/tree/v2.1.0-39).

[Privacy and support](PRIVACY.md)
