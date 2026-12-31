# extension-host

The extension host for Mihon (manga) and Aniyomi (anime) extensions, shared by Yorin Server and the iPhone runtime
(yorinapp/yorin `docs/ios-on-device-extensions.md`, "Logic"). Plain JVM, Java 17 bytecode, no Android SDK.

- `ExtensionHost.call(method, json)`: `repo`, `install`, `installed`, `uninstall`, `sources`, `popular`, `latest`,
  `search`, `filters`, `details`, `chapters`, `pages`, `image`, `cover`, `preferences`, and for anime `anime.popular`,
  `anime.latest`, `anime.search`, `anime.filters`, `anime.details`, `anime.episodes`, `anime.videos` (arguments and
  answers in the class comment, anime forms in `AnimeJson`). Answers are `{"result": ...}` or
  `{"error": {"code", "message"}}`; source ids are strings. `repo`, `installed` and `sources` say each one's `family`
  (`manga` or `anime`).
- **Novels and step 4 formats** (yorinapp/yorin `docs/sources-everywhere.md`). Tsundoku sources (`isNovelSource`
  with `fetchPageText`, `NovelSources`) are listed with `"novel": true` and read with `pageText` `{source, page}`;
  one without `fetchPageText` is left out and named in the extension's `notLoaded`. Kotatsu parser files, Shosetsu
  repositories and IReader extensions (`hosted/HostedSources`, on `source-hosts/`): `hosted.repo`, `hosted.install`,
  `hosted.notLoaded`; then extensions of the host (`kotatsu:<file>`, `shosetsu:<id>`, the IReader package) with a
  `format`, Kotatsu parsers as manga sources with a settings screen, Shosetsu and IReader sources as novel sources.
  A Kotatsu or IReader file with dex code is converted with dex2jar first; a plain JAR loads as is.
  Hosted source ids are namespaced (`SourceIds.of(format, key)`: Kotatsu's parser name, Shosetsu's id, an IReader
  source's own id), so they never equal a Mihon or Tsundoku id; an IReader source lists its own id (what 0.1.12 and
  0.1.13 listed) in `legacyIds`, and calls by that id still reach it while no source has it. A source whose id is
  already taken (Mihon and Aniyomi extensions first, then hosted ones in load order) is left out and logged.
  A file dexed for Android before 7.0 calls D8's interface companions (`Interface$-CC`); the host writes them from
  its own interfaces (`hosted/DesugarCompanions`). Kotatsu's `evaluateJs` runs on Rhino, interpreted
  (`hosted/KotatsuJs`): a fresh scope per call with `window`, `atob`, `btoa` and a silent `console`, no Java, network
  or files, stopped after 20 s; it answers as `WebView.evaluateJavascript` does (the last value as JSON, null for
  `undefined`, an error or a timeout).
- **Network pass-through.** `cookies` `{url, set?}` and `userAgent` `{set?}` take what an app's WebView step got; an
  error after a failed HTTP answer carries `http` `{status, url, headers, snippet (≤ 2 KB), cloudflare}`
  (`HttpFailures`).
- **Aniyomi extensions.** An APK is Aniyomi's when it declares the feature `tachiyomi.animeextension`; its metadata
  are `tachiyomi.animeextension.class|nsfw` and `aniyomix.name|extensionLib|contentWarning` (the lib an integer, else
  the version name's first part). Libs 14, 16 and 17 run, as in Aniyomi. In a repository listing, an extension is
  anime by Aniyomi's package prefix (`eu.kanade.tachiyomi.animeextension.`) or its lib (10 and up). It installs,
  is checked and loads exactly as a Mihon extension, in its own class loader.
- `anime.videos` follows the extension's lib: lib 14 lists the episode's videos (`videoListRequest`/`videoListParse`)
  and asks `videoUrlRequest`/`videoUrlParse` for those without a stream address; lib 16 and 17 list hosters
  (`sortHosters`), each hoster's videos (inline, or `getVideoList(hoster)`) and `resolveVideo` them. A hoster or
  video that fails is left out. Then the extension's order, `sortVideos()` (lib 14's `List<Video>.sort()` by
  default). Each video: `url`, `quality`, `headers`, `subtitles`, `audio` (and `pageUrl`, `resolution`, `bitrate`,
  `preferred`, `hoster` when known).
- `HostHttp`: every request of the host and of the extensions' OkHttp clients (`HostHttpInterceptor`); Yorin Server
  uses `OkHttpHostHttp`, the iPhone runtime will route it to URLSession.
- Pure rules ported from yorinapp/yorin's Android reference (`ExtensionIndex`, `RepoRedirects`, `ExtensionSupport`,
  `FilterJson`). Repositories are read in every form: legacy `repo.json` and `index.min.json`, and the store index
  (`index_v2`, usually a gzipped protobuf `index.pb`, read by hand in `ProtoIndex`), `index_v2` winning over the
  JSON list. Repository and APK fetches follow redirects in `ExtensionHost` (at most 5, never https to http);
  `HostHttp` itself never follows any.
- Install: download, binary manifest (`BinaryXml`, `ApkInfo`), signature check with apksig, the support check,
  dex2jar plus ASM stack map frames (`Dex2JarConverter`), one class loader per extension.
- JavaScript: QuickJS's binding (`app.cash.quickjs.QuickJs`) and Aniyomi's `JavaScriptEngine` run on Rhino, interpreted
  (`Js`), so the iPhone runtime runs them too. Aniyomi's local `HttpServer` (lib 17) is a NanoHTTPD on 127.0.0.1,
  started for videos at its placeholder address (`LocalVideoServers`).
- `eu.kanade.tachiyomi.*` and `tachiyomi.core.*`: Mihon's source API and network helpers (Apache-2.0), what
  extensions link against; the android.* and androidx.preference stand-ins are in `../android-standins`.
- `eu.kanade.tachiyomi.animesource.*`: Aniyomi's source API, written from the public surface of Aniyomi's
  extensions-lib (Apache-2.0, tags 14, v16 and v17): one API that every lib links against (lib 14's RxJava forms,
  per-episode videos, `Video(url, quality, videoUrl, headers, subtitleTracks, audioTracks)`; lib 16's seasons,
  hosters and `Video(videoUrl, videoTitle, ...)`; lib 17's combined updates and memos), plus Aniyomi's
  `OkHttpClient.get/post` and the `parallelMap` helpers.
- What the apps give extensions besides: Injekt's `Application`, `NetworkHelper`, `Json`, `ProtoBuf` and
  `JavaScriptEngine` (`HostServices`); Android's ciphers (BouncyCastle after the JDK's provider, for
  `AES/CBC/PKCS7Padding` and `ZeroBytePadding`); org.json; zstd-kmp's Okio functions for their `.zst` files
  (`com.squareup.zstd.okio`, over aircompressor: the native library would not load on the iPhone); `Dispatchers.Main`
  on the Handler stand-in's thread (`MainDispatcherFactory`).

The fixtures in `src/test/resources/extension-host/` are copied from yorinapp/yorin `contracts/fixtures/extension-host/`
(branch contracts/index-v2, with `repo-index-v2.json`, `index-v2/`, `repo-resolve.json` and `redirects.json`); copy
them again when that folder changes.

`src/example/` is our own example extension, built by the tests into a signed APK (D8 at min API 21 as real extensions
are, a binary manifest, apksig and a key made by keytool for the run) and run against a made-up local site
(`FakeSite`). Min API 21 matters: Suwayomi-Server refuses the Java 8 classes dex2jar makes of an API 24 dex
(`ExampleApk.MIN_SDK`). `src/exampleAnime/` is our own
example Aniyomi extension: `ExampleAnime` the lib 14 way (selectors, `videoListParse`, `videoUrlParse`, `sort()` by
its preferred-quality setting) and `ExampleHosters` the lib 16 way (inline, lazy and broken hosters, `resolveVideo`,
`sortVideos()`), built into two APKs and run against `FakeAnimeSite`, a made-up site and "cdn" on two local ports
whose streams answer only with the headers the videos carry. The APK builder and both sites are test fixtures
(`src/testFixtures`), which the server's tests use too. No real extension, repository or site is used.

Not covered yet: WebView and Cloudflare challenges (no WebView; CloudflareInterceptor fails a challenge with a clear
message), Duktape, `android.graphics` drawing (image descrambling
interceptors: a Paint can be set up, decoding, drawing and measuring text fail clearly), Android resources, OkHttp's disk cache and
DNS-over-HTTPS, `ResolvableSource` deep links. For Aniyomi extensions also: torrents (`TorrentUtils`), seasons
(`fetch_type` Seasons entries list no episodes), related entries, seek-bar thumbnails (`getVideoThumbnails`,
`getImageTile`), and the mpv and ffmpeg arguments and timestamps of a video (not passed on). One host per process: Injekt's lookups are process-wide. Cookies are kept in memory; with
`persistCookies` (Yorin Server) the persistent ones are also kept in `<dataDir>/cookies.json` across restarts.
