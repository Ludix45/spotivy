# Spotivy

A native Android client for Spotify: your own account, home, search, your library, playlists,
podcasts, Spotify Connect, lyrics, and offline downloads through extensions.

Spotivy signs in with the **sp_dc** code of your Spotify session, so there is no Spotify login page
to load in the app. Everything else works the way it did before.

> [!NOTE]
> Spotivy is not made by Spotify and is not affiliated with Spotify. It is a personal build, and
> you are responsible for the account you use it with.

---

## Features

| | |
|---|---|
| **Ad-free playback** | Spotify's own web player runs inside the app; ad breaks are switched off. |
| **Your library** | Liked Songs, playlists, albums, artists, podcasts, recently played, stats. |
| **Search and Home** | Spotify's catalogue, made-for-you blocks, new releases, What's New. |
| **Lyrics** | Word-by-word lyrics, translations, romanisation, and the official videos. |
| **Offline downloads** | Through download-source extensions; files stay encrypted on the phone. |
| **Spotify Connect** | Play on your other devices, Jam, Google Cast, Android Auto. |
| **Two looks** | Classic and Immersive, plus small things like an equalizer and AutoMix. |
| **Extensions** | Community scripts (lyrics, audio sources, pages) that run in a sandbox. |
| **In-app updates** | A new release of this repository is offered, downloaded and installed inside the app. |

## Install

Download the APK of the latest release and open it. Android asks once to allow installs from your
browser or file manager.

| APK | Phone |
|---|---|
| `Spotivy-<version>-ARMv8.apk` | Almost every phone of the last ten years (64-bit). **Take this one when in doubt.** |
| `Spotivy-<version>-ARMv7.apk` | Older or entry-level 32-bit phones. |
| `Spotivy-<version>-TV.apk` | Android TV and Google TV. |
| `Spotivy-<version>-universal.apk` | Both ARM versions in one file, larger. |

Requires Android 10 (API 29) or later.

## Sign in

Spotivy asks for one thing: the `sp_dc` code of your Spotify session.

1. On a computer, sign in to <https://open.spotify.com>.
2. Open the browser's developer tools, then **Application → Cookies → `open.spotify.com`**.
3. Copy the value of the `sp_dc` cookie and paste it into the app.

The code is a session credential: keep it private. It stays on the phone, in the app's own web view,
and is only used by Spotify's player.

## Updates

Every release published in this repository is offered inside the app: Settings **About** shows the
new version, and the update button downloads and installs it. The check reads
`https://api.github.com/repos/Ludix45/spotivy/releases` and picks the APK that matches the phone's
ABI.

A release is made with a tag. `vX.Y.Z` is a stable release, `vX.Y.Z-beta.N` is a pre-release offered
to beta builds only:

```sh
tools/release.sh 1.1.0
```

The script checks the version is strict semver and above the last tag, then pushes the tag. The
workflow [`.github/workflows/android.yml`](.github/workflows/android.yml) runs the unit tests,
builds the four APKs, signs them and publishes the GitHub release with the notes taken from
[`CHANGELOG.md`](CHANGELOG.md). No manual upload is needed.

## Build it yourself

Requirements: JDK 21, the Android SDK with **platform android-37** and **build-tools 36+**.

```sh
cd base
./gradlew assembleDebug                     # a debug APK
./gradlew assembleRelease :app:collectApks \
  -PappVersionName=1.0.0 -PappVersionCode=1000 \
  -PupdateRepo=Ludix45/spotivy              # the four release APKs, signed
```

The APKs are written to `base/app/build/release-apks/`.

| Gradle property | Meaning |
|---|---|
| `-PappVersionName` | Version name (`1.0.0`). Without it the build is a local beta. |
| `-PappVersionCode` | Version code (CI uses `1000 + run number`). |
| `-PupdateRepo` | GitHub `owner/repo` whose releases the app checks. Empty: the check is off. |
| `-Pabis` | Build for one ABI only, e.g. `-Pabis=arm64-v8a`. |

## Signing

`base/keystore/release.jks` (alias `spotivy`, password `spotivy-release`) signs the releases of this
repository, so the automatic release works with no setup. The key is public: anyone can sign an APK
that claims to be Spotivy. If you give the app to other people, generate a key of your own, keep it
private, and put it in the repository secrets (`SPOTIVY_STABLE_KEYSTORE_BASE64`,
`SPOTIVY_STABLE_KEYSTORE_PASSWORD`, `SPOTIVY_STABLE_KEY_ALIAS`, `SPOTIVY_STABLE_KEY_PASSWORD`); the
workflow uses them when they are set.

An APK signed with a different key cannot update an installed app.

## Project layout

```
base/
  app/              the Android app: UI, view models, downloads, extensions UI
  api/              the Spotify contract the UI sees (pure Kotlin)
  api-spotify/      the Spotify implementation, over the web player
  host-android/     the WebView host: the page, the bridge, playback
  host-cdp/         a desktop host for the live tests
  automix/          song analysis and DJ-style transitions
  extensions/       the extension sandbox, manifests and catalogue
tools/              release helpers
docs/               extension API and design notes
```

## License and credits

GPL-3.0, the same license as the project this is a fork of: [Myspoti](https://github.com/kota-zo/myspoti)
by kota-zo and its contributors. See [LICENSE](LICENSE) and [ATTRIBUTION.md](ATTRIBUTION.md).

Spotify is a trademark of Spotify AB. Spotivy is not made by Spotify, is not the official Spotify
application, and is not affiliated with Spotify in any way.
