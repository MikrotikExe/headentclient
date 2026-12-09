package sk.tvhclient.shared.net

import android.util.Base64
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import sk.tvhclient.shared.model.TvhServer

/**
 * Android: OkHttp engine. Auth is handled by the same DigestAuthenticator as picons and
 * playback — it covers MD5/SHA-256/SHA-512-256 digest as well as basic. This makes the API layer
 * (channel/EPG/DVR list) work with all of the server's auth configurations.
 */
actual fun tvhHttpClient(server: TvhServer, json: Json): HttpClient {
    val hasCreds = server.username.isNotEmpty()
    val preemptiveBasic: String? = if (hasCreds && server.authMode != "digest" && server.authMode != "none") {
        "Basic " + Base64.encodeToString(
            sk.tvhclient.shared.net.TvhCredEscape.basicPair(server.username, server.password)   /* M712 */.toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
    } else null

    return HttpClient(OkHttp) {
        tvhCommonConfig(json)
        engine {
            // MXC1: the app's one connection pool — emptied when the app goes to the background (TvhHttpPool)
            config { connectionPool(TvhHttpPool.pool) }
            if (preemptiveBasic != null) {
                addInterceptor(Interceptor { chain ->
                    val r = chain.request()
                    val req = if (r.header("Authorization") == null && AuthSchemeMemo.basicAllowed(server.authMode, r.url))   // M715
                        r.newBuilder().header("Authorization", preemptiveBasic).build()
                    else r
                    chain.proceed(req)
                })
            }
            if (hasCreds && server.authMode != "none") {
                config {
                    authenticator(DigestAuthenticator(server.username, server.password))
                }
            }
        }
    }
}
