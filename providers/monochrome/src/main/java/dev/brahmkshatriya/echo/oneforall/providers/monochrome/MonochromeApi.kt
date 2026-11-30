package dev.brahmkshatriya.echo.oneforall.providers.monochrome

import dev.brahmkshatriya.echo.common.helpers.ContinuationCallback.Companion.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * HTTP client for Monochrome / HiFi-API public instances with automatic rotation,
 * cooldown for failing mirrors, DNS-over-HTTPS fallback, and live instance list refresh.
 */
class MonochromeApi(
    baseHttpClient: OkHttpClient,
    private val customInstanceProvider: () -> String? = { null },
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val dohCache = ConcurrentHashMap<String, List<InetAddress>>()
    private val dohClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(2000, TimeUnit.MILLISECONDS)
        .readTimeout(2000, TimeUnit.MILLISECONDS)
        .callTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    private val fallbackDns = Dns { hostname ->
        try {
            Dns.SYSTEM.lookup(hostname)
        } catch (e: UnknownHostException) {
            dohCache[hostname]?.takeIf { it.isNotEmpty() }
                ?: resolveViaDoh(hostname)?.also { dohCache[hostname] = it }
                ?: throw e
        }
    }

    private val httpClient: OkHttpClient = baseHttpClient.newBuilder()
        .dns(fallbackDns)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .callTimeout(4000, TimeUnit.MILLISECONDS)
        .build()

    private val tracksHttpClient: OkHttpClient = baseHttpClient.newBuilder()
        .dns(fallbackDns)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .callTimeout(4000, TimeUnit.MILLISECONDS)
        .build()

    private fun resolveViaDoh(hostname: String): List<InetAddress>? {
        if (hostname == "dns.google" || hostname == "cloudflare-dns.com" || hostname == "1.1.1.1") {
            return null
        }
        val endpoints = listOf(
            "https://cloudflare-dns.com/dns-query?name=$hostname&type=A",
            "https://dns.google/resolve?name=$hostname&type=A"
        )
        for (url in endpoints) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .build()
                val body = dohClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use null
                    res.body.string()
                } ?: continue
                val answers = json.parseToJsonElement(body).jsonObject["Answer"] as? kotlinx.serialization.json.JsonArray
                    ?: continue
                val ips = answers.mapNotNull { entry ->
                    val obj = entry as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                    if (obj["type"]?.jsonPrimitive?.intOrNull != 1) return@mapNotNull null
                    val data = obj["data"]?.jsonPrimitive?.contentOrNull?.trim() ?: return@mapNotNull null
                    runCatching { InetAddress.getByAddress(hostname, InetAddress.getByName(data).address) }.getOrNull()
                }
                if (ips.isNotEmpty()) return ips
            } catch (_: Throwable) {
                // Try next DoH resolver.
            }
        }
        return null
    }
    companion object {
        const val TRACKS_API_BASE = "https://tracks.monochrome.st"
        private const val INSTANCES_MANIFEST_URL =
            "https://raw.githubusercontent.com/monochrome-music/monochrome/main/public/instances.json"
        private const val COOLDOWN_MS = 60_000L
        private const val REFRESH_TTL_MS = 30 * 60_000L

        val DEFAULT_API_INSTANCES = listOf(
            "https://wolf.qqdl.site",
            "https://maus.qqdl.site",
            "https://vogel.qqdl.site",
            "https://katze.qqdl.site",
            "https://hund.qqdl.site",
            "https://hifi.p1nkhamster.xyz",
            "https://eu-central.monochrome.tf",
            "https://us-west.monochrome.tf",
            "https://arran.monochrome.tf",
            "https://api.monochrome.tf",
            "https://triton.squid.wtf",
            "https://tidal.kinoplus.online"
        )

        val DEFAULT_STREAMING_INSTANCES = listOf(
            "https://wolf.qqdl.site",
            "https://maus.qqdl.site",
            "https://vogel.qqdl.site",
            "https://katze.qqdl.site",
            "https://hund.qqdl.site",
            "https://hifi.p1nkhamster.xyz",
            "https://arran.monochrome.tf",
            "https://triton.squid.wtf"
        )
    }

    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    @Volatile private var remoteApiInstances: List<String> = emptyList()
    @Volatile private var remoteStreamingInstances: List<String> = emptyList()
    @Volatile private var lastRefreshMs: Long = 0L
    @Volatile private var lastWorkingApi: String? = null
    @Volatile private var lastWorkingStream: String? = null

    fun resetCooldowns() {
        cooldownUntil.clear()
        lastRefreshMs = 0L
    }

    private suspend fun refreshInstancesIfNeeded() {
        val now = clock()
        if (now - lastRefreshMs < REFRESH_TTL_MS && remoteApiInstances.isNotEmpty()) return
        lastRefreshMs = now
        try {
            withTimeoutOrNull(1500) {
                val req = Request.Builder()
                    .url(INSTANCES_MANIFEST_URL)
                    .header("Accept", "application/json")
                    .build()
                val body = httpClient.newCall(req).await().use { res ->
                    if (!res.isSuccessful) return@withTimeoutOrNull
                    res.body.string()
                }
                val obj = json.parseToJsonElement(body).jsonObject
                val apiList = obj["api"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trimEnd('/') }
                    ?.filter { it.startsWith("https://") }
                    .orEmpty()
                val streamList = obj["streaming"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trimEnd('/') }
                    ?.filter { it.startsWith("https://") }
                    .orEmpty()
                if (apiList.isNotEmpty()) remoteApiInstances = apiList
                if (streamList.isNotEmpty()) remoteStreamingInstances = streamList
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Keep built-in mirror list when offline or rate-limited.
        }
    }

    private fun orderedInstances(streaming: Boolean): List<String> {
        val custom = customInstanceProvider()?.trim()?.trimEnd('/')
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        val preferred = if (streaming) lastWorkingStream else lastWorkingApi
        val base = if (streaming) {
            remoteStreamingInstances.ifEmpty { DEFAULT_STREAMING_INSTANCES } +
                remoteApiInstances.ifEmpty { DEFAULT_API_INSTANCES }
        } else {
            remoteApiInstances.ifEmpty { DEFAULT_API_INSTANCES }
        }
        val combined = buildList {
            if (custom != null) add(custom)
            if (preferred != null && preferred !in this) add(preferred)
            base.forEach { if (it !in this) add(it) }
        }
        val now = clock()
        val active = combined.filter { (cooldownUntil[it] ?: 0L) <= now }
        return active.ifEmpty {
            cooldownUntil.clear()
            combined
        }
    }

    /** Executes a GET request against available instances, rotating on failure. */
    suspend fun getJson(
        path: String,
        params: Map<String, String> = emptyMap(),
        streaming: Boolean = false
    ): JsonElement {
        refreshInstancesIfNeeded()
        val instances = orderedInstances(streaming)
        var lastError: Throwable? = null

        for (base in instances) {
            val urlBuilder = "$base$path".toHttpUrlOrNull()?.newBuilder() ?: continue
            params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
            val request = Request.Builder()
                .url(urlBuilder.build())
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
                .build()

            try {
                val payload = httpClient.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} from $base$path")
                    }
                    response.body.string()
                }
                if (payload.isBlank()) throw IOException("Empty body from $base$path")
                val parsed = try {
                    json.parseToJsonElement(payload)
                } catch (e: Throwable) {
                    throw IOException("Invalid JSON (${e.message}): ${payload.take(150).replace('\n', ' ')}", e)
                }
                if (streaming) lastWorkingStream = base else lastWorkingApi = base
                return parsed
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                println("MonochromeApi: $base$path failed: ${t.message}")
                lastError = t
                cooldownUntil[base] = clock() + COOLDOWN_MS
            }
        }
        throw lastError ?: IOException("No Monochrome instances available for $path")
    }

    /** Executes a GET request against `tracks.monochrome.st` (or custom instance if configured). */
    suspend fun getTracksApiJson(path: String, params: Map<String, String> = emptyMap()): JsonElement {
        val custom = customInstanceProvider()?.trim()?.trimEnd('/')
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        val base = custom ?: TRACKS_API_BASE
        val cooldownKey = "tracks:$base"
        if ((cooldownUntil[cooldownKey] ?: 0L) > clock()) {
            throw IOException("Monochrome tracks API in cooldown ($base)")
        }
        val urlBuilder = "$base$path".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("Invalid URL: $base$path")
        params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        val request = Request.Builder()
            .url(urlBuilder.build())
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
            .build()
        return try {
            val payload = tracksHttpClient.newCall(request).await().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code} from $base$path")
                response.body.string()
            }
            if (payload.isBlank()) throw IOException("Empty body from $base$path")
            json.parseToJsonElement(payload)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            cooldownUntil[cooldownKey] = clock() + COOLDOWN_MS
            println("MonochromeApi: $base$path failed: ${t.message}")
            throw t
        }
    }

    suspend fun tracksSearchTracks(query: String, limit: Int = 20): JsonElement =
        getTracksApiJson("/search/tracks", mapOf("q" to query.trim(), "limit" to limit.toString()))

    suspend fun tracksSearchReleases(query: String, limit: Int = 20): JsonElement =
        getTracksApiJson("/search/releases", mapOf("q" to query.trim(), "limit" to limit.toString()))

    suspend fun tracksSearchArtists(query: String, limit: Int = 20): JsonElement =
        getTracksApiJson("/search/artists", mapOf("q" to query.trim(), "limit" to limit.toString()))

    suspend fun tracksGetRelease(id: String): JsonElement =
        getTracksApiJson("/releases/$id")

    suspend fun tracksGetArtist(id: String): JsonElement =
        getTracksApiJson("/artists/$id")

    fun tracksStreamUrl(rawId: String): String {
        val custom = customInstanceProvider()?.trim()?.trimEnd('/')
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        val base = custom ?: TRACKS_API_BASE
        return "$base/track/${rawId.removePrefix("mono:tracks:")}"
    }

    suspend fun searchTracks(query: String, limit: Int = 25, offset: Int = 0): JsonElement =
        getJson("/search/", mapOf("s" to query, "limit" to limit.toString(), "offset" to offset.toString()))

    suspend fun searchByIsrc(isrc: String): JsonElement =
        getJson("/search/", mapOf("i" to isrc.trim()))

    suspend fun searchArtists(query: String, limit: Int = 20, offset: Int = 0): JsonElement =
        getJson("/search/", mapOf("a" to query, "limit" to limit.toString(), "offset" to offset.toString()))

    suspend fun searchAlbums(query: String, limit: Int = 20, offset: Int = 0): JsonElement =
        getJson("/search/", mapOf("al" to query, "limit" to limit.toString(), "offset" to offset.toString()))

    suspend fun searchPlaylists(query: String, limit: Int = 20, offset: Int = 0): JsonElement =
        getJson("/search/", mapOf("p" to query, "limit" to limit.toString(), "offset" to offset.toString()))

    suspend fun getTrackInfo(id: String): JsonElement =
        getJson("/info/", mapOf("id" to id))

    suspend fun getTrackStream(id: String, quality: String): JsonElement =
        getJson("/track/", mapOf("id" to id, "quality" to quality), streaming = true)

    suspend fun getAlbum(id: String, offset: Int = 0, limit: Int = 500): JsonElement =
        getJson("/album/", mapOf("id" to id, "offset" to offset.toString(), "limit" to limit.toString()))

    suspend fun getArtist(id: String): JsonElement =
        getJson("/artist/", mapOf("id" to id))

    suspend fun getArtistFeed(id: String): JsonElement =
        getJson("/artist/", mapOf("f" to id, "skip_tracks" to "true"))

    suspend fun getPlaylist(id: String, offset: Int = 0, limit: Int = 500): JsonElement =
        getJson("/playlist/", mapOf("id" to id, "offset" to offset.toString(), "limit" to limit.toString()))
}
