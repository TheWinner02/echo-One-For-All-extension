package dev.brahmkshatriya.echo.oneforall.providers.monochrome

import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Date
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Track
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

/** Parsed playback stream information returned by Monochrome `/track/` endpoint. */
data class MonochromeStreamInfo(
    val url: String,
    val quality: String,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null
)

/** Converts Monochrome / HiFi-API JSON payloads into Echo domain models. */
object MonochromeConverter {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val NUMERIC_ID_REGEX = Regex("\\d+")
    private val DATE_REGEX = Regex("^(\\d{4})(?:-(\\d{2}))?(?:-(\\d{2}))?")
    private val MPD_BASE_URL_REGEX = Regex("<BaseURL[^>]*>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)

    fun extractNumericId(raw: String): String {
        val trimmed = raw.trim()
        val last = trimmed.substringAfterLast(':')
        if (last.all { it.isDigit() } && last.isNotEmpty()) return last
        return NUMERIC_ID_REGEX.find(trimmed)?.value.orEmpty()
    }

    fun extractRawId(raw: String): String =
        raw.trim().substringAfterLast(':')

    fun imageUrl(uuid: String?, size: Int = 640): String? {
        val clean = uuid?.trim().orEmpty()
        if (clean.isEmpty()) return null
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        return "https://resources.tidal.com/images/${clean.replace('-', '/')}/${size}x${size}.jpg"
    }

    private fun parseDate(raw: String?): Date? {
        val m = DATE_REGEX.find(raw?.trim().orEmpty()) ?: return null
        val y = m.groupValues[1].toIntOrNull() ?: return null
        val mo = m.groupValues[2].toIntOrNull()
        val d = m.groupValues[3].toIntOrNull()
        return Date(y, mo, d)
    }

    fun unwrapData(element: JsonElement): JsonElement =
        (element as? JsonObject)?.get("data") ?: element

    /** Recursively locates a search section array (`tracks`, `albums`, `artists`, `playlists`). */
    fun extractSearchItems(root: JsonElement, sectionKey: String): List<JsonObject> {
        val target = findSection(unwrapData(root), sectionKey, HashSet()) ?: return emptyList()
        val items = (target as? JsonObject)?.get("items") as? JsonArray ?: (target as? JsonArray) ?: return emptyList()
        return items.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            (obj["item"] as? JsonObject) ?: obj
        }
    }

    private fun findSection(el: JsonElement, key: String, visited: MutableSet<Int>): JsonElement? {
        val identity = System.identityHashCode(el)
        if (!visited.add(identity)) return null
        when (el) {
            is JsonObject -> {
                el[key]?.let { candidate ->
                    if (candidate is JsonObject && candidate["items"] is JsonArray) return candidate
                    if (candidate is JsonArray) return candidate
                }
                if (el["items"] is JsonArray && !el.containsKey("tracks") && !el.containsKey("albums") &&
                    !el.containsKey("artists") && !el.containsKey("playlists")) {
                    return el
                }
                for (value in el.values) {
                    findSection(value, key, visited)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in el) {
                    findSection(item, key, visited)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    private fun parseArtists(obj: JsonObject): List<Artist> {
        val list = (obj["artists"] as? JsonArray)?.mapNotNull { parseSingleArtist(it as? JsonObject) }.orEmpty()
        if (list.isNotEmpty()) return list
        return listOfNotNull(parseSingleArtist(obj["artist"] as? JsonObject))
    }

    private fun parseSingleArtist(obj: JsonObject?): Artist? {
        obj ?: return null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val pic = obj["picture"]?.jsonPrimitive?.contentOrNull
        return Artist(
            id = "mono:artist:$id",
            name = name,
            cover = imageUrl(pic, 750)?.toImageHolder()
        )
    }

    fun jsonToTrack(raw: JsonObject): Track? {
        val obj = (raw["item"] as? JsonObject) ?: raw
        if (obj.containsKey("trackId") || obj.containsKey("releaseId") || obj.containsKey("artistNames")) {
            return tracksJsonToTrack(obj)
        }
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val version = obj["version"]?.jsonPrimitive?.contentOrNull?.trim()
        val fullTitle = if (!version.isNullOrEmpty() && !title.contains(version, ignoreCase = true)) {
            "$title ($version)"
        } else title

        val artists = parseArtists(obj)
        val albumObj = obj["album"] as? JsonObject
        val coverUuid = albumObj?.get("cover")?.jsonPrimitive?.contentOrNull
            ?: obj["cover"]?.jsonPrimitive?.contentOrNull
        val cover = imageUrl(coverUuid)?.toImageHolder()
        val album = albumObj?.let { alb ->
            val albId = alb["id"]?.jsonPrimitive?.contentOrNull
            val albTitle = alb["title"]?.jsonPrimitive?.contentOrNull?.trim()
            if (!albId.isNullOrBlank() && !albTitle.isNullOrBlank()) {
                Album(id = "mono:album:$albId", title = albTitle, cover = cover, artists = artists)
            } else null
        }

        val durationSec = obj["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val durationMs = (durationSec * 1000.0).toLong().takeIf { it > 0L }
        val isrc = obj["isrc"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val isExplicit = obj["explicit"]?.jsonPrimitive?.booleanOrNull ?: false
        val releaseDate = parseDate(
            albumObj?.get("releaseDate")?.jsonPrimitive?.contentOrNull
                ?: obj["streamStartDate"]?.jsonPrimitive?.contentOrNull
        )

        return Track(
            id = "mono:track:$id",
            title = fullTitle,
            artists = artists,
            album = album,
            cover = cover,
            duration = durationMs,
            releaseDate = releaseDate,
            isExplicit = isExplicit,
            isrc = isrc,
            extras = mapOf("monochromeId" to id)
        )
    }

    /** Converts a track object from `tracks.monochrome.st` into an Echo [Track]. */
    fun tracksJsonToTrack(
        obj: JsonObject,
        fallbackReleaseId: String? = null,
        fallbackAlbumTitle: String? = null,
        fallbackArtwork: String? = null,
        fallbackReleaseDate: String? = null
    ): Track? {
        val id = (obj["trackId"] ?: obj["id"])?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null

        val artistObjects = (obj["artists"] as? JsonArray)?.mapNotNull { el ->
            val a = el as? JsonObject ?: return@mapNotNull null
            val aId = (a["artistId"] ?: a["id"])?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: ""
            val aName = (a["name"] ?: a["displayName"])?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val avatar = a["avatar"]?.jsonPrimitive?.contentOrNull
            Artist(id = if (aId.isNotEmpty()) "mono:tracks-artist:$aId" else "", name = aName, cover = imageUrl(avatar, 750)?.toImageHolder())
        }.orEmpty()

        val artists = if (artistObjects.isNotEmpty()) {
            artistObjects
        } else {
            val ids = (obj["artistIds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val names = (obj["artistNames"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }.orEmpty()
            names.mapIndexedNotNull { idx, name ->
                if (name.isBlank()) null else {
                    val aId = ids.getOrNull(idx).orEmpty()
                    Artist(id = if (aId.isNotEmpty()) "mono:tracks-artist:$aId" else "", name = name)
                }
            }
        }

        val artwork = (obj["artwork"] ?: obj["cover"])?.jsonPrimitive?.contentOrNull ?: fallbackArtwork
        val cover = imageUrl(artwork)?.toImageHolder()
        val releaseId = obj["releaseId"]?.jsonPrimitive?.contentOrNull ?: fallbackReleaseId
        val albumTitle = (obj["albumTitle"] ?: obj["releaseTitle"])?.jsonPrimitive?.contentOrNull?.trim()
            ?: (obj["release"] as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull?.trim()
            ?: fallbackAlbumTitle
        val album = if (!releaseId.isNullOrBlank() && !albumTitle.isNullOrBlank()) {
            Album(id = "mono:tracks-album:$releaseId", title = albumTitle, cover = cover, artists = artists)
        } else null

        val rawDuration = obj["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val durationMs = when {
            rawDuration <= 0.0 -> null
            rawDuration > 1000.0 -> rawDuration.toLong()
            else -> (rawDuration * 1000.0).toLong()
        }
        val isrc = obj["isrc"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val isExplicit = obj["explicit"]?.jsonPrimitive?.booleanOrNull ?: false
        val releaseDate = parseDate(obj["releaseDate"]?.jsonPrimitive?.contentOrNull ?: fallbackReleaseDate)

        return Track(
            id = "mono:tracks:$id",
            title = title,
            artists = artists,
            album = album,
            cover = cover,
            duration = durationMs,
            releaseDate = releaseDate,
            isExplicit = isExplicit,
            isrc = isrc,
            extras = mapOf("monochromeId" to id, "source" to "tracks")
        )
    }

    /** Converts a release object from `tracks.monochrome.st` into an Echo [Album]. */
    fun tracksJsonToAlbum(obj: JsonObject): Album? {
        val id = (obj["releaseId"] ?: obj["id"])?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val cover = imageUrl((obj["artwork"] ?: obj["cover"])?.jsonPrimitive?.contentOrNull)?.toImageHolder()
        val names = (obj["artistNames"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }.orEmpty()
        val ids = (obj["artistIds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        val artists = names.mapIndexedNotNull { idx, n ->
            if (n.isBlank()) null else Artist(id = ids.getOrNull(idx)?.let { "mono:tracks-artist:$it" } ?: "", name = n)
        }
        return Album(
            id = "mono:tracks-album:$id",
            title = title,
            cover = cover,
            artists = artists,
            releaseDate = parseDate(obj["releaseDate"]?.jsonPrimitive?.contentOrNull)
        )
    }

    /** Converts an artist object from `tracks.monochrome.st` into an Echo [Artist]. */
    fun tracksJsonToArtist(obj: JsonObject): Artist? {
        val id = (obj["artistId"] ?: obj["id"])?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val name = (obj["name"] ?: obj["displayName"])?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val avatar = (obj["avatar"] ?: obj["picture"])?.jsonPrimitive?.contentOrNull
        return Artist(id = "mono:tracks-artist:$id", name = name, cover = imageUrl(avatar, 750)?.toImageHolder())
    }

    fun jsonToAlbum(obj: JsonObject): Album? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val artists = parseArtists(obj)
        val cover = imageUrl(obj["cover"]?.jsonPrimitive?.contentOrNull)?.toImageHolder()
        val trackCount = obj["numberOfTracks"]?.jsonPrimitive?.longOrNull
        val releaseDate = parseDate(obj["releaseDate"]?.jsonPrimitive?.contentOrNull)
        val isExplicit = obj["explicit"]?.jsonPrimitive?.booleanOrNull ?: false
        return Album(
            id = "mono:album:$id",
            title = title,
            cover = cover,
            artists = artists,
            trackCount = trackCount,
            releaseDate = releaseDate,
            isExplicit = isExplicit
        )
    }

    fun jsonToArtist(obj: JsonObject): Artist? {
        val root = (obj["artist"] as? JsonObject) ?: obj
        val id = root["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val name = root["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val pic = root["picture"]?.jsonPrimitive?.contentOrNull
            ?: root["selectedAlbumCoverFallback"]?.jsonPrimitive?.contentOrNull
        return Artist(
            id = "mono:artist:$id",
            name = name,
            cover = imageUrl(pic, 750)?.toImageHolder()
        )
    }

    fun jsonToPlaylist(obj: JsonObject): Playlist? {
        val id = (obj["uuid"] ?: obj["id"])?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val coverUuid = (obj["squareImage"] ?: obj["image"] ?: obj["cover"])?.jsonPrimitive?.contentOrNull
        val trackCount = obj["numberOfTracks"]?.jsonPrimitive?.longOrNull
        val description = obj["description"]?.jsonPrimitive?.contentOrNull?.trim()
        return Playlist(
            id = "mono:playlist:$id",
            title = title,
            isEditable = false,
            cover = imageUrl(coverUuid)?.toImageHolder(),
            trackCount = trackCount,
            description = description
        )
    }

    /**
     * Extracts a direct HTTP audio URL from a Monochrome `/track/` response.
     * Supports `OriginalTrackUrl`, base64-encoded BTS JSON (`urls`), or plain `<BaseURL>` in MPD.
     */
    fun extractStreamInfo(root: JsonElement, fallbackQuality: String): MonochromeStreamInfo? {
        val unwrapped = unwrapData(root)
        val entries = when (unwrapped) {
            is JsonArray -> unwrapped.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(unwrapped)
            else -> return null
        }

        var directUrl: String? = null
        var manifestRaw: String? = null
        var quality: String? = null
        var bitDepth: Int? = null
        var sampleRate: Int? = null

        for (entry in entries) {
            entry["OriginalTrackUrl"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("http") }?.let { directUrl = it }
            entry["manifest"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { manifestRaw = it }
            entry["audioQuality"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { quality = it }
            entry["bitDepth"]?.jsonPrimitive?.intOrNull?.let { bitDepth = it }
            entry["sampleRate"]?.jsonPrimitive?.intOrNull?.let { sampleRate = it }
        }

        val resolvedUrl = directUrl ?: manifestRaw?.let(::decodeManifestUrl) ?: return null
        return MonochromeStreamInfo(
            url = resolvedUrl,
            quality = quality ?: fallbackQuality,
            bitDepth = bitDepth,
            sampleRate = sampleRate
        )
    }

    private fun decodeManifestUrl(manifest: String): String? {
        val decoded = runCatching {
            String(Base64.getDecoder().decode(manifest.trim()), Charsets.UTF_8)
        }.getOrElse { manifest }

        val trimmed = decoded.trim()
        if (trimmed.startsWith("{")) {
            val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
            val urls = (obj["urls"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { u -> u.startsWith("http") } }
                .orEmpty()
            return urls.firstOrNull()
        }
        if (trimmed.contains("<MPD")) {
            // Simple non-segmented MPD fallback: extract direct BaseURL when present.
            if (!trimmed.contains("<SegmentTemplate", ignoreCase = true) &&
                !trimmed.contains("<SegmentList", ignoreCase = true)
            ) {
                return MPD_BASE_URL_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim()
                    ?.takeIf { it.startsWith("http") }
            }
        }
        return null
    }
}
