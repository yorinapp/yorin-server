package ireader.core.http

// Fresh declaration of the IReader extension API (see ../source/Source.kt).

import io.ktor.client.HttpClient

interface HttpClientsInterface {
    val default: HttpClient
    val cloudflareClient: HttpClient
}
