package dev.brahmkshatriya.echo.oneforall.engine.lyrics

import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID

/** External public lyrics source that does not belong to an audio streaming extension. */
internal interface ExternalLyricsSource {
    val id: String
    val displayName: String
    suspend fun fetch(track: Track, settings: Settings?): List<Lyrics>
}

internal object ExternalLyricsRegistry {
    val all: List<ExternalLyricsSource> = listOf(
        LrcLibSource,
        BiniLyricsPlusSource,
        SpicyLyricsSource,
        UnisonLyricsSource,
        MusixmatchLyricsSource,
        NeteaseLyricsSource,
        KuGouLyricsSource,
        QqMusicLyricsSource,
        GeniusLyricsSource
    )

    private val byId = all.associateBy { it.id }
    fun find(id: String): ExternalLyricsSource? = byId[id]
}

private fun Track.primaryArtist(): String = artists.firstOrNull()?.name?.trim().orEmpty()

private fun buildLyricsResult(
    source: ExternalLyricsSource,
    track: Track,
    content: Lyrics.Lyric,
    suffix: String = ""
): Lyrics = Lyrics(
    id = "lyrics:${source.id}:${track.id}:$suffix",
    title = track.title,
    subtitle = source.displayName,
    lyrics = content
)

// 1. LRCLIB (https://lrclib.net)
private object LrcLibSource : ExternalLyricsSource {
    override val id = "lrclib"
    override val displayName = "LRCLIB"

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val title = LyricsParsers.cleanTitle(track.title)
        val artist = track.primaryArtist()
        if (title.isBlank()) return emptyList()

        val exactParams = buildMap {
            put("track_name", title)
            if (artist.isNotEmpty()) put("artist_name", artist)
            track.album?.title?.trim()?.takeIf { it.isNotEmpty() }?.let { put("album_name", it) }
            track.duration?.takeIf { it > 0 }?.let { put("duration", (it / 1000L).toString()) }
        }
        val exact = runCatching { ExternalLyricsHttp.getJson("https://lrclib.net/api/get", exactParams) as? JsonObject }.getOrNull()
        exact?.let { parseLrcLibItem(it, track) }?.let { return listOf(it) }

        val searchQuery = "$title $artist".trim()
        val arr = runCatching {
            ExternalLyricsHttp.getJson("https://lrclib.net/api/search", mapOf("q" to searchQuery)) as? JsonArray
        }.getOrNull() ?: return emptyList()

        return arr.mapNotNull { (it as? JsonObject)?.let { obj -> parseLrcLibItem(obj, track) } }.take(2)
    }

    private fun parseLrcLibItem(obj: JsonObject, track: Track): Lyrics? {
        val synced = obj["syncedLyrics"]?.jsonPrimitive?.contentOrNull
        val plain = obj["plainLyrics"]?.jsonPrimitive?.contentOrNull
        val data: Lyrics.Lyric = LyricsParsers.parseLrc(synced)
            ?: plain?.takeIf { it.isNotBlank() }?.let { Lyrics.Simple(it.trim()) }
            ?: return null
        val itemId = obj["id"]?.jsonPrimitive?.contentOrNull ?: ""
        return buildLyricsResult(this, track, data, itemId)
    }
}

// 2. Bini / LyricsPlus (Apple Music + multi-source proxy)
private object BiniLyricsPlusSource : ExternalLyricsSource {
    override val id = "bini"
    override val displayName = "Bini (Apple Music)"

    private val mirrors = listOf(
        "https://lyricsplus.binimum.org/v2/lyrics/get",
        "https://lyricsplus.prjktla.workers.dev/v2/lyrics/get",
        "https://lyricsplus.atomix.one/v2/lyrics/get"
    )

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val title = LyricsParsers.cleanTitle(track.title)
        val artist = track.primaryArtist()
        if (title.isBlank()) return emptyList()

        val params = buildMap {
            put("title", title)
            if (artist.isNotEmpty()) put("artist", artist)
            track.album?.title?.trim()?.takeIf { it.isNotEmpty() }?.let { put("album", it) }
            track.duration?.takeIf { it > 0 }?.let { put("duration", (it / 1000L).toString()) }
            track.isrc?.trim()?.takeIf { it.isNotEmpty() }?.let { put("isrc", it) }
            put("source", "apple,lyricsplus,musixmatch,spotify")
        }

        for (url in mirrors) {
            val obj = runCatching { ExternalLyricsHttp.getJson(url, params) as? JsonObject }.getOrNull() ?: continue
            parsePayload(obj, track)?.let { return listOf(it) }
        }
        return emptyList()
    }

    private fun parsePayload(obj: JsonObject, track: Track): Lyrics? {
        val lyricsEl = obj["lyrics"]
        val linesArray: JsonArray? = when (lyricsEl) {
            is JsonArray -> lyricsEl
            is JsonObject -> lyricsEl["lines"] as? JsonArray
            else -> obj["lines"] as? JsonArray
        }
        if (linesArray != null) {
            val items = linesArray.mapNotNull { el ->
                val lineObj = el as? JsonObject ?: return@mapNotNull null
                val text = (lineObj["words"] ?: lineObj["text"] ?: lineObj["line"])?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val start = (lineObj["startTimeMs"] ?: lineObj["time"])?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                val end = lineObj["endTimeMs"]?.jsonPrimitive?.longOrNull
                    ?: lineObj["duration"]?.jsonPrimitive?.longOrNull?.let { start + it }
                    ?: (start + 4_000L)
                Lyrics.Item(text = text, startTime = start, endTime = maxOf(start, end))
            }
            if (items.isNotEmpty()) {
                val provider = obj["provider"]?.jsonPrimitive?.contentOrNull?.replaceFirstChar { it.uppercase() }
                val label = if (!provider.isNullOrBlank()) "$provider (Bini)" else displayName
                return Lyrics(
                    id = "lyrics:$id:${track.id}",
                    title = track.title,
                    subtitle = label,
                    lyrics = Lyrics.Timed(items)
                )
            }
        }
        val lrcRaw = obj["lrc"]?.jsonPrimitive?.contentOrNull
        LyricsParsers.parseLrc(lrcRaw)?.let { return buildLyricsResult(this, track, it) }
        val plain = obj["plain"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        return buildLyricsResult(this, track, Lyrics.Simple(plain.trim()))
    }
}

// 3. Spicy Lyrics (https://api.spicylyrics.org)
private object SpicyLyricsSource : ExternalLyricsSource {
    override val id = "spicy"
    override val displayName = "Spicy Lyrics"
    private val SPOTIFY_ID_REGEX = Regex("^[A-Za-z0-9]{22}$")

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val candidates = buildList {
            track.id.substringAfterLast(':').takeIf { SPOTIFY_ID_REGEX.matches(it) }?.let(::add)
            track.extras["spotifyId"]?.takeIf { SPOTIFY_ID_REGEX.matches(it) }?.let(::add)
            track.isrc?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }.distinct()
        if (candidates.isEmpty()) return emptyList()

        val apiKey = settings?.getString("lyrics_spicy_api_key")?.trim()?.takeIf { it.isNotEmpty() }
        val headers = buildMap {
            put("Accept", "application/json")
            if (apiKey != null) put("X-Api-Key", apiKey)
        }

        for (lookupId in candidates) {
            val root = runCatching {
                ExternalLyricsHttp.getJson("https://api.spicylyrics.org/v1/lyrics/$lookupId", headers = headers) as? JsonObject
            }.getOrNull() ?: continue
            val body = (root["Body"] as? JsonObject) ?: root
            val content = (body["Content"] as? JsonArray) ?: continue
            val items = mutableListOf<Lyrics.Item>()
            for (el in content) {
                val line = el as? JsonObject ?: continue
                val startSec = line["StartTime"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                val endSec = line["EndTime"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                val text = line["Text"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: (line["Lead"] as? JsonObject)?.get("Syllables")?.let { sylls ->
                        (sylls as? JsonArray)?.joinToString("") { s ->
                            val sObj = s as? JsonObject
                            val w = sObj?.get("Text")?.jsonPrimitive?.contentOrNull.orEmpty()
                            val part = if (sObj?.get("IsPartOfWord")?.jsonPrimitive?.contentOrNull == "true") "" else " "
                            w + part
                        }?.trim()
                    }
                    ?: continue
                if (text.isNotEmpty() && startSec != null) {
                    val startMs = (startSec * 1000.0).toLong()
                    val endMs = endSec?.let { (it * 1000.0).toLong() } ?: (startMs + 4_000L)
                    items.add(Lyrics.Item(text = text, startTime = startMs, endTime = maxOf(startMs, endMs)))
                }
            }
            if (items.isNotEmpty()) {
                return listOf(buildLyricsResult(this, track, Lyrics.Timed(items), lookupId))
            }
        }
        return emptyList()
    }
}

// 4. Unison (https://unison.boidu.dev)
private object UnisonLyricsSource : ExternalLyricsSource {
    override val id = "unison"
    override val displayName = "Unison"

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val title = LyricsParsers.cleanTitle(track.title)
        val artist = track.primaryArtist()
        if (title.isBlank()) return emptyList()

        val params = buildMap {
            put("song", title)
            if (artist.isNotEmpty()) put("artist", artist)
            track.album?.title?.trim()?.takeIf { it.isNotEmpty() }?.let { put("album", it) }
            track.duration?.takeIf { it > 0 }?.let { put("duration", (it / 1000L).toString()) }
        }
        val raw = runCatching { ExternalLyricsHttp.getText("https://unison.boidu.dev/lyrics", params) }.getOrNull()
            ?: return emptyList()

        val trimmed = raw.trim()
        if (trimmed.startsWith("<")) {
            LyricsParsers.parseTtml(trimmed)?.let { return listOf(buildLyricsResult(this, track, it)) }
        }
        if (trimmed.startsWith("{")) {
            val obj = runCatching { ExternalLyricsHttp.json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
            val ttml = obj?.get("ttml")?.jsonPrimitive?.contentOrNull
            LyricsParsers.parseTtml(ttml)?.let { return listOf(buildLyricsResult(this, track, it)) }
            val lrc = obj?.get("lrc")?.jsonPrimitive?.contentOrNull ?: obj?.get("syncedLyrics")?.jsonPrimitive?.contentOrNull
            LyricsParsers.parseLrc(lrc)?.let { return listOf(buildLyricsResult(this, track, it)) }
            val plain = obj?.get("lyrics")?.jsonPrimitive?.contentOrNull ?: obj?.get("plainLyrics")?.jsonPrimitive?.contentOrNull
            if (!plain.isNullOrBlank()) return listOf(buildLyricsResult(this, track, Lyrics.Simple(plain.trim())))
        }
        LyricsParsers.parseLrc(trimmed)?.let { return listOf(buildLyricsResult(this, track, it)) }
        return emptyList()
    }
}

// 5. Musixmatch (desktop anonymous token)
private object MusixmatchLyricsSource : ExternalLyricsSource {
    override val id = "musixmatch"
    override val displayName = "Musixmatch"
    private const val BASE = "https://apic-desktop.musixmatch.com/ws/1.1"

    @Volatile private var cachedToken: String? = null
    @Volatile private var tokenFetchedAt: Long = 0L

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val title = LyricsParsers.cleanTitle(track.title)
        val artist = track.primaryArtist()
        if (title.isBlank()) return emptyList()

        val customToken = settings?.getString("lyrics_mxm_user_token")?.trim()?.takeIf { it.isNotEmpty() }
        val token = customToken ?: getOrFetchToken() ?: return emptyList()

        val params = buildMap {
            put("format", "json")
            put("namespace", "lyrics_richsynched")
            put("subtitle_format", "lrc")
            put("app_id", "web-desktop-app-v1.0")
            put("usertoken", token)
            put("q_track", title)
            if (artist.isNotEmpty()) put("q_artist", artist)
            track.duration?.takeIf { it > 0 }?.let { put("q_duration", (it / 1000L).toString()) }
        }
        val root = runCatching { ExternalLyricsHttp.getJson("$BASE/macro.subtitles.get", params) as? JsonObject }.getOrNull()
            ?: return emptyList()
        val calls = root["message"]?.let { it as? JsonObject }
            ?.get("body")?.let { it as? JsonObject }
            ?.get("macro_calls")?.let { it as? JsonObject } ?: return emptyList()

        val status = root["message"]?.let { it as? JsonObject }
            ?.get("header")?.let { it as? JsonObject }
            ?.get("status_code")?.jsonPrimitive?.intOrNull
        if (status == 401 && customToken == null) {
            cachedToken = null
        }

        val subtitleBody = calls["track.subtitles.get"]?.let { it as? JsonObject }
            ?.get("message")?.let { it as? JsonObject }
            ?.get("body")?.let { it as? JsonObject }
            ?.get("subtitle_list")?.let { it as? JsonArray }
            ?.firstOrNull()?.let { it as? JsonObject }
            ?.get("subtitle")?.let { it as? JsonObject }
            ?.get("subtitle_body")?.jsonPrimitive?.contentOrNull

        LyricsParsers.parseLrc(subtitleBody)?.let { return listOf(buildLyricsResult(this, track, it)) }

        val plainBody = calls["track.lyrics.get"]?.let { it as? JsonObject }
            ?.get("message")?.let { it as? JsonObject }
            ?.get("body")?.let { it as? JsonObject }
            ?.get("lyrics")?.let { it as? JsonObject }
            ?.get("lyrics_body")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }

        return plainBody?.let { listOf(buildLyricsResult(this, track, Lyrics.Simple(it.trim()))) } ?: emptyList()
    }

    private suspend fun getOrFetchToken(): String? {
        val now = System.currentTimeMillis()
        cachedToken?.takeIf { now - tokenFetchedAt < 30 * 60_000L }?.let { return it }
        val root = runCatching {
            ExternalLyricsHttp.getJson(
                "$BASE/token.get",
                mapOf("app_id" to "web-desktop-app-v1.0", "guid" to UUID.randomUUID().toString())
            ) as? JsonObject
        }.getOrNull() ?: return null
        val token = root["message"]?.let { it as? JsonObject }
            ?.get("body")?.let { it as? JsonObject }
            ?.get("user_token")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && !it.contains("UpgradeOnly", ignoreCase = true) }
            ?: return null
        cachedToken = token
        tokenFetchedAt = now
        return token
    }
}

// 6. Netease Cloud Music (https://music.163.com)
private object NeteaseLyricsSource : ExternalLyricsSource {
    override val id = "netease"
    override val displayName = "Netease"

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val title = LyricsParsers.cleanTitle(track.title)
        val artist = track.primaryArtist()
        val query = "$title $artist".trim()
        if (query.isBlank()) return emptyList()

        val body = FormBody.Builder()
            .add("s", query)
            .add("type", "1")
            .add("offset", "0")
            .add("limit", "5")
            .build()
        val search = runCatching {
            ExternalLyricsHttp.postJson(
                "https://music.163.com/api/search/get",
                body,
                mapOf("Referer" to "https://music.163.com/")
            ) as? JsonObject
        }.getOrNull() ?: return emptyList()

        val songs = (search["result"] as? JsonObject)?.get("songs") as? JsonArray ?: return emptyList()
        val songId = songs.firstOrNull()?.let { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull }
            ?: return emptyList()

        val lyricJson = runCatching {
            ExternalLyricsHttp.getJson(
                "https://music.163.com/api/song/lyric",
                mapOf("id" to songId, "lv" to "1", "tv" to "-1"),
                mapOf("Referer" to "https://music.163.com/")
            ) as? JsonObject
        }.getOrNull() ?: return emptyList()

        val lrc = (lyricJson["lrc"] as? JsonObject)?.get("lyric")?.jsonPrimitive?.contentOrNull
        val timed = LyricsParsers.parseLrc(lrc)
        return timed?.let { listOf(buildLyricsResult(this, track, it, songId)) } ?: emptyList()
    }
}

// 7. KuGou (https://lyrics.kugou.com)
private object KuGouLyricsSource : ExternalLyricsSource {
    override val id = "kugou"
    override val displayName = "KuGou"

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val title = LyricsParsers.cleanTitle(track.title)
        val artist = track.primaryArtist()
        val query = "$title $artist".trim()
        if (query.isBlank()) return emptyList()

        val params = buildMap {
            put("ver", "1")
            put("man", "yes")
            put("client", "pc")
            put("keyword", query)
            track.duration?.takeIf { it > 0 }?.let { put("duration", it.toString()) }
        }
        val search = runCatching { ExternalLyricsHttp.getJson("https://lyrics.kugou.com/search", params) as? JsonObject }
            .getOrNull() ?: return emptyList()
        val candidate = (search["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return emptyList()
        val cid = candidate["id"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val key = candidate["accesskey"]?.jsonPrimitive?.contentOrNull ?: return emptyList()

        val dl = runCatching {
            ExternalLyricsHttp.getJson(
                "https://lyrics.kugou.com/download",
                mapOf("ver" to "1", "client" to "pc", "id" to cid, "accesskey" to key, "fmt" to "lrc", "charset" to "utf8")
            ) as? JsonObject
        }.getOrNull() ?: return emptyList()

        val encoded = dl["content"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val decoded = runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        val timed = LyricsParsers.parseLrc(decoded)
        return timed?.let { listOf(buildLyricsResult(this, track, it, cid)) } ?: emptyList()
    }
}

// 8. QQ Music (https://c.y.qq.com)
private object QqMusicLyricsSource : ExternalLyricsSource {
    override val id = "qqmusic"
    override val displayName = "QQ Music"

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val title = LyricsParsers.cleanTitle(track.title)
        val artist = track.primaryArtist()
        val query = "$title $artist".trim()
        if (query.isBlank()) return emptyList()

        val headers = mapOf("Referer" to "https://y.qq.com/")
        val search = runCatching {
            ExternalLyricsHttp.getJson(
                "https://c.y.qq.com/soso/fcgi-bin/client_search_cp",
                mapOf("w" to query, "format" to "json", "n" to "5"),
                headers
            ) as? JsonObject
        }.getOrNull() ?: return emptyList()

        val songMid = ((search["data"] as? JsonObject)?.get("song") as? JsonObject)
            ?.get("list")?.let { it as? JsonArray }
            ?.firstOrNull()?.let { (it as? JsonObject)?.get("songmid")?.jsonPrimitive?.contentOrNull }
            ?: return emptyList()

        val lyricObj = runCatching {
            ExternalLyricsHttp.getJson(
                "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg",
                mapOf("songmid" to songMid, "format" to "json", "nobase64" to "0"),
                headers
            ) as? JsonObject
        }.getOrNull() ?: return emptyList()

        val encoded = lyricObj["lyric"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val decoded = runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        val timed = LyricsParsers.parseLrc(decoded)
        return timed?.let { listOf(buildLyricsResult(this, track, it, songMid)) } ?: emptyList()
    }
}

// 9. Genius (https://genius.com) - static lyrics fallback
private object GeniusLyricsSource : ExternalLyricsSource {
    override val id = "genius"
    override val displayName = "Genius"
    private val CONTAINER_REGEX = Regex(
        """<div[^>]*data-lyrics-container="true"[^>]*>(.*?)</div>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    override suspend fun fetch(track: Track, settings: Settings?): List<Lyrics> {
        val title = LyricsParsers.cleanTitle(track.title)
        val artist = track.primaryArtist()
        val query = "$title $artist".trim()
        if (query.isBlank()) return emptyList()

        val search = runCatching {
            ExternalLyricsHttp.getJson("https://genius.com/api/search/multi", mapOf("q" to query)) as? JsonObject
        }.getOrNull() ?: return emptyList()

        val sections = ((search["response"] as? JsonObject)?.get("sections") as? JsonArray).orEmpty()
        val path = sections.firstNotNullOfOrNull { sec ->
            val secObj = sec as? JsonObject ?: return@firstNotNullOfOrNull null
            if (secObj["type"]?.jsonPrimitive?.contentOrNull != "song") return@firstNotNullOfOrNull null
            (secObj["hits"] as? JsonArray)?.firstOrNull()?.let { hit ->
                ((hit as? JsonObject)?.get("result") as? JsonObject)?.get("path")?.jsonPrimitive?.contentOrNull
            }
        } ?: return emptyList()

        val pageUrl = if (path.startsWith("http")) path else "https://genius.com$path"
        val html = runCatching { ExternalLyricsHttp.getText(pageUrl) }.getOrNull() ?: return emptyList()
        val text = CONTAINER_REGEX.findAll(html)
            .map { LyricsParsers.htmlBlockToText(it.groupValues[1]) }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
            .trim()
        if (text.isBlank()) return emptyList()
        return listOf(buildLyricsResult(this, track, Lyrics.Simple(text)))
    }
}
