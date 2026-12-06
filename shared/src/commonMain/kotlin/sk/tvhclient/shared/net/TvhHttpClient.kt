package sk.tvhclient.shared.net

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json
import sk.tvhclient.shared.model.TvhServer

/**
 * M255 — platform factory for the HTTP client for the TVH API.
 * Android: OkHttp engine + DigestAuthenticator (MD5/SHA-256/SHA-512-256) +
 * preemptive Basic, so the API (channel/EPG/DVR lists) works with all of the
 * server's auth configurations, not just MD5 like the stock Ktor digest.
 * iOS: Darwin engine + Ktor basic/digest (MD5).
 */
expect fun tvhHttpClient(server: TvhServer, json: Json): HttpClient

/** Shared configuration independent of the engine (without auth — that is platform specific). */
// M834: ContentNegotiation removed — every response is read as a String and parsed by hand and
// every request body is a String, so the plugin converted nothing. The only thing it did on the
// wire was the "Accept: application/json" request header; that is kept as it was. The json
// parameter stays for the platform callers.
internal fun HttpClientConfig<*>.tvhCommonConfig(@Suppress("UNUSED_PARAMETER") json: Json) {
    expectSuccess = false
    install(UserAgent) { agent = sk.tvhclient.shared.ClientIdent.userAgent }
    install(DefaultRequest) { headers.append(HttpHeaders.Accept, "application/json") }   // M834
    install(HttpTimeout) {
        connectTimeoutMillis = 5_000
        requestTimeoutMillis = 20_000
        socketTimeoutMillis = 20_000
    }
}
