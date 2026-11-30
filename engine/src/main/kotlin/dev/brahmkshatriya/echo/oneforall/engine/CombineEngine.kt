package dev.brahmkshatriya.echo.oneforall.engine

import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.clients.AlbumClient
import dev.brahmkshatriya.echo.common.clients.ArtistClient
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.FollowClient
import dev.brahmkshatriya.echo.common.clients.HideClient
import dev.brahmkshatriya.echo.common.clients.HomeFeedClient
import dev.brahmkshatriya.echo.common.clients.LibraryFeedClient
import dev.brahmkshatriya.echo.common.clients.LikeClient
import dev.brahmkshatriya.echo.common.clients.LyricsClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.PlaylistEditClient
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.clients.SaveClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.clients.ShareClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.providers.GlobalSettingsProvider
import dev.brahmkshatriya.echo.common.providers.MusicExtensionsProvider
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.SettingList
import dev.brahmkshatriya.echo.common.settings.SettingMultipleChoice
import dev.brahmkshatriya.echo.common.settings.SettingOnClick
import dev.brahmkshatriya.echo.common.settings.SettingSwitch
import dev.brahmkshatriya.echo.common.settings.SettingTextInput
import dev.brahmkshatriya.echo.common.settings.Settings
import dev.brahmkshatriya.echo.oneforall.engine.lyrics.ExternalLyricsRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

open class CombineEngine : ExtensionClient, MusicExtensionsProvider, GlobalSettingsProvider,
    HomeFeedClient, SearchFeedClient, TrackClient, LyricsClient,
    AlbumClient, ArtistClient, PlaylistClient, PlaylistEditClient,
    SaveClient, LikeClient, ShareClient, FollowClient, HideClient, RadioClient,
    LibraryFeedClient {

    companion object {
        const val COMBINE_ID = "one_for_all"
        const val KEY_METADATA_EXT = "metadata_extension"
        const val KEY_STREAM_EXT = "stream_extension"
        const val KEY_FIRST_AVAILABLE = "first_available"
        const val KEY_FILTER_HIDDEN = "filter_hidden_tracks"
        const val KEY_LYRICS_SOURCE = "lyrics_source"
        const val KEY_LYRICS_ENABLED = "lyrics_enabled_sources"
        const val KEY_LYRICS_PREFER_SYNCED = "lyrics_prefer_synced"
        const val KEY_LYRICS_SPICY_KEY = "lyrics_spicy_api_key"
        const val KEY_LYRICS_MXM_TOKEN = "lyrics_mxm_user_token"
        private const val KEY_HIDDEN_ITEMS = "combine_hidden_items"
        private const val PREFIX_HIDDEN_TITLE = "combine_hidden_title_"
        private const val PREFIX_HIDDEN_COVER = "combine_hidden_cover_"
        private const val MATCH_CACHE_TTL_MS = 10 * 60_000L
        private const val MATCH_CACHE_MAX_ENTRIES = 200
        private const val LYRICS_CACHE_MAX_ENTRIES = 100
        private val NO_ISRC_LOOKUP_PROVIDERS = setOf("youtube", "soundcloud", "qobuz", "spotify", "monochrome")
    }

    private data class CachedMatch(val track: Track?, val storedAtMs: Long)
    private val matchCache = java.util.Collections.synchronizedMap(
        object : java.util.LinkedHashMap<String, CachedMatch>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMatch>?): Boolean =
                size > MATCH_CACHE_MAX_ENTRIES
        }
    )

    private data class CachedLyrics(val items: List<Lyrics>, val storedAtMs: Long)
    private val lyricsCache = java.util.Collections.synchronizedMap(
        object : java.util.LinkedHashMap<String, CachedLyrics>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedLyrics>?): Boolean =
                size > LYRICS_CACHE_MAX_ENTRIES
        }
    )

    fun clearLyricsCache() = lyricsCache.clear()

    private var globalSettings: Settings? = null
    private val text = ExtensionStrings { globalSettings }

    override fun setGlobalSettings(globalSettings: Settings) { this.globalSettings = globalSettings }

    private lateinit var settings: Settings

    override fun setSettings(settings: Settings) {
        this.settings = settings
    }

    private fun getSettingString(key: String): String? {
        if (!::settings.isInitialized) return null
        return runCatching { settings.getString(key) }.getOrNull()
    }

    private fun getSettingBoolean(key: String): Boolean? {
        if (!::settings.isInitialized) return null
        return runCatching { settings.getBoolean(key) }.getOrNull()
    }

    private fun isFilterHiddenEnabled(): Boolean {
        if (!::settings.isInitialized) return true
        return runCatching { settings.getBoolean(KEY_FILTER_HIDDEN) }.getOrNull() ?: true
    }

    private fun getHiddenItems(): Set<String> {
        if (!::settings.isInitialized) return emptySet()
        return runCatching { settings.getStringSet(KEY_HIDDEN_ITEMS) }.getOrNull() ?: emptySet()
    }

    private fun setHiddenItem(itemId: String, shouldHide: Boolean, title: String? = null, coverUrl: String? = null) {
        if (!::settings.isInitialized) return
        val current = getHiddenItems().toMutableSet()
        val titleKey = "$PREFIX_HIDDEN_TITLE$itemId"
        val coverKey = "$PREFIX_HIDDEN_COVER$itemId"
        if (shouldHide) {
            current.add(itemId)
            if (!title.isNullOrBlank()) {
                runCatching { settings.putString(titleKey, title) }
            }
            if (!coverUrl.isNullOrBlank()) {
                runCatching { settings.putString(coverKey, coverUrl) }
            }
        } else {
            current.remove(itemId)
            runCatching { settings.putString(titleKey, null) }
            runCatching { settings.putString(coverKey, null) }
        }
        runCatching { settings.putStringSet(KEY_HIDDEN_ITEMS, current) }
    }

    private fun clearAllHiddenItems() {
        if (!::settings.isInitialized) return
        val current = getHiddenItems()
        for (id in current) {
            runCatching { settings.putString("$PREFIX_HIDDEN_TITLE$id", null) }
            runCatching { settings.putString("$PREFIX_HIDDEN_COVER$id", null) }
        }
        runCatching { settings.putStringSet(KEY_HIDDEN_ITEMS, emptySet()) }
    }

    private fun getHiddenItemsWithTitles(): List<Pair<String, String>> {
        val items = getHiddenItems()
        if (items.isEmpty()) return emptyList()
        return items.map { id ->
            val title = runCatching { settings.getString("$PREFIX_HIDDEN_TITLE$id") }.getOrNull()
            id to (title ?: id)
        }.sortedBy { it.second.lowercase() }
    }

    override suspend fun getSettingItems(): List<Setting> {
        val extensions = awaitExtensions()
        val extIds = extensions.map { it.id }
        val extNames = extensions.map { it.name }

        val altIds = listOf("none") + extIds
        val altNames = listOf(text.get("shared.none", "None")) + extNames

        val settingsList = mutableListOf<Setting>(
            SettingList(
                text.get("combine.metadata_title", "Metadata extension"),
                KEY_METADATA_EXT,
                text.get("combine.metadata_summary", "Extension used for search, feeds and album information."),
                extNames,
                extIds,
                0
            ),
            SettingSwitch(
                text.get("combine.first_title", "First available source"),
                KEY_FIRST_AVAILABLE,
                text.get("combine.first_summary", "Use only the highest-priority extension that finds the track."),
                false
            ),
            SettingList(
                text.get("combine.stream_title", "Preferred audio source"),
                KEY_STREAM_EXT,
                text.get("combine.stream_summary", "Primary extension used for audio playback."),
                extNames,
                extIds,
                0
            )
        )

        var lastKey = KEY_STREAM_EXT
        for (i in 0 until 6) {
            val value = getSettingString(lastKey)
            if (value != null && value != "none") {
                val currentKey = "${KEY_STREAM_EXT}_${i + 1}"
                settingsList.add(
                    SettingList(
                        text.get("combine.alternative_title", "Alternative audio source %1\$d", i + 2),
                        currentKey,
                        text.get("combine.alternative_summary", "Used when the preceding sources cannot find the track."),
                        altNames,
                        altIds,
                        0
                    )
                )
                lastKey = currentKey
            } else {
                break
            }
        }

        settingsList.add(
            SettingSwitch(
                text.get("combine.filter_title", "Filter hidden tracks"),
                KEY_FILTER_HIDDEN,
                text.get("combine.filter_summary", "Exclude hidden tracks from playlists, albums and radios."),
                true
            )
        )

        val hiddenCount = getHiddenItems().size
        settingsList.add(
            SettingOnClick(
                text.get("combine.manage_hidden_title", "Manage hidden tracks"),
                "manage_hidden_tracks",
                if (hiddenCount == 0) text.get("combine.hidden_none", "No hidden tracks • Tap to manage") else text.get("combine.hidden_count", "%1\$d hidden tracks • Tap to manage", hiddenCount)
            ) {}
        )

        return settingsList
    }

    // --- MusicExtensionsProvider ---

    override val requiredMusicExtensions: List<String> = emptyList()

    private val extensionsFlow = MutableStateFlow<List<MusicExtension>?>(null)

    override fun setMusicExtensions(extensions: List<MusicExtension>) {
        extensionsFlow.value = extensions.filter { it.id != COMBINE_ID && it.isEnabled }
    }

    private suspend fun awaitExtensions(): List<MusicExtension> {
        val current = extensionsFlow.value
        if (current != null) return current
        return withTimeoutOrNull(3000) {
            extensionsFlow.first { it != null }
        } ?: emptyList()
    }

    private suspend fun getMetadataExtension(): MusicExtension {
        return getSelectedExtension(KEY_METADATA_EXT)
    }

    private suspend fun getStreamExtensions(): List<MusicExtension> {
        val exts = awaitExtensions()
        if (exts.isEmpty()) return emptyList()
        val result = mutableListOf<MusicExtension>()

        fun findExt(id: String?): MusicExtension? {
            if (id.isNullOrEmpty() || id == "none") return null
            return exts.find {
                it.id == id ||
                it.id.removePrefix("oneforall.") == id ||
                it.id.removePrefix("oneforall.").equals(id, ignoreCase = true) ||
                it.name.equals(id, ignoreCase = true)
            }
        }

        // Legacy Migration
        val selectedSet = if (::settings.isInitialized) runCatching { settings.getStringSet(KEY_STREAM_EXT) }.getOrNull() else null
        if (!selectedSet.isNullOrEmpty()) {
            return exts.filter { it.id in selectedSet }
        }

        // Priority Chain: Preferred -> 2nd -> 3rd ...
        val preferredId = getSettingString(KEY_STREAM_EXT)
        val preferred = findExt(preferredId) ?: exts.firstOrNull()
        preferred?.let { result.add(it) }

        for (i in 1..6) {
            val id = getSettingString("${KEY_STREAM_EXT}_$i")
            findExt(id)?.let { result.add(it) }
        }

        val metaExt = runCatching { getMetadataExtension() }.getOrNull()
        if (metaExt != null && result.none { it.id == metaExt.id }) {
            result.add(metaExt)
        }

        for (ext in exts) {
            if (result.none { it.id == ext.id }) {
                result.add(ext)
            }
        }

        return result.distinctBy { it.id }
    }

    private suspend fun getSelectedExtension(key: String): MusicExtension {
        val exts = awaitExtensions()
        if (exts.isEmpty()) throw Exception(text.get("combine.no_extensions", "No music extensions installed."))
        val selectedValue = getSettingString(key)

        if (selectedValue == null) {
            val setValues = if (::settings.isInitialized) runCatching { settings.getStringSet(key) }.getOrNull() else null
            if (!setValues.isNullOrEmpty()) {
                val match = exts.find { it.id in setValues }
                if (match != null) return match
            }
            return exts.first()
        }

        val match = exts.find {
            it.id == selectedValue ||
            it.id.removePrefix("oneforall.") == selectedValue ||
            it.id.removePrefix("oneforall.").equals(selectedValue, ignoreCase = true) ||
            it.name.equals(selectedValue, ignoreCase = true)
        }
        if (match != null) return match

        val index = selectedValue.toIntOrNull()
        if (index != null && index in exts.indices) {
            return exts[index]
        }

        return exts.first()
    }

    @Suppress("UNCHECKED_CAST")
    private suspend inline fun <reified T> MusicExtension.client(): T {
        val inst = instance.value().getOrNull() ?: throw Exception(text.get("combine.init_failed", "Extension %1\$s could not be initialized.", name))
        return inst as? T ?: throw Exception(text.get("combine.unsupported", "Extension %1\$s does not support %2\$s.", name, T::class.simpleName.orEmpty()))
    }

    private suspend inline fun <reified T> MusicExtension.clientOrNull(): T? {
        return instance.value().getOrNull() as? T
    }

    override suspend fun loadHomeFeed(): Feed<Shelf> = getMetadataExtension().client<HomeFeedClient>().loadHomeFeed()

    override suspend fun loadLibraryFeed(): Feed<Shelf> {
        val client = getMetadataExtension().clientOrNull<LibraryFeedClient>()
            ?: throw Exception(text.get("combine.library_unsupported", "The selected metadata extension does not support the library."))
        return client.loadLibraryFeed()
    }

    override suspend fun loadSearchFeed(query: String): Feed<Shelf> = getMetadataExtension().client<SearchFeedClient>().loadSearchFeed(query)

    override suspend fun loadTrack(track: Track, isDownload: Boolean): Track {
        val metaExt = getMetadataExtension()
        val originalCatalog = track.extras[RememberedSource.CATALOG]
        check(originalCatalog == null || originalCatalog == metaExt.id) {
            text.get("combine.metadata_changed", "Metadata source changed. Reopen this song from the current catalogue.")
        }
        val metaClient = metaExt.client<TrackClient>()
        val metaTrack = try {
            metaClient.loadTrack(track, isDownload)
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: Throwable) {
            // A metadata error must not print credentials or full provider responses.
            track
        }

        val streamExts = getStreamExtensions()
        val remembered = RememberedSource.choice(track, metaExt.id)

        val allStreamables = coroutineScope {
            val matching = kotlinx.coroutines.sync.Semaphore(streamExts.size.coerceAtLeast(6))
            val deferreds = streamExts.mapIndexed { index, ext ->
                async { matching.withPermit { withTimeoutOrNull(7_000.milliseconds) {
                    val streamables = if (remembered?.provider == ext.id) {
                        // Resolve the exact stored recording. Never silently substitute a fuzzy match.
                        try {
                            val exact = if (ext.id == metaExt.id && metaTrack.id == remembered.track) metaTrack
                            else withTimeout(5_000.milliseconds) {
                                ext.client<TrackClient>().loadTrack(Track(remembered.track, metaTrack.title), isDownload)
                            }
                            if (exact.id != remembered.track) emptyList()
                            else exact.streamables.map { RememberedSource.tag(it, ext.id, exact.id) }
                        } catch (cancel: CancellationException) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            emptyList()
                        } catch (_: Exception) { emptyList() }
                    } else if (ext.id == metaExt.id) {
                        metaTrack.streamables.map { RememberedSource.tag(it, ext.id, metaTrack.id) }
                    } else {
                        try {
                            findTrackInStreamExtension(metaTrack, ext, isDownload)?.streamables ?: emptyList()
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (e: Throwable) {
                            // Continue with the other providers without logging sensitive provider responses.
                            emptyList()
                        }
                    }
                    streamables.map { s ->
                        val existingExtras = s.extras
                        val updatedExtras = if (existingExtras.containsKey("stream_ext_id")) existingExtras else existingExtras + mapOf("stream_ext_id" to ext.id)
                        val titleWithExt = if (s.title != null) {
                            if (s.title!!.startsWith(ext.name)) s.title
                            else "${ext.name} • ${s.title}"
                        } else {
                            if (s.quality > 1) "${ext.name} • ${s.quality} kbps"
                            else "${ext.name} (Auto)"
                        }
                        s.copy(title = titleWithExt, extras = updatedExtras) to index
                    }
                } ?: emptyList() } }
            }
            val results = deferreds.awaitAll().flatten()
            if (results.isEmpty()) {
                if (remembered?.provider == metaExt.id) emptyList()
                else metaTrack.streamables.map { RememberedSource.tag(it, metaExt.id, metaTrack.id) }
            } else {
                results.sortedWith(compareByDescending<Pair<Streamable, Int>> { it.first.quality }.thenBy { it.second })
                    .map { it.first }
                    .distinctBy { Triple(it.extras[RememberedSource.PROVIDER], it.extras[RememberedSource.TRACK], it.id) }
            }
        }

        return RememberedSource.metadata(metaTrack, track, metaExt.id).copy(streamables = allStreamables)
    }

    override suspend fun loadStreamableMedia(streamable: Streamable, isDownload: Boolean): Streamable.Media {
        val streamExtId = streamable.extras["stream_ext_id"]
        val exts = awaitExtensions()
        val ext = if (streamExtId != null) exts.find { it.id == streamExtId } else getMetadataExtension()
        return ext?.client<TrackClient>()?.loadStreamableMedia(streamable, isDownload)
            ?: throw Exception(text.get("combine.playback_unavailable", "Extension %1\$s is unavailable or does not support playback.", streamExtId ?: text.get("combine.metadata_title", "Metadata extension")))
    }

    override suspend fun loadFeed(track: Track): Feed<Shelf>? {
        val metaExt = runCatching { getMetadataExtension() }.getOrNull()
        val metaFeed = metaExt?.let { ext ->
            runCatching {
                withTimeoutOrNull(6_000) {
                    val feed = ext.clientOrNull<TrackClient>()?.loadFeed(track) ?: return@withTimeoutOrNull null
                    val shelves = loadFirstPage(feed.getPagedData(null).pagedData)
                    if (shelves.isNotEmpty()) shelves else null
                }
            }.getOrNull()
        }
        if (!metaFeed.isNullOrEmpty()) {
            return metaFeed.toFeed()
        }

        val candidates = getStreamExtensions().filter { it.id != metaExt?.id }
        for (ext in candidates) {
            val matched = findTrackInStreamExtension(track, ext, isDownload = false) ?: continue
            val shelves = runCatching {
                withTimeoutOrNull(6_000) {
                    val feed = ext.clientOrNull<TrackClient>()?.loadFeed(matched) ?: return@withTimeoutOrNull null
                    loadFirstPage(feed.getPagedData(null).pagedData).takeIf { it.isNotEmpty() }
                }
            }.getOrNull()
            if (!shelves.isNullOrEmpty()) {
                return shelves.toFeed()
            }
        }
        return null
    }

    /** Settings for the dedicated Lyrics section (exposed by OneForAllExtension). */
    suspend fun getLyricsSettingItems(): List<Setting> {
        val internalLyrics = awaitExtensions().filter { it.clientOrNull<LyricsClient>() != null }
        val externalLyrics = ExternalLyricsRegistry.all

        val sourceTitles = listOf("Auto (Metadata first)") +
            externalLyrics.map { it.displayName } +
            internalLyrics.map { it.name }
        val sourceValues = listOf("auto") +
            externalLyrics.map { it.id } +
            internalLyrics.map { it.id.removePrefix("oneforall.") }

        val fallbackTitles = externalLyrics.map { it.displayName } + internalLyrics.map { it.name }
        val fallbackValues = externalLyrics.map { it.id } + internalLyrics.map { it.id.removePrefix("oneforall.") }
        val defaultEnabledIds = setOf("lrclib", "bini", "musixmatch", "netease", "genius", "deezer", "youtube_music")
        val defaultIndices = fallbackValues.mapIndexedNotNull { idx, id ->
            if (id in defaultEnabledIds) idx else null
        }.toSet()

        return listOf(
            SettingList(
                text.get("combine.lyrics_source_title", "Preferred lyrics source"),
                KEY_LYRICS_SOURCE,
                text.get("combine.lyrics_source_summary", "Primary source queried for song lyrics before fallback."),
                sourceTitles,
                sourceValues,
                0
            ),
            SettingMultipleChoice(
                text.get("combine.lyrics_enabled_title", "Enabled fallback sources"),
                KEY_LYRICS_ENABLED,
                text.get("combine.lyrics_enabled_summary", "Sources queried in parallel when the preferred source has no lyrics."),
                fallbackTitles,
                fallbackValues,
                defaultIndices
            ),
            SettingSwitch(
                text.get("combine.lyrics_synced_title", "Prefer synced lyrics"),
                KEY_LYRICS_PREFER_SYNCED,
                text.get("combine.lyrics_synced_summary", "Prioritize time-synced lyrics over plain text across enabled sources."),
                true
            ),
            SettingTextInput(
                text.get("combine.lyrics_spicy_key_title", "Spicy Lyrics API Key"),
                KEY_LYRICS_SPICY_KEY,
                text.get("combine.lyrics_spicy_key_summary", "Optional key if required by api.spicylyrics.org."),
                ""
            ),
            SettingTextInput(
                text.get("combine.lyrics_mxm_token_title", "Musixmatch User Token"),
                KEY_LYRICS_MXM_TOKEN,
                text.get("combine.lyrics_mxm_token_summary", "Optional custom token (leave blank to use automatic anonymous token)."),
                ""
            )
        )
    }

    // --- LyricsClient ---

    override suspend fun loadLyrics(lyrics: Lyrics): Lyrics {
        val extId = lyrics.extras["lyrics_ext_id"] ?: return lyrics
        val ext = awaitExtensions().find { it.id == extId } ?: return lyrics
        return runCatching { ext.clientOrNull<LyricsClient>()?.loadLyrics(lyrics) }.getOrNull() ?: lyrics
    }

    override suspend fun searchTrackLyrics(clientId: String, track: Track): Feed<Lyrics> = PagedData.Single {
        val cacheKey = "${track.id}|${track.title}|${track.artists.firstOrNull()?.name.orEmpty()}"
        lyricsCache[cacheKey]?.takeIf { System.currentTimeMillis() - it.storedAtMs <= MATCH_CACHE_TTL_MS }?.let {
            return@Single it.items
        }

        val preferred = getSettingString(KEY_LYRICS_SOURCE)?.takeIf { it.isNotBlank() } ?: "auto"
        val preferSynced = getSettingBoolean(KEY_LYRICS_PREFER_SYNCED) ?: true
        val allExts = awaitExtensions()
        val metaExt = runCatching { getMetadataExtension() }.getOrNull()

        suspend fun queryInternal(ext: MusicExtension, useDirectTrack: Boolean): List<Lyrics> {
            val target = if (useDirectTrack) track else (findTrackInStreamExtension(track, ext, isDownload = false) ?: return emptyList())
            return fetchLyricsFromExtension(ext, clientId, target)
        }

        suspend fun queryExternal(sourceId: String): List<Lyrics> {
            val src = ExternalLyricsRegistry.find(sourceId) ?: return emptyList()
            return runCatching {
                withTimeoutOrNull(4_500) { src.fetch(track, if (::settings.isInitialized) settings else null) }
            }.getOrNull().orEmpty()
        }

        val internalLyricsExts = allExts.filter { it.clientOrNull<LyricsClient>() != null }
        fun findInternalExt(id: String): MusicExtension? = internalLyricsExts.find {
            it.id == id || it.id.removePrefix("oneforall.") == id
        }

        val triedIds = mutableSetOf<String>()
        val collected = mutableListOf<Lyrics>()

        // 1. Try preferred source first
        if (preferred != "auto") {
            triedIds += preferred
            val extSource = ExternalLyricsRegistry.find(preferred)
            if (extSource != null) {
                collected += queryExternal(preferred)
            } else {
                findInternalExt(preferred)?.let { ext ->
                    collected += queryInternal(ext, useDirectTrack = (ext.id == metaExt?.id))
                }
            }
            if (collected.isNotEmpty() && (!preferSynced || collected.any { it.lyrics is Lyrics.Timed })) {
                lyricsCache[cacheKey] = CachedLyrics(collected, System.currentTimeMillis())
                return@Single collected
            }
        } else if (metaExt != null && metaExt.clientOrNull<LyricsClient>() != null) {
            val shortMetaId = metaExt.id.removePrefix("oneforall.")
            triedIds += shortMetaId
            triedIds += metaExt.id
            collected += queryInternal(metaExt, useDirectTrack = true)
            if (collected.isNotEmpty() && (!preferSynced || collected.any { it.lyrics is Lyrics.Timed })) {
                lyricsCache[cacheKey] = CachedLyrics(collected, System.currentTimeMillis())
                return@Single collected
            }
        }

        // 2. Fallback across enabled sources in parallel
        val enabledSet = if (::settings.isInitialized) {
            runCatching { settings.getStringSet(KEY_LYRICS_ENABLED) }.getOrNull()
        } else null
        val activeFallbackIds = enabledSet ?: setOf("lrclib", "bini", "musixmatch", "netease", "genius", "deezer", "youtube_music")

        val fallbackTasks = activeFallbackIds.filter { it !in triedIds }
        if (fallbackTasks.isNotEmpty()) {
            val fallbackResults = coroutineScope {
                fallbackTasks.map { srcId ->
                    async {
                        if (ExternalLyricsRegistry.find(srcId) != null) {
                            queryExternal(srcId)
                        } else {
                            findInternalExt(srcId)?.let { ext ->
                                queryInternal(ext, useDirectTrack = (ext.id == metaExt?.id))
                            }.orEmpty()
                        }
                    }
                }.awaitAll().flatten()
            }
            collected += fallbackResults
        }

        val finalResults = if (preferSynced) {
            collected.sortedByDescending { it.lyrics is Lyrics.Timed }
        } else {
            collected
        }.distinctBy { "${it.subtitle}:${it.title}" }

        if (finalResults.isNotEmpty()) {
            lyricsCache[cacheKey] = CachedLyrics(finalResults, System.currentTimeMillis())
        }
        finalResults
    }.toFeed()

    private suspend fun fetchLyricsFromExtension(
        ext: MusicExtension,
        clientId: String,
        track: Track
    ): List<Lyrics> {
        val lyricsClient = ext.clientOrNull<LyricsClient>() ?: return emptyList()
        return runCatching {
            withTimeoutOrNull(6_000) {
                val feed = lyricsClient.searchTrackLyrics(clientId, track)
                loadFirstPage(feed.getPagedData(null).pagedData).map { item ->
                    item.copy(extras = item.extras + ("lyrics_ext_id" to ext.id))
                }
            }
        }.getOrNull().orEmpty()
    }

    private suspend fun findTrackInStreamExtension(metaTrack: Track, streamExt: MusicExtension, isDownload: Boolean): Track? {
        val cacheKey = if (!isDownload && metaTrack.id.isNotBlank()) "${streamExt.id}:${metaTrack.id}" else null
        if (cacheKey != null) {
            val cached = matchCache[cacheKey]
            if (cached != null && System.currentTimeMillis() - cached.storedAtMs <= MATCH_CACHE_TTL_MS) {
                return cached.track
            }
        }
        val resolved = resolveTrackInStreamExtension(metaTrack, streamExt, isDownload)
        if (cacheKey != null) {
            matchCache[cacheKey] = CachedMatch(resolved, System.currentTimeMillis())
        }
        return resolved
    }

    private suspend fun resolveTrackInStreamExtension(metaTrack: Track, streamExt: MusicExtension, isDownload: Boolean): Track? { return try {
        val searchClient = streamExt.clientOrNull<SearchFeedClient>() ?: return null
        val trackClient = streamExt.clientOrNull<TrackClient>() ?: return null

        val isrc = metaTrack.isrc?.trim().orEmpty()
        val artistName = metaTrack.artists.firstOrNull()?.name ?: ""
        val query = "${metaTrack.title} $artistName".trim()
        if (query.isEmpty() && isrc.isEmpty()) return null

        val supportsIsrcLookup = NO_ISRC_LOOKUP_PROVIDERS.none { streamExt.id.contains(it, ignoreCase = true) }

        // 1. Direct ISRC lookup via TrackClient only on providers that support it
        if (isrc.isNotEmpty() && supportsIsrcLookup) {
            val direct = try {
                withTimeoutOrNull(4_000) {
                    trackClient.loadTrack(Track(id = "", title = metaTrack.title, isrc = isrc), isDownload)
                }
            } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }

            if (direct != null && direct.id.isNotBlank() && direct.streamables.isNotEmpty()) {
                val cleanId = direct.id
                return direct.copy(streamables = direct.streamables.map { s ->
                    val existingExtras = s.extras
                    val updatedExtras = if (existingExtras.containsKey("stream_ext_id")) existingExtras else existingExtras + mapOf("stream_ext_id" to streamExt.id)
                    RememberedSource.tag(s.copy(extras = updatedExtras), streamExt.id, cleanId)
                })
            }
        }

        suspend fun searchCandidates(searchQuery: String): List<Track> {
            val feed = try {
                withTimeoutOrNull(4_500) {
                    searchClient.loadSearchFeed(searchQuery)
                } ?: return emptyList()
            } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { return emptyList() }

            val trackTabs = setOf("song", "songs", "track", "tracks", "single", "singles")
            val targetTab = feed.tabs.find { it.id.lowercase(java.util.Locale.ROOT) in trackTabs }
                ?: feed.tabs.find { tab ->
                    val tabTitle = tab.title.lowercase(java.util.Locale.ROOT)
                    tabTitle.contains("song") || tabTitle.contains("track") || tabTitle.contains("single")
                } ?: feed.tabs.firstOrNull()

            val shelves = try {
                loadFirstPage(feed.getPagedData(targetTab).pagedData)
            } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {
                emptyList()
            }

            val candidates = mutableListOf<Track>()
            for (shelf in shelves) {
                when (shelf) {
                    is Shelf.Item -> {
                        (shelf.media as? Track)?.let { candidates.add(it) }
                    }
                    is Shelf.Lists.Tracks -> candidates.addAll(shelf.list)
                    is Shelf.Lists.Items -> candidates.addAll(shelf.list.mapNotNull { it as? Track })
                    else -> {}
                }
            }
            return candidates
        }

        var scoredCandidates = emptyList<Pair<Track, Double>>()
        if (isrc.isNotEmpty() && supportsIsrcLookup) {
            val isrcCandidates = searchCandidates("isrc:$isrc").ifEmpty { searchCandidates(isrc) }
            scoredCandidates = isrcCandidates.mapNotNull { candidate ->
                val score = scoreMatch(metaTrack, candidate)
                if (score > 30.0) candidate to score else null
            }.sortedByDescending { it.second }
        }

        if (scoredCandidates.isEmpty() && query.isNotEmpty()) {
            val queryCandidates = searchCandidates(query)
            scoredCandidates = queryCandidates.mapNotNull { candidate ->
                val score = scoreMatch(metaTrack, candidate)
                if (score > 30.0) candidate to score else null
            }.sortedByDescending { it.second }
        }

        for ((candidate, _) in scoredCandidates) {
            if (candidate.id.isBlank()) continue
            val loaded = try {
                withTimeoutOrNull(4_500) {
                    trackClient.loadTrack(candidate, isDownload)
                }
            } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }

            if (loaded != null && loaded.id.isNotBlank() && loaded.streamables.isNotEmpty()) {
                return loaded.copy(streamables = loaded.streamables.map { s ->
                    val existingExtras = s.extras
                    val updatedExtras = if (existingExtras.containsKey("stream_ext_id")) existingExtras else existingExtras + mapOf("stream_ext_id" to streamExt.id)
                    RememberedSource.tag(s.copy(extras = updatedExtras), streamExt.id, loaded.id)
                })
            }
        }
        null
    } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {
        null
    }

    }

    private fun scoreMatch(target: Track, candidate: Track): Double {
        if (!target.isrc.isNullOrBlank() && !candidate.isrc.isNullOrBlank() && target.isrc.equals(candidate.isrc, ignoreCase = true)) {
            return 1000.0
        }

        val targetRawTitle = target.title.lowercase().trim()
        val candidateRawTitle = candidate.title.lowercase().trim()

        val targetClean = cleanTitle(target.title)
        val candidateClean = cleanTitle(candidate.title)

        if (targetClean.isEmpty() || candidateClean.isEmpty()) return 0.0

        val versionModifiers = listOf(
            "remix", "live", "acoustic", "instrumental", "karaoke",
            "cover", "slowed", "reverb", "speed up", "sped up", "nightcore",
            "radio edit", "extended", "club mix", "dub", "tribute", "parody"
        )

        val targetModifiers = versionModifiers.filter { targetRawTitle.contains(it) }
        val candidateModifiers = versionModifiers.filter { candidateRawTitle.contains(it) }

        val extraModifiersInCandidate = candidateModifiers.filter { !targetModifiers.contains(it) }
        if (extraModifiersInCandidate.isNotEmpty()) {
            return 0.0
        }

        val missingModifiersInCandidate = targetModifiers.filter { !candidateModifiers.contains(it) }
        if (missingModifiersInCandidate.isNotEmpty()) {
            return 10.0
        }

        var score = 0.0

        if (targetRawTitle == candidateRawTitle) {
            score += 80.0
        } else if (targetClean == candidateClean) {
            score += 60.0
        } else if (candidateClean.startsWith(targetClean) || targetClean.startsWith(candidateClean)) {
            score += 40.0
        } else if (candidateClean.contains(targetClean) || targetClean.contains(candidateClean)) {
            score += 30.0
        } else {
            val targetWords = targetClean.split(" ").filter { it.length > 1 }.toSet()
            val candidateWords = candidateClean.split(" ").filter { it.length > 1 }.toSet()
            val commonWords = targetWords.intersect(candidateWords)
            if (commonWords.isEmpty()) return 0.0
            val overlapRatio = (commonWords.size.toDouble() * 2) / (targetWords.size + candidateWords.size)
            if (overlapRatio < 0.5) return 0.0
            score += (overlapRatio * 35.0)
        }

        val targetArtistClean = cleanTitle(target.artists.firstOrNull()?.name ?: "")
        val candidateArtistsClean = candidate.artists.map { cleanTitle(it.name) }

        if (targetArtistClean.isNotEmpty()) {
            val directArtistMatch = candidateArtistsClean.any { it.contains(targetArtistClean) || targetArtistClean.contains(it) }
            val inCandidateTitle = candidateClean.contains(targetArtistClean)
            if (directArtistMatch) {
                score += 30.0
            } else if (inCandidateTitle) {
                score += 20.0
            } else {
                val targetArtistWords = targetArtistClean.split(" ").filter { it.length > 2 }
                val anyWordMatch = targetArtistWords.any { word -> candidateArtistsClean.any { it.contains(word) } || candidateClean.contains(word) }
                if (anyWordMatch) {
                    score += 15.0
                } else {
                    return 0.0
                }
            }
        }

        val targetDuration = target.duration
        val candidateDuration = candidate.duration
        if (targetDuration != null && targetDuration > 0 && candidateDuration != null && candidateDuration > 0) {
            val diffSec = kotlin.math.abs(targetDuration - candidateDuration) / 1000
            when {
                diffSec <= 3 -> score += 25.0
                diffSec <= 7 -> score += 15.0
                diffSec <= 15 -> score += 5.0
                diffSec > 45 -> score -= 40.0
            }
        }

        return score
    }

    private fun cleanTitle(title: String): String {
        return title.lowercase()
            .replace(Regex("\\(.*\\)|\\[.*\\]"), "")
            .replace(Regex("[^a-z0-9\\s]"), "")
            .trim()
    }

    private suspend fun <T : Any> loadFirstPage(pagedData: PagedData<T>): List<T> = try { pagedData.loadPage(null).data } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { emptyList() }

    private fun Feed<Track>.filterHidden(): Feed<Track> {
        return Feed(tabs) { tab ->
            val originalData = getPagedData(tab)
            if (!isFilterHiddenEnabled()) return@Feed originalData

            val hidden = getHiddenItems()
            val meta = runCatching { getMetadataExtension() }.getOrNull()
            val hideClient = meta?.clientOrNull<HideClient>()

            val isHiddenTrack: suspend (Track) -> Boolean = { track ->
                if (hideClient != null) {
                    runCatching { hideClient.isItemHidden(track) }.getOrDefault(false)
                } else {
                    track.id in hidden
                }
            }

            val filteredPaged = originalData.pagedData.map { result ->
                val list = result.getOrDefault(emptyList())
                list.filter { track -> !isHiddenTrack(track) }
            }

            val origButtons = originalData.buttons
            val filteredCustom = origButtons?.customTrackList?.filter { track ->
                !isHiddenTrack(track)
            }
            val buttons = if (origButtons != null && origButtons.customTrackList != null) {
                origButtons.copy(customTrackList = filteredCustom)
            } else {
                origButtons
            }

            Feed.Data(filteredPaged, buttons, originalData.background)
        }
    }

    override suspend fun loadAlbum(album: Album): Album = getMetadataExtension().client<AlbumClient>().loadAlbum(album)
    override suspend fun loadTracks(album: Album): Feed<Track>? = getMetadataExtension().clientOrNull<AlbumClient>()?.loadTracks(album)?.filterHidden()
    override suspend fun loadFeed(album: Album): Feed<Shelf>? = getMetadataExtension().clientOrNull<AlbumClient>()?.loadFeed(album)
    override suspend fun loadArtist(artist: Artist): Artist = getMetadataExtension().client<ArtistClient>().loadArtist(artist)
    override suspend fun loadFeed(artist: Artist): Feed<Shelf> = getMetadataExtension().client<ArtistClient>().loadFeed(artist)
    override suspend fun loadPlaylist(playlist: Playlist): Playlist = getMetadataExtension().client<PlaylistClient>().loadPlaylist(playlist)
    override suspend fun loadTracks(playlist: Playlist): Feed<Track> = getMetadataExtension().client<PlaylistClient>().loadTracks(playlist).filterHidden()
    override suspend fun loadFeed(playlist: Playlist): Feed<Shelf>? = getMetadataExtension().clientOrNull<PlaylistClient>()?.loadFeed(playlist)
    override suspend fun listEditablePlaylists(track: Track?): List<Pair<Playlist, Boolean>> = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.listEditablePlaylists(track) ?: emptyList()
    override suspend fun createPlaylist(title: String, description: String?): Playlist = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.createPlaylist(title, description) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun addTracksToPlaylist(playlist: Playlist, tracks: List<Track>, index: Int, new: List<Track>) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.addTracksToPlaylist(playlist, tracks, index, new) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun removeTracksFromPlaylist(playlist: Playlist, tracks: List<Track>, indexes: List<Int>) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.removeTracksFromPlaylist(playlist, tracks, indexes) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun moveTrackInPlaylist(playlist: Playlist, tracks: List<Track>, fromIndex: Int, toIndex: Int) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.moveTrackInPlaylist(playlist, tracks, fromIndex, toIndex) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun editPlaylistMetadata(playlist: Playlist, title: String, description: String?) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.editPlaylistMetadata(playlist, title, description) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun deletePlaylist(playlist: Playlist) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.deletePlaylist(playlist) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun isItemSaved(item: EchoMediaItem): Boolean = getMetadataExtension().clientOrNull<SaveClient>()?.isItemSaved(item) ?: false
    override suspend fun saveToLibrary(item: EchoMediaItem, shouldSave: Boolean) = getMetadataExtension().clientOrNull<SaveClient>()?.saveToLibrary(item, shouldSave) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun isItemLiked(item: EchoMediaItem): Boolean = getMetadataExtension().clientOrNull<LikeClient>()?.isItemLiked(item) ?: false
    override suspend fun likeItem(item: EchoMediaItem, shouldLike: Boolean) = getMetadataExtension().clientOrNull<LikeClient>()?.likeItem(item, shouldLike) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun onShare(item: EchoMediaItem): String = getMetadataExtension().clientOrNull<ShareClient>()?.onShare(item) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun isFollowing(item: EchoMediaItem): Boolean = getMetadataExtension().clientOrNull<FollowClient>()?.isFollowing(item) ?: false
    override suspend fun followItem(item: EchoMediaItem, shouldFollow: Boolean) = getMetadataExtension().clientOrNull<FollowClient>()?.followItem(item, shouldFollow) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun getFollowersCount(item: EchoMediaItem): Long? = getMetadataExtension().clientOrNull<FollowClient>()?.getFollowersCount(item)
    override suspend fun isItemHidden(item: EchoMediaItem): Boolean {
        val meta = runCatching { getMetadataExtension() }.getOrNull()
        val hideClient = meta?.clientOrNull<HideClient>()
        if (hideClient != null) {
            return runCatching { hideClient.isItemHidden(item) }.getOrDefault(false)
        }
        return item.id in getHiddenItems()
    }

    override suspend fun hideItem(item: EchoMediaItem, shouldHide: Boolean) {
        val meta = runCatching { getMetadataExtension() }.getOrNull()
        val hideClient = meta?.clientOrNull<HideClient>()
        if (hideClient != null) {
            hideClient.hideItem(item, shouldHide)
        } else {
            val title = if (item is Track && item.artists.isNotEmpty()) {
                "${item.title} - ${item.artists.joinToString { it.name }}"
            } else {
                item.title
            }
            val coverUrl = when (val c = (item as? Track)?.cover ?: (item as? Track)?.album?.cover ?: item.cover) {
                is dev.brahmkshatriya.echo.common.models.ImageHolder.NetworkRequestImageHolder -> c.request.url
                is dev.brahmkshatriya.echo.common.models.ImageHolder.ResourceUriImageHolder -> c.uri
                else -> null
            }
            setHiddenItem(item.id, shouldHide, title, coverUrl)
        }
    }

    override suspend fun radio(item: EchoMediaItem, context: EchoMediaItem?): Radio = getMetadataExtension().clientOrNull<RadioClient>()?.radio(item, context) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun loadRadio(radio: Radio): Radio = getMetadataExtension().clientOrNull<RadioClient>()?.loadRadio(radio) ?: throw Exception(text.get("combine.not_supported", "Not supported."))
    override suspend fun loadTracks(radio: Radio): Feed<Track> = (getMetadataExtension().clientOrNull<RadioClient>()?.loadTracks(radio) ?: throw Exception(text.get("combine.not_supported", "Not supported."))).filterHidden()
}
