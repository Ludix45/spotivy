# Spotify (Android)

A Spotify client for Android: your own account, home, search, library, playlists, podcasts,
Spotify Connect, lyrics and offline downloads through extensions.

This build signs in with the **sp_dc** code instead of Spotify's web login page, which no longer
works on the phone. Everything else works as before.

## Sign in

The app asks for one thing: the `sp_dc` code of your Spotify account.

1. On a computer, sign in to <https://open.spotify.com>.
2. Open the browser's developer tools → **Application** → **Cookies** → `open.spotify.com`.
3. Copy the value of the `sp_dc` cookie and paste it in the app.

The code is the session of your account, so keep it to yourself. It stays on the phone and is only
handed to Spotify's own web player, which is what plays the music.

## Build it yourself

```sh
cd base
./gradlew assembleDebug
```

A release build (signed, all the APKs):

```sh
cd base
./gradlew assembleRelease :app:collectApks \
  -PappVersionName=1.0.0 -PappVersionCode=1000 \
  -PupdateRepo=<owner>/<repo>
```

`-PupdateRepo` is the GitHub `owner/repo` whose releases the app checks: it is what makes the
in-app updater work. Leave it out for a local build with the update check off.

## Releases and the in-app updater

`.github/workflows/android.yml` builds and publishes. A tag `vX.Y.Z` (strict semver, `v1.0.0` and
up) produces a GitHub release with the APKs, and the app's update check reads those releases. A
tag containing `-` (`v1.1.0-beta.1`) is a pre-release, offered to beta builds only.

The easiest way to cut one:

```sh
tools/release.sh 1.0.0
```

It checks the tree is clean, creates the tag and pushes it; the workflow does the rest.

Signing keys are repository secrets: `SPOTIFY_STABLE_KEYSTORE_BASE64`,
`SPOTIFY_STABLE_KEYSTORE_PASSWORD`, `SPOTIFY_STABLE_KEY_ALIAS`, `SPOTIFY_STABLE_KEY_PASSWORD` for
stable releases (same names with `SPOTIFY_` instead of `SPOTIFY_STABLE_` for betas). Keep the key:
an APK signed with another one cannot update an installed app.

## License and credits

GPL-3.0. This is a fork of [Myspoti](https://github.com/kota-zo/myspoti) by kota-zo: the app, its
screens and its extensions platform are their work. See [LICENSE](LICENSE) and
[ATTRIBUTION.md](ATTRIBUTION.md). Spotify is a trademark of Spotify AB; this app is not made by
Spotify and is not affiliated with it.
