# Changelog

## 1.2.0

### Highlights
- **Spotify scrobbling.** Plays are reported through the web player's track-playback protocol, so they count towards Recently Played and listening stats. Requires Spotube with plugin API 0.2.0 and `plugin_interfaces` 0.2.1 (which adds the WebSocket host API).

### Features
- Bind `ScrobbleAPI` and report `before_track_load`, `started_playing`, `played_threshold_reached` and `track_data_finalized` for every scrobble.
- Register a persistent playback device with dealer keep-alives. The device name is a random word jumble generated once per install, and the device stays connected until the app closes.
- Declare the `scrobble` plugin ability and target plugin API 0.2.0.
- Align the Kotlin, Zipline, coroutines and serialization versions with the host.

### Chore
- Bump plugin version to 1.2.0.

## 1.1.0

### Highlights
- **Requires Spotube with plugin API 0.1.0.** Spotube now only lets a plugin read WebView cookies for domains it declares. This version declares `spotify.com`, the only domain whose cookies it reads at login, and Spotube shows it when installing or updating the plugin.

### Features
- Declare `cookieDomains` for the WebView login, target plugin API 0.1.0, and update `spotube-gradle` to 0.2.0 (`95bd4de`).

### Chore
- Bump plugin version to 1.1.0.

## 1.0.1

### Fixes
- Tolerate unknown home section types in `HomeSectionDataUnion` so the home feed no longer fails on new Spotify section types (#82) (`e946116`).

### Chore
- Bump plugin version to 1.0.1 (`2ed9349`).

## 1.0.0

### Highlights
- **Full rewrite in Kotlin Multiplatform (Kotlin/JS).** The plugin is now compiled to a Zipline plugin instead of the previous implementation (#76).
- **Update checks.** The plugin now checks GitHub releases for new versions.
- **Legacy plugin backport script.** This is for older plugin versions.

### Features
- Implement the GitHub release check for plugin updates (`b2045a5`).
- Update the plugin version to 1.0.0 and add a legacy plugin backport script (`b591463`).
- Support channel selection in the release workflow, and bump `spotube-gradle` to 0.1.2 (`e05ca8e`).

### Fixes
- Improve session token refresh handling to prevent 401 errors (`cac80dd`).
- Update the `sha256Hash` values for `libraryV3` operations (`c948254`).
- Update plugin interface references from `dev.krtirtho` to `org.spotube` (`81eb52b`).
- Use the GitHub API for the gist (`134d87d`).
- Correct an invalid nuances URL (`db2b697`).
- Fix the user profile not being fetched (`c391199`).
- Fix tracks of albums, artists and playlists not loading (`a8ccb0e`).
- Fix an audiobooks bug (#32) (`31f7bbd`).

### CI / Release
- The release workflow uses the `continuous` tag instead of `nightly` (`888cec6`).
