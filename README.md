# Yorin Server

**Not affiliated with CloudStream, Mihon or Suwayomi.**

One extension server for the sources a Yorin app can't run itself, and the Android CloudStream add-on that shares its
engine. Plan: `docs/yorin-server.md` in yorinapp/yorin. GPL-3.0, because it bundles CloudStream's GPL library.

## Run

A release archive (`yorin-server-<version>-<os>-<arch>.tar.gz`, `.zip` on Windows) comes with its own Java runtime:

```
yorin-server-<version>-<target>/bin/yorin-server [--port 4610] [--host 127.0.0.1|0.0.0.0|<address>] [--data DIR] \
    [--engines cloudstream,mihon,suwayomi] [--name NAME] [--reset-token] [--no-mdns] [--suwayomi-jar JAR]
```

From source: `JAVA_HOME=<JDK 21> ./gradlew :server:installDist`, then `server/build/install/yorin-server/bin/yorin-server`.

Default: `127.0.0.1:4610`, engines `cloudstream,mihon`, data in `~/.yorin-server` (`server.json` holds the server id and the 43-character token).
On start it prints the address (for `--host 0.0.0.0`, this computer's LAN address) and the pairing link.

- **Pairing.** `yorin://server?url=<url>&token=<token>&id=<serverId>`, each value percent-encoded, `url` being
  `http://<address>:<port>` without the token: printed on start (for the QR code) and served at
  `GET /<token>/pair.json` as `{url, token, serverId, name, payload}`.
- **Bonjour.** Bound to a LAN address or `0.0.0.0`, the server advertises `_yorin._tcp` (JmDNS) on its LAN address
  with `serverId` and `apiVersion` in the TXT record; `--no-mdns` turns it off. When the system refuses multicast
  (on macOS, a process without Local Network access) it says so on start and goes on without it.
- **`--suwayomi-jar`** uses a Suwayomi-Server jar that is already there (a Docker image's, one downloaded before)
  instead of downloading it; it must still be the pinned release (SHA-256 checked).

## HTTP

- `GET /yorin.json`, no token: `serverId`, `name`, `version`, `apiVersion` (1), `engines` (each `id`, `status`, and
  for CloudStream `extensions` (the usable installed extensions), `loadedExtensions` (loaded right now) and
  `maxLoadedExtensions`, for Suwayomi the pinned version, `downloadBytes` and, while
  downloading, `downloadedBytes`).
- Everything else under `/<token>/` (a wrong token is a plain 404):
  - the CloudStream add-on's Bridge interface v1: `status`, `repos`, `extensions/install|update`, `addons`, and each
    extension's Stremio add-on at `x/<internalName>/manifest.json`, `catalog/...`, `meta/...`, `stream/...`,
    `subtitles/...` (ids `cs3:<internalName>:<base64url>`);
  - the Mihon extension host at `POST mihon/call` with `{"method": ..., "args": {...}}`, answered with
    `{"result": ...}` or `{"error": {"code", "message"}}` (methods in `extension-host/README.md`); the same host runs
    Aniyomi anime extensions (`anime.*` methods);
  - each installed Aniyomi extension as a Stremio add-on at `aniyomi/<pkg>/manifest.json`, `catalog/...` (per source:
    popular, latest, search), `meta/...` (details, episodes as videos), `stream/...` (each video's headers as
    `behaviorHints.proxyHeaders`, its subtitles as `subtitles`) and `subtitles/...`, ids
    `aniyomi:<pkg>:<sourceId>:<base64url of the url>`; `GET addons` lists them after the CloudStream ones
    (`internalName` `aniyomi:<pkg>`), so apps that take the server's add-ons get them as they are;
  - `GET pair.json`, the pairing payload (above);
  - Suwayomi at `suwayomi/...`, e.g. `POST /<token>/suwayomi/api/graphql`, and WebSocket upgrades there (its
    GraphQL subscriptions, graphql-transport-ws) relayed byte for byte.
- URLs the server hands out (each add-on's `manifestUrl`) use the Host the request came in on, so a server bound to
  a LAN address or `0.0.0.0` gives LAN clients URLs they can reach; without a usable Host header, the bind address
  (`127.0.0.1` for `0.0.0.0`).

## CloudStream extensions load on demand

The engine keeps an index of the installed extensions (`cloudstream/extensions-index.json`: each one's add-on
manifest, providers and the extractors it registers), written the first time each one loads. At start it reads only
the index, so `addons`, `repos` and every `manifest.json` answer without loading anything; installs from an older
engine are indexed once, one at a time, at start (in the background on the iPhone). A `catalog`, `meta`, `stream` or
`subtitles` request loads its extension (concurrent requests join one load), and at most `maxLoadedExtensions` stay
loaded: one per 64 MB of maximum heap, at least 3, or `-Dyorin.maxLoadedExtensions=<n>`. The least recently used one
is unloaded first, never one in use (a request, a link search still running); a request for another one waits while
all are in use. When an extension's links need an extractor of an extension that is not loaded, that one loads for
the call. `-Dyorin.eagerLoad=true` loads every installed extension at start and keeps them, as before.

## CloudStream extensions for regular titles (IMDb ids)

An extension can answer streams of regular titles, the ones the apps' search finds (Cinemeta/TMDB, ids `tt…` for a
movie and `tt…:<season>:<episode>` for an episode). Each one has the setting `useForOtherTitles`, on by default for
extensions that list Movie, TvSeries, Anime or AsianDrama and have a search, off for the others; what the user sets is
kept in `state.json` (`extensionSettings`) across updates. When it is on, the manifest's `stream` resource takes `tt`
ids too:

```json
"resources": ["catalog", "meta",
  {"name": "stream", "types": ["movie", "series"], "idPrefixes": ["cs3:<internalName>:", "tt"]}, "subtitles"],
"yorin": {"useForOtherTitles": true}
```

A `stream/<type>/tt….json` request gets the title's name and year from Cinemeta (cached a day), searches the extension
for it (15 s), takes a result of the same family whose normalized name is the same (lower case, no diacritics or
punctuation, "&" as "and", no leading "the") and whose year is within one (when both have one), loads it (15 s; for an
episode, the episode by season and number) and answers its links as any stream request does (25/50 s, `"partial"`). No
such result: `{"streams": []}`. The match (7 days) or the miss (1 day) is kept per extension version in
`cloudstream/other-titles-cache.json`. At most 3 extensions (fewer when fewer may stay loaded) search at once; a
request waits 40 s for its title to be found, then answers `{"streams": [], "partial": true}` while the search goes
on. Settings: `GET|POST /<token>/extensions/<internalName>/settings` with `{"useForOtherTitles": true|false|null}`
(null for the default), answered with `{"internalName", "useForOtherTitles", "useForOtherTitlesDefault"}`;
`GET addons` and the repositories' extension entries carry `useForOtherTitles` too.

## Kotatsu, Shosetsu and IReader extensions, and novels

Besides Mihon and Aniyomi extensions, the extension host (`mihon/call`) takes three more formats, through Yorin's own
hosts (`source-hosts/`): Kotatsu parser files (a JAR, or an APK or dexed JAR, converted first), Shosetsu repositories
(Lua scripts) and IReader extensions. `hosted.repo` reads a repository, `hosted.install` adds a file or an entry, and
`hosted.notLoaded` names what did not load and why; each one is then an extension of the host (`kotatsu:<file>`,
`shosetsu:<id>`, the IReader package) whose sources answer the usual manga calls. Kotatsu parsers are manga sources
with a settings screen (their domain and the like) and may run JavaScript (Rhino, interpreted, sandboxed, 20 s);
Shosetsu and IReader sources are novel sources, read chapter by chapter with `pageText`. Mihon-style novel sources
(Tsundoku) are listed with `"novel": true`. `cookies` and `userAgent` take what an app's WebView step got, and an error
after a failed HTTP answer carries its status, key headers, the first 2 KB and whether Cloudflare answered. For
example, a Shosetsu repository at `https://novels.example.test/index.json` lists its scripts with `hosted.repo`, and
`hosted.install` of one adds its source, ready for `popular`, `search` and `pageText`.

The hosts follow each format's real extension API: Kotatsu's parser contract v2 (parser files of the forks that use
its package), Shosetsu's Lua API with its filters, and IReader's source API 1.4.0 with `SourceFactory`. Mihon
extensions built on tachiyomix 1.7 load as well as 1.6 ones.

## Layout

- `engine/` - the CloudStream engine shared by the server and the Android add-on (repositories, installed state,
  Stremio mapping, Bridge v1 router) with its tests and test fixtures; no Android classes, Java 11 bytecode.
- `android-addon/` - the Yorin CloudStream add-on for Android (`app.yorin.cloudstream`, `YorinCloudStream.apk`),
  imported from yorinapp/yorin-cloudstream (`android-addon/README.md`): the bridge, the HTTP server and plugin loading
  on Android, its Android `compat/` classes and the example extension, on the shared `engine/`. Built only with an
  Android SDK (`ANDROID_HOME`, or `-Pyorin.android=true`; `-Pyorin.android=false` leaves it out).
- `android-standins/` - stand-ins for `android.*` and `androidx.preference` (Context, SharedPreferences, Log,
  Base64, Uri, preference screens, ...; UI and WebView fail with a clear message), shared by both kinds of
  extensions. Java 17 bytecode.
- `source-hosts/` - Yorin's own hosts for Kotatsu parser files, Shosetsu Lua extensions and IReader extensions (the same
  code as yorinapp/yorin `apps/android/source-hosts`; no Kotatsu, Shosetsu or IReader code). `extension-host/` puts
  them behind `mihon/call` (`hosted.repo`, `hosted.install`, then the usual manga calls and, for novels, `pageText`),
  with Tsundoku novel sources (`"novel": true`), `cookies`, `userAgent` and an `http` part in errors.
- `extension-host/` - the extension host for Mihon and Aniyomi extensions, shared with the iPhone runtime: repository
  indexes, the signer check, dex2jar, class loading and `call(method, json)`; Mihon's source API and network helpers,
  and Aniyomi's source API. Java 17 bytecode.
- `android-compat/` - what CloudStream extensions link against besides the library and the stand-ins: the
  app-side CloudStream classes (`Plugin`, `CloudStreamApp`, `DataStore`, ...) and the library's Android-named file
  facades (`*_androidKt`) forwarding to the JVM ones.
- `server/` - dex2jar conversion and plugin loading, the Suwayomi child process and proxy, the HTTP server, the
  Aniyomi extensions' Stremio add-ons (`aniyomi/AniyomiAddons`), pairing, Bonjour, `main`, and the release build
  (`dist`).
- `wasm-converter/` - the iPhone runtime's WebAssembly converter (TeaVM, Wasm GC): `extension-host/`'s dex2jar code
  compiled unchanged plus an in-memory driver, exporting `convertToJar(bytes, hostTable, cells)`. Part of the build
  only with `:server:iosClasspath` (which writes `server/build/ios/wasm/`: `converter.wasm`,
  `converter.wasm-runtime.js`, `host-table.txt`), `:wasm-converter:iosBundle` or `-Pyorin.wasm=true`;
  `-Pyorin.wasm=false` leaves it out.
- `scripts/e2e-dist.sh` - end to end on a release archive (below).

## Release builds

`./gradlew :server:dist -Pyorin.version=<x.y.z>` builds this machine's archive in `server/build/distributions/`:
`yorin-server-<version>-<target>/` with `bin/yorin-server` (`bin/yorin-server.bat` on Windows), `lib/` (the jars;
`lib/yorin-server.jar` runs with `java -jar`), `runtime/` (a jlink'd Java 21: the modules jdeps finds in the jars,
plus TLS, charsets, locales, zipfs and what Suwayomi-Server needs, as it runs on the same runtime), `LICENSE`,
`NOTICE`; next to it `<archive>.sha256`, `SHA256SUMS` and `manifest.json`:

```
{"name": "yorin-server", "version": "0.1.0", "apiVersion": 1, "suwayomiBytes": 182957524,
 "assets": [{"os": "macos", "arch": "arm64", "url": "yorin-server-0.1.0-macos-arm64.tar.gz", "sha256": "...",
             "size": 64240731, "launcher": "<root>/bin/yorin-server", "java": "<root>/runtime/bin/java",
             "jar": "<root>/lib/yorin-server.jar"}]}
```

`url` is relative to the manifest (the release's download folder). Targets: `macos-arm64`, `macos-x64`,
`windows-x64`, `linux-x64`, `linux-arm64`; jlink needs the target's own JDK, so each builds on its own OS.
`.github/workflows/release.yml` does that on a `v*` tag, runs `scripts/e2e-dist.sh` on each archive (a start-up check
on Windows), then `:server:distManifest -Pyorin.dist.dir=<all archives>` and publishes the release after the
`release` environment's approval. `.github/workflows/release-android-addon.yml` builds the signed add-on by hand.

`scripts/e2e-dist.sh <archive> [work dir]` (after `./gradlew :server:dist :extension-host:demoSite`) unpacks the
archive, starts it, and checks `/yorin.json`, `pair.json`, the CloudStream example extension from a local example
repository and site, the Mihon example extension from the extension host's demo site, and with
`SUWAYOMI_JAR=<pinned jar>` Suwayomi through the proxy (`--suwayomi-jar`, no download).

## Engines

- **CloudStream.** Each `.cs3` is converted to a jar with dex2jar (cached by SHA-256) and loaded in its own class
  loader over CloudStream's `library-jvm` and `android-compat`. Extensions needing Android resources, dialogs or a
  WebView fail with a message saying so.
- **Mihon, own host** (`mihon`, on by default). `extension-host/`: an APK is downloaded, its signer checked against
  the repository's key (or a version the user trusted), converted with dex2jar and loaded; data in `<data>/mihon/`.
  WebView, Cloudflare challenges, JavaScript engines and `android.graphics` are not there yet. Aniyomi's anime
  extensions (libs 14, 16, 17) install from the same kinds of repositories and run in the same host; the server
  serves them as Stremio add-ons.
- **Mihon via Suwayomi.** The official Suwayomi-Server jar (pinned in `SuwayomiRelease.PINNED`, SHA-256 checked) is
  downloaded on first use into `<data>/suwayomi/`, started with the server's own Java on a free loopback port with
  no browser, tray, web UI or Chromium, and proxied, WebSocket subscriptions included. A download that is cut
  off or fails its checksum is deleted, never kept.

## Tests

`./gradlew test`: the engine's Bridge v1 and Stremio tests on the JVM, the Mihon extension host against the shared
fixtures and with our own example Mihon extension end to end (built into a signed APK, installed from a local
repository, run against a local made-up site), our own example Aniyomi extension end to end (lib 14 and lib 16
APKs: catalogue, filters, details, episodes, videos with headers, subtitles and audio, hosters, the extension's
order, and on the server its Stremio routes), the CloudStream example extension end to end (installed
from a local example repository, converted, loaded, served against the local example site), the proxy against a fake
upstream, WebSocket pass-through against a hand-written WebSocket upstream, LAN URLs (`0.0.0.0` bind, Host header),
the Suwayomi download (redirect, checksum, cut-off and missing downloads, progress) against a local fake release
server, pairing and `pair.json`, the LAN address choice, the Mihon host's persistent cookies, and Bonjour: a second
mDNS responder resolves `_yorin._tcp` with its TXT record (skipped where multicast is refused). With an Android SDK,
`./gradlew :android-addon:testDebugUnitTest :android-addon:example-extension:testDebugUnitTest` runs the add-on's
own tests (its HTTP server, the example extension against its site). No real extension, repository or site is used
anywhere.

The real first run is a manual test, skipped unless asked for: `YORIN_REAL_SUWAYOMI_DIR=<dir> ./gradlew :server:test
--tests '*RealSuwayomiTest'` downloads the pinned Suwayomi-Server into `<dir>`, checks it, starts it and queries
`aboutServer` over HTTP and a graphql-transport-ws handshake over WebSocket, both through the proxy.
`YORIN_REAL_SUWAYOMI_JAR=<pinned jar> ./gradlew :server:test --tests '*RealSuwayomiExampleTest'` (or
`YORIN_REAL_SUWAYOMI_DIR=<dir>` holding it) installs our example Mihon extension into that real Suwayomi through the
proxy (`installExternalExtension`), points it at the local example site and fetches popular, details and chapters;
nothing is downloaded.

## Spike results (2026-12-14, Apple Silicon, Corretto 21, no JVM flags)

| What | Measured |
| --- | --- |
| Distribution (`installDist` lib/, 62 jars, no JRE) | 23 MB (largest: kotlin-reflect 3.7, CloudStream library-jvm 2.9, kotlin-stdlib 1.9) |
| Cold start to `GET /yorin.json` answering (wall) | 1.2 s, no extensions; 1.4 s with the example extension loaded (jar cached) |
| Install the example extension (download, dex2jar, load) | 0.31 s |
| RSS idle / with the example extension loaded and called | 162 MB / 210 MB (139 MB idle after a restart with it loaded) |
| Catalog call through HTTP, example extension against a local site | 5.7 ms median (44 ms first call, 76 ms first after restart) |
| Suwayomi v2.4.2373 start to GraphQL answering (jar present) | about 2 s; its RSS 233 MB; listens on 127.0.0.1 only |
| GraphQL through `/<token>/suwayomi/api/graphql` | 4.5 ms median; `setSettings(extensionRepos)` from outside works |
| Suwayomi first run, no jar (download 183 MB, SHA-256, start, `aboutServer` and WebSocket through the proxy) | 8.2 s on a fast line; `aboutServer` says v2.4.2373 Stable, `connection_ack` and `pong` over graphql-transport-ws |

## Release build (2026-12-15, macOS arm64, `scripts/e2e-dist.sh`)

| What | Measured |
| --- | --- |
| Archive `yorin-server-0.1.0-macos-arm64.tar.gz` | 64.2 MB (runtime about 37 MB of it, jars 26 MB); 144 MB unpacked |
| Start to `GET /yorin.json` answering, CloudStream and Mihon engines | 2.3 s (launcher, runtime, engines) |
| RSS with both example extensions installed and called | 231 MB (Suwayomi runs in its own process) |
| Suwayomi v2.4.2373 on the bundled runtime, `--suwayomi-jar` | starts; `aboutServer` through the proxy answers |
