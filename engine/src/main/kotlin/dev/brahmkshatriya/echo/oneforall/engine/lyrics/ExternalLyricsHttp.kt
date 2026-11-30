package dev.brahmkshatriya.echo.oneforall.engine.lyrics

import dev.brahmkshatriya.echo.common.helpers.ContinuationCallback.Companion.await
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Lightweight shared HTTP helper for external lyrics sources. */
internal object ExternalLyricsHttp {
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    val json = Json { ignoreUnknownKeys = true; isLenient = true }

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .callTimeout(4000, TimeUnit.MILLISECONDS)
        .build()

    suspend fun getText(
        url: String,
        params: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap()
    ): String {
        val builder = url.toHttpUrlOrNull()?.newBuilder() ?: throw IOException("Invalid URL: $url")
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        val req = Request.Builder().url(builder.build())
            .header("User-Agent", USER_AGENT)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        return executeText(req)
    }

    suspend fun postText(
        url: String,
        body: RequestBody,
        headers: Map<String, String> = emptyMap()
    ): String {
        val req = Request.Builder().url(url).post(body)
            .header("User-Agent", USER_AGENT)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        return executeText(req)
    }

    suspend fun getJson(
        url: String,
        params: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap()
    ): JsonElement = json.parseToJsonElement(getText(url, params, headers))

    suspend fun postJson(
        url: String,
        body: RequestBody,
        headers: Map<String, String> = emptyMap()
    ): JsonElement = json.parseToJsonElement(postText(url, body, headers))

    private suspend fun executeText(request: Request): String {
        try {
            return client.newCall(request).await().use { res ->
                if (!res.isSuccessful) throw IOException("HTTP ${res.code} from ${request.url.host}")
                res.body.string()
            }
        } catch (ce: CancellationException) {
            throw ce
        }
    }
}
