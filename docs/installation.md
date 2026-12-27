# Installing SNAP

**Coming soon.** The first public Android package is being prepared. These instructions apply once a signed release appears on [Releases](https://github.com/Pan-xo/SNAP-Releases/releases).

## Device requirements

Use an Android 9 or newer device supporting ARM64 or x86-64. Reserve space for both the app and the episodes you plan to keep.

## First installation

1. Open the latest stable release and download its SNAP APK. If you choose the ZIP, extract the APK first.
2. Check the filename and compare the APK's SHA-256 with the entry in the published checksum file. If they differ, discard the download.
3. Open the APK. Android may ask you to allow installation from your browser or file manager. Only grant that permission to an app you trust.
4. Review the Android installation prompt and confirm. You can turn off the permission afterwards.
5. Open SNAP and follow the [first-run guide](getting-started.md).

## Moving from a test build

Before removing a test build, export the local library through Library → Settings. Verify the backup is stored outside the app. It contains private source and playback information. Protect it accordingly.

If the signing keys differ, Android blocks an in-place update. Removing the old app can erase local data and offline episodes. Keep the existing installation until you have verified the backup and are ready to download episodes again. After installing the public build, choose **Import and merge local library** and reconnect MyAnimeList separately.

## Future updates

Open Library → Settings → Check for updates. Public builds cache successful checks for 24 hours. Review the download size and changes, then confirm the download and installation. Android may ask you to allow SNAP as an installation source. You can also install a newer release manually from the same repository.
