// Adapted from https://github.com/IReaderorg/IReader (source-api 1.4.0, the API IReader extensions are built
// against). Copyright IReader contributors, Apache License 2.0; files that carry the Tachiyomi notice below are
// MPL-2.0. Changed for Yorin: no Android annotations, the platform parts are the host's.

/*
 * Copyright (C) 2018 The Tachiyomi Open Source Project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package ireader.core.http

import io.ktor.client.*
import ireader.core.http.BrowserEngine

interface HttpClientsInterface {
  val browser: BrowserEngine
  val default: HttpClient
  val cloudflareClient: HttpClient
}
/** The host's clients: Ktor on the app's OkHttp client (see app.yorin.sourcehosts.ireader.IReaderHost). */
class HttpClients(
  override val default: HttpClient,
  override val cloudflareClient: HttpClient = default,
  override val browser: BrowserEngine = BrowserEngine(),
) : HttpClientsInterface
