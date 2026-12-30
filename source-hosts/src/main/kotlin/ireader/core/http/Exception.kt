// Adapted from https://github.com/IReaderorg/IReader (source-api 1.4.0, the API IReader extensions are built
// against). Copyright IReader contributors, Apache License 2.0; files that carry the Tachiyomi notice below are
// MPL-2.0. Changed for Yorin: no Android annotations, the platform parts are the host's.

package ireader.core.http

import java.io.IOException

// Exception classes for HTTP and WebView operations
class OutOfDateWebView : IOException("WebView is outdated. Please update WebView from Play Store")
class NeedWebView : IOException("WebView is required but not available on this device")
class CloudflareBypassFailed : IOException("Cloudflare bypass failed")