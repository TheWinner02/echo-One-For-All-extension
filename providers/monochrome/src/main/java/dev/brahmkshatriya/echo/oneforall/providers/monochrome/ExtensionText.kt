package dev.brahmkshatriya.echo.oneforall.providers.monochrome

import dev.brahmkshatriya.echo.common.settings.Settings
import java.util.Locale

/** UI strings supplied by Echo; older hosts retain the English fallback. */
internal object ExtensionText {
    @Volatile var settings: Settings? = null

    fun locale(): Locale = runCatching {
        settings?.getString("echo.l10n.locale")?.let(Locale::forLanguageTag)
    }.getOrNull() ?: Locale.getDefault()

    fun get(key: String, fallback: String, vararg arguments: Any): String {
        val translated = runCatching { settings?.getString("echo.l10n.$key") }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
        if (arguments.isEmpty()) return translated
        return try { String.format(locale(), translated, *arguments) }
        catch (_: java.util.IllegalFormatException) { String.format(locale(), fallback, *arguments) }
    }

    fun category(id: String): String = when (id.lowercase(Locale.ROOT)) {
        "all" -> get("providers.all_a52ace", "All")
        "track", "tracks" -> get("providers.tracks_889801", "Tracks")
        "album", "albums" -> get("providers.albums_57bca6", "Albums")
        "artist", "artists" -> get("providers.artists_94e3e8", "Artists")
        "playlist", "playlists" -> get("providers.playlists_dcd0a4", "Playlists")
        else -> id.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(locale()) }
    }
}
