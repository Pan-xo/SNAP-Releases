# SNAP privacy guide

This guide describes the Android app being prepared for the first public release.

## On your device

SNAP stores list entries, viewing progress, selected source details, downloads, preferences and cached results locally. A library export can include filenames, source details and playback history. Store it privately. It is unencrypted. Downloaded videos and account credentials are excluded from library exports.

## Network activity

- **Catalog and tracking.** SNAP requests catalog details, artwork and forum information from MyAnimeList and its image hosts. Connecting an account enables list and progress sync. You can disconnect in Settings. Disconnecting leaves previously synced entries on MyAnimeList.
- **Search.** Looking up releases may send titles to Nyaa or SNAP's catalog service. With Jina Reader enabled, Jina can receive the search title. You can disable it in Nyaa connection options. A configured proxy can see the destinations it connects to.
- **Playback and downloads.** BitTorrent trackers and peers may see your IP address and information about the torrent. Transfers can upload pieces to peers. A downloaded episode can be played offline.
- **Community.** Looking up recommendations sends an anime identifier and episode number. Contributions can reveal which releases you evaluated. See the [community guide](docs/community.md) before sharing. SNAP keeps MyAnimeList credentials and personal playback positions separate from community requests.
- **Updates.** Public builds check GitHub for release information while the app is open. APK downloads require a user action. GitHub processes these requests under its [privacy statement](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement).

Network services can see connection information such as your IP address. The services have their own retention policies.

## Support

Diagnostics stay on your device unless you export or share them. Public issues and discussions are visible to everyone. Never post backups, account information, private source links or raw diagnostic files. [Report a privacy exposure privately](SECURITY.md).
