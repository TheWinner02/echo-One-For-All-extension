package dev.brahmkshatriya.echo.oneforall.providers.monochrome

import dev.brahmkshatriya.echo.common.clients.AlbumClient
import dev.brahmkshatriya.echo.common.clients.ArtistClient
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.HomeFeedClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.clients.SettingsChangeListenerClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Streamable.Media.Companion.toServerMedia
import dev.brahmkshatriya.echo.common.models.Tab
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.providers.GlobalSettingsProvider
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.SettingList
import dev.brahmkshatriya.echo.common.settings.SettingOnClick
import dev.brahmkshatriya.echo.common.settings.SettingTextInput
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Monochrome provider backed by public HiFi-API mirrors (`monochrome.tf`, `squid.wtf`, `qqdl.site`).
 * Requires no user login and supports ISRC lookup plus lossless/hi-res FLAC streaming.
 */
open class MonochromeExtension internal constructor(
    private val httpClient: OkHttpClient,
    private val injectedApi: MonochromeApi? = null
) : ExtensionClient,
    HomeFeedClient,
    SearchFeedClient,
    TrackClient,
    AlbumClient,
    ArtistClient,
    PlaylistClient,
    SettingsChangeListenerClient,
    GlobalSettingsProvider {

    companion object {
        private const val KEY_QUALITY = "monochrome_quality"
        private const val KEY_CUSTOM_INSTANCE = "monochrome_custom_instance"
        private const val KEY_RESET_MIRRORS = "monochrome_reset_mirrors"

        private val QUALITY_VALUES = listOf("HI_RES_LOSSLESS", "LOSSLESS", "HIGH", "LOW")
        private val QUALITY_TITLES = listOf(
            "Hi-Res Lossless (up to 24-bit/192kHz)",
            "Lossless (FLAC 16-bit/44.1kHz)",
            "High (AAC 320 kbps)",
            "Low (AAC 96 kbps)"
        )
    }

    @Suppress("unused")
    constructor() : this(
        httpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build(),
        injectedApi = null
    )

    private lateinit var settings: Settings
    private val api: MonochromeApi by lazy {
        injectedApi ?: MonochromeApi(
            baseHttpClient = httpClient,
            customInstanceProvider = {
                if (::settings.isInitialized) settings.getString(KEY_CUSTOM_INSTANCE) else null
            }
        )
    }

    override fun setGlobalSettings(globalSettings: Settings) {
        ExtensionText.settings = globalSettings
    }

    override fun setSettings(settings: Settings) {
        this.settings = settings
    }

    override suspend fun onInitialize() = Unit

    override suspend fun onExtensionSelected() = Unit

    override suspend fun onSettingsChanged(settings: Settings, key: String?) {
        if (key == KEY_CUSTOM_INSTANCE) {
            api.resetCooldowns()
        }
    }

    override suspend fun getSettingItems(): List<Setting> = listOf(
        SettingList(
            title = ExtensionText.get("providers.audio_quality", "Audio quality"),
            key = KEY_QUALITY,
            entryTitles = QUALITY_TITLES,
            entryValues = QUALITY_VALUES,
            defaultEntryIndex = 1
        ),
        SettingTextInput(
            title = ExtensionText.get("providers.custom_instance", "Custom Monochrome/HiFi API URL"),
            key = KEY_CUSTOM_INSTANCE,
            summary = ExtensionText.get("providers.custom_instance_summary", "Optional HTTPS mirror tried before built-in public instances."),
            defaultValue = ""
        ),
        SettingOnClick(
            title = ExtensionText.get("providers.reset_mirrors", "Reset mirror cooldowns"),
            key = KEY_RESET_MIRRORS,
            summary = ExtensionText.get("providers.reset_mirrors_summary", "Re-enable all public Monochrome instances.")
        ) {
            api.resetCooldowns()
        }
    )

    private fun preferredQuality(): String =
        if (::settings.isInitialized) {
            settings.getString(KEY_QUALITY)?.takeIf { it in QUALITY_VALUES } ?: "LOSSLESS"
        } else "LOSSLESS"

    // --- HOME FEED ---

    override suspend fun loadHomeFeed(): Feed<Shelf> = withContext(Dispatchers.IO) {
        val tracks = runCatching {
            val el = api.tracksSearchTracks("Top Hits", limit = 15) as? JsonObject
            (el?.get("tracks") as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(MonochromeConverter::tracksJsonToTrack) }.orEmpty()
        }.getOrDefault(emptyList()).ifEmpty {
            runCatching {
                MonochromeConverter.extractSearchItems(api.searchTracks("Top Hits", limit = 15), "tracks")
                    .mapNotNull(MonochromeConverter::jsonToTrack)
            }.getOrDefault(emptyList())
        }
        val shelves = if (tracks.isNotEmpty()) {
            listOf(Shelf.Lists.Tracks(id = "mono:home:tracks", title = "Monochrome", list = tracks))
        } else emptyList()
        shelves.toFeed()
    }

    // --- SEARCH ---

    override suspend fun loadSearchFeed(query: String): Feed<Shelf> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) {
            return@withContext emptyList<Shelf>().toFeed()
        }
        val tabs = listOf(
            Tab("all", ExtensionText.category("all")),
            Tab("tracks", ExtensionText.category("tracks")),
            Tab("albums", ExtensionText.category("albums")),
            Tab("artists", ExtensionText.category("artists")),
            Tab("playlists", ExtensionText.category("playlists"))
        )
        Feed(tabs) { tab ->
            val shelves = coroutineScope {
                when (tab?.id) {
                    "tracks" -> listOfNotNull(searchTracksShelf(q))
                    "albums" -> listOfNotNull(searchAlbumsShelf(q))
                    "artists" -> listOfNotNull(searchArtistsShelf(q))
                    "playlists" -> listOfNotNull(searchPlaylistsShelf(q))
                    else -> {
                        val tDef = async { runCatching { searchTracksShelf(q) }.getOrNull() }
                        val alDef = async { runCatching { searchAlbumsShelf(q) }.getOrNull() }
                        val arDef = async { runCatching { searchArtistsShelf(q) }.getOrNull() }
                        val pDef = async { runCatching { searchPlaylistsShelf(q) }.getOrNull() }
                        listOfNotNull(tDef.await(), alDef.await(), arDef.await(), pDef.await())
                    }
                }
            }
            shelves.toFeedData()
        }
    }

    private suspend fun searchTracksShelf(query: String): Shelf? {
        val clean = if (query.startsWith("isrc:", ignoreCase = true)) {
            query.substringAfter(':').trim()
        } else query
        val tracksApiItems = runCatching {
            val el = api.tracksSearchTracks(clean, limit = 20) as? JsonObject
            (el?.get("tracks") as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(MonochromeConverter::tracksJsonToTrack) }
                .orEmpty()
        }.getOrDefault(emptyList())

        val items = tracksApiItems.ifEmpty {
            val el = if (query.startsWith("isrc:", ignoreCase = true)) {
                api.searchByIsrc(clean)
            } else {
                api.searchTracks(query)
            }
            MonochromeConverter.extractSearchItems(el, "tracks")
                .mapNotNull(MonochromeConverter::jsonToTrack)
        }
        if (items.isEmpty()) return null
        return Shelf.Lists.Tracks(id = "mono:search:tracks:$query", title = ExtensionText.category("tracks"), list = items)
    }

    private suspend fun searchAlbumsShelf(query: String): Shelf? {
        val tracksApiItems = runCatching {
            val el = api.tracksSearchReleases(query, limit = 20) as? JsonObject
            (el?.get("releases") as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(MonochromeConverter::tracksJsonToAlbum) }
                .orEmpty()
        }.getOrDefault(emptyList())
        val items = tracksApiItems.ifEmpty {
            MonochromeConverter.extractSearchItems(api.searchAlbums(query), "albums")
                .mapNotNull(MonochromeConverter::jsonToAlbum)
        }
        if (items.isEmpty()) return null
        return Shelf.Lists.Items(id = "mono:search:albums:$query", title = ExtensionText.category("albums"), list = items)
    }

    private suspend fun searchArtistsShelf(query: String): Shelf? {
        val tracksApiItems = runCatching {
            val el = api.tracksSearchArtists(query, limit = 20) as? JsonObject
            (el?.get("artists") as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(MonochromeConverter::tracksJsonToArtist) }
                .orEmpty()
        }.getOrDefault(emptyList())
        val items = tracksApiItems.ifEmpty {
            MonochromeConverter.extractSearchItems(api.searchArtists(query), "artists")
                .mapNotNull(MonochromeConverter::jsonToArtist)
        }
        if (items.isEmpty()) return null
        return Shelf.Lists.Items(id = "mono:search:artists:$query", title = ExtensionText.category("artists"), list = items)
    }

    private suspend fun searchPlaylistsShelf(query: String): Shelf? {
        val items = MonochromeConverter.extractSearchItems(api.searchPlaylists(query), "playlists")
            .mapNotNull(MonochromeConverter::jsonToPlaylist)
        if (items.isEmpty()) return null
        return Shelf.Lists.Items(id = "mono:search:playlists:$query", title = ExtensionText.category("playlists"), list = items)
    }

    // --- TRACK CLIENT ---

    override suspend fun loadTrack(track: Track, isDownload: Boolean): Track = withContext(Dispatchers.IO) {
        if (track.id.startsWith("mono:tracks:") || track.extras["source"] == "tracks") {
            val rawId = MonochromeConverter.extractRawId(track.id)
            if (rawId.isEmpty()) return@withContext track.copy(streamables = emptyList())
            val streamable = Streamable.server(
                id = rawId,
                quality = 1411,
                title = "Monochrome FLAC",
                extras = mapOf("id" to rawId, "source" to "tracks")
            )
            return@withContext track.copy(streamables = listOf(streamable))
        }

        val id = MonochromeConverter.extractNumericId(track.id)
        val fetched = when {
            id.isNotEmpty() -> track
            !track.isrc.isNullOrBlank() -> runCatching {
                val el = api.tracksSearchTracks(track.isrc!!, limit = 5) as? JsonObject
                (el?.get("tracks") as? JsonArray)
                    ?.firstNotNullOfOrNull { (it as? JsonObject)?.let(MonochromeConverter::tracksJsonToTrack) }
            }.getOrNull() ?: runCatching {
                MonochromeConverter.extractSearchItems(api.searchByIsrc(track.isrc!!), "tracks")
                    .firstNotNullOfOrNull(MonochromeConverter::jsonToTrack)
            }.getOrNull() ?: track
            else -> track
        }

        if (fetched.id.startsWith("mono:tracks:") || fetched.extras["source"] == "tracks") {
            val rawId = MonochromeConverter.extractRawId(fetched.id)
            val streamable = Streamable.server(
                id = rawId,
                quality = 1411,
                title = "Monochrome FLAC",
                extras = mapOf("id" to rawId, "source" to "tracks")
            )
            return@withContext fetched.copy(streamables = listOf(streamable))
        }

        val cleanId = MonochromeConverter.extractNumericId(fetched.id).ifEmpty { id }
        if (cleanId.isEmpty()) return@withContext fetched.copy(streamables = emptyList())

        val quality = preferredQuality()
        val qualityValue = when (quality) {
            "HI_RES_LOSSLESS" -> 2400
            "LOSSLESS" -> 1411
            "HIGH" -> 320
            else -> 96
        }
        val title = when (quality) {
            "HI_RES_LOSSLESS" -> "Monochrome Hi-Res FLAC"
            "LOSSLESS" -> "Monochrome FLAC"
            "HIGH" -> "Monochrome AAC 320"
            else -> "Monochrome AAC 96"
        }

        val streamable = Streamable.server(
            id = cleanId,
            quality = qualityValue,
            title = title,
            extras = mapOf("id" to cleanId, "quality" to quality)
        )
        fetched.copy(streamables = listOf(streamable))
    }

    override suspend fun loadStreamableMedia(streamable: Streamable, isDownload: Boolean): Streamable.Media =
        withContext(Dispatchers.IO) {
            if (streamable.extras["source"] == "tracks") {
                val rawId = streamable.extras["id"] ?: MonochromeConverter.extractRawId(streamable.id)
                require(rawId.isNotEmpty()) { "Missing Monochrome track ID" }
                return@withContext api.tracksStreamUrl(rawId).toServerMedia(type = Streamable.SourceType.Progressive)
            }

            val trackId = streamable.extras["id"] ?: MonochromeConverter.extractNumericId(streamable.id)
            require(trackId.isNotEmpty()) { "Missing Monochrome track ID" }

            val requested = streamable.extras["quality"] ?: preferredQuality()
            val qualityChain = buildList {
                add(requested)
                if ("LOSSLESS" !in this) add("LOSSLESS")
                if ("HIGH" !in this) add("HIGH")
            }

            var lastError: Throwable? = null
            for (q in qualityChain) {
                try {
                    val response = api.getTrackStream(trackId, q)
                    val info = MonochromeConverter.extractStreamInfo(response, q)
                    if (info != null) {
                        return@withContext info.url.toServerMedia(type = Streamable.SourceType.Progressive)
                    }
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            throw lastError ?: IllegalStateException("Unable to resolve Monochrome stream for track $trackId")
        }

    override suspend fun loadFeed(track: Track): Feed<Shelf>? = null

    // --- ALBUM CLIENT ---

    override suspend fun loadAlbum(album: Album): Album = withContext(Dispatchers.IO) {
        if (album.id.startsWith("mono:tracks-album:")) {
            val id = MonochromeConverter.extractRawId(album.id)
            if (id.isEmpty()) return@withContext album
            val data = api.tracksGetRelease(id) as? JsonObject ?: return@withContext album
            return@withContext MonochromeConverter.tracksJsonToAlbum(data) ?: album
        }
        val id = MonochromeConverter.extractNumericId(album.id)
        if (id.isEmpty()) return@withContext album
        val data = MonochromeConverter.unwrapData(api.getAlbum(id)) as? JsonObject ?: return@withContext album
        MonochromeConverter.jsonToAlbum(data) ?: album
    }

    override suspend fun loadTracks(album: Album): Feed<Track> = withContext(Dispatchers.IO) {
        if (album.id.startsWith("mono:tracks-album:")) {
            val id = MonochromeConverter.extractRawId(album.id)
            if (id.isEmpty()) return@withContext emptyList<Track>().toFeed()
            val data = api.tracksGetRelease(id) as? JsonObject
            val releaseId = data?.get("releaseId")?.jsonPrimitive?.contentOrNull ?: id
            val title = data?.get("title")?.jsonPrimitive?.contentOrNull
            val artwork = data?.get("artwork")?.jsonPrimitive?.contentOrNull
            val releaseDate = data?.get("releaseDate")?.jsonPrimitive?.contentOrNull
            val tracks = (data?.get("tracks") as? JsonArray).orEmpty().mapNotNull { el ->
                (el as? JsonObject)?.let { MonochromeConverter.tracksJsonToTrack(it, releaseId, title, artwork, releaseDate) }
            }
            return@withContext tracks.toFeed()
        }
        val id = MonochromeConverter.extractNumericId(album.id)
        if (id.isEmpty()) return@withContext emptyList<Track>().toFeed()
        val data = MonochromeConverter.unwrapData(api.getAlbum(id)) as? JsonObject
        val items = (data?.get("items") as? JsonArray).orEmpty()
        val tracks = items.mapNotNull { (it as? JsonObject)?.let(MonochromeConverter::jsonToTrack) }
        tracks.toFeed()
    }

    override suspend fun loadFeed(album: Album): Feed<Shelf>? = null

    // --- ARTIST CLIENT ---

    override suspend fun loadArtist(artist: Artist): Artist = withContext(Dispatchers.IO) {
        val id = MonochromeConverter.extractNumericId(artist.id)
        if (id.isEmpty()) return@withContext artist
        val data = MonochromeConverter.unwrapData(api.getArtist(id)) as? JsonObject ?: return@withContext artist
        MonochromeConverter.jsonToArtist(data) ?: artist
    }

    override suspend fun loadFeed(artist: Artist): Feed<Shelf> = withContext(Dispatchers.IO) {
        val id = MonochromeConverter.extractNumericId(artist.id)
        if (id.isEmpty()) return@withContext emptyList<Shelf>().toFeed()
        val feedJson = runCatching { api.getArtistFeed(id) }.getOrElse { api.getArtist(id) }
        val tracks = MonochromeConverter.extractSearchItems(feedJson, "tracks")
            .mapNotNull(MonochromeConverter::jsonToTrack)
        val albums = MonochromeConverter.extractSearchItems(feedJson, "albums")
            .mapNotNull(MonochromeConverter::jsonToAlbum)

        val shelves = buildList {
            if (tracks.isNotEmpty()) {
                add(Shelf.Lists.Tracks("mono:artist:$id:tracks", ExtensionText.category("tracks"), tracks))
            }
            if (albums.isNotEmpty()) {
                add(Shelf.Lists.Items("mono:artist:$id:albums", ExtensionText.category("albums"), albums))
            }
        }
        shelves.toFeed()
    }

    // --- PLAYLIST CLIENT ---

    override suspend fun loadPlaylist(playlist: Playlist): Playlist = withContext(Dispatchers.IO) {
        val id = MonochromeConverter.extractRawId(playlist.id)
        if (id.isEmpty()) return@withContext playlist
        val data = MonochromeConverter.unwrapData(api.getPlaylist(id)) as? JsonObject ?: return@withContext playlist
        val plObj = (data["playlist"] as? JsonObject) ?: data
        MonochromeConverter.jsonToPlaylist(plObj) ?: playlist
    }

    override suspend fun loadTracks(playlist: Playlist): Feed<Track> = withContext(Dispatchers.IO) {
        val id = MonochromeConverter.extractRawId(playlist.id)
        if (id.isEmpty()) return@withContext emptyList<Track>().toFeed()
        val data = MonochromeConverter.unwrapData(api.getPlaylist(id)) as? JsonObject
        val items = (data?.get("items") as? JsonArray).orEmpty()
        val tracks = items.mapNotNull { (it as? JsonObject)?.let(MonochromeConverter::jsonToTrack) }
        tracks.toFeed()
    }

    override suspend fun loadFeed(playlist: Playlist): Feed<Shelf>? = null
}
