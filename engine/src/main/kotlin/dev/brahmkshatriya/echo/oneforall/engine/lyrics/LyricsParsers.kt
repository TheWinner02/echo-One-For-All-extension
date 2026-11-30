package dev.brahmkshatriya.echo.oneforall.engine.lyrics

import dev.brahmkshatriya.echo.common.models.Lyrics

/** Shared parsers for LRC, TTML, and HTML lyric payloads. */
internal object LyricsParsers {
    private val LRC_LINE_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?](.*)""")
    private val TTML_P_REGEX = Regex("""<p\b([^>]*)>(.*?)</p>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TTML_BEGIN_REGEX = Regex("""\bbegin="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val TTML_END_REGEX = Regex("""\bend="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val TAG_REGEX = Regex("""<[^>]+>""")
    private val FEAT_REGEX = Regex("""\s*[\(\[]\s*(?:feat|ft|featuring|with|prod)\.?\b[^\)\]]*[\)\]]""", RegexOption.IGNORE_CASE)
    private val REMASTER_REGEX = Regex("""\s*-\s*(?:remaster(?:ed)?|live|acoustic|mono|stereo|radio edit|deluxe).*$""", RegexOption.IGNORE_CASE)

    fun cleanTitle(title: String): String = title
        .replace(FEAT_REGEX, "")
        .replace(REMASTER_REGEX, "")
        .trim()
        .ifEmpty { title.trim() }

    /** Parses standard `[mm:ss.xx]` LRC text into [Lyrics.Timed]. */
    fun parseLrc(raw: String?): Lyrics.Timed? {
        if (raw.isNullOrBlank()) return null
        val entries = mutableListOf<Pair<Long, String>>()
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val matches = LRC_LINE_REGEX.findAll(trimmed).toList()
            if (matches.isEmpty()) continue
            val text = matches.last().groupValues[4].trim()
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: continue
                val sec = m.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = m.groupValues[3]
                val ms = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val startMs = min * 60_000L + sec * 1_000L + ms
                entries.add(startMs to text)
            }
        }
        if (entries.isEmpty()) return null
        val sorted = entries.sortedBy { it.first }
        val items = sorted.mapIndexed { idx, (start, text) ->
            val nextStart = sorted.getOrNull(idx + 1)?.first ?: (start + 4_000L)
            val end = maxOf(start, nextStart)
            Lyrics.Item(text = text, startTime = start, endTime = end)
        }
        return Lyrics.Timed(items)
    }

    /** Parses Apple/Unison TTML `<p begin="..." end="...">` XML into [Lyrics.Timed]. */
    fun parseTtml(raw: String?): Lyrics.Timed? {
        if (raw.isNullOrBlank() || !raw.contains("<p", ignoreCase = true)) return null
        val items = mutableListOf<Lyrics.Item>()
        for (m in TTML_P_REGEX.findAll(raw)) {
            val attrs = m.groupValues[1]
            val beginRaw = TTML_BEGIN_REGEX.find(attrs)?.groupValues?.get(1) ?: continue
            val start = parseTimestampMs(beginRaw) ?: continue
            val end = TTML_END_REGEX.find(attrs)?.groupValues?.get(1)?.let(::parseTimestampMs) ?: (start + 4_000L)
            val text = decodeHtml(TAG_REGEX.replace(m.groupValues[2], " ")).replace(Regex("""\s+"""), " ").trim()
            if (text.isNotEmpty()) {
                items.add(Lyrics.Item(text = text, startTime = start, endTime = maxOf(start, end)))
            }
        }
        return if (items.isNotEmpty()) Lyrics.Timed(items) else null
    }

    private fun parseTimestampMs(raw: String): Long? {
        val clean = raw.trim().removeSuffix("s")
        if (':' !in clean) {
            return clean.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        }
        val parts = clean.split(':')
        return when (parts.size) {
            2 -> {
                val m = parts[0].toLongOrNull() ?: return null
                val s = parts[1].toDoubleOrNull() ?: return null
                m * 60_000L + (s * 1000.0).toLong()
            }
            3 -> {
                val h = parts[0].toLongOrNull() ?: return null
                val m = parts[1].toLongOrNull() ?: return null
                val s = parts[2].toDoubleOrNull() ?: return null
                h * 3_600_000L + m * 60_000L + (s * 1000.0).toLong()
            }
            else -> null
        }
    }

    fun decodeHtml(input: String): String = input
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")

    fun htmlBlockToText(html: String): String = decodeHtml(
        html.replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</p>|</div>""", RegexOption.IGNORE_CASE), "\n")
            .replace(TAG_REGEX, "")
    ).lines().joinToString("\n") { it.trimEnd() }.trim()
}
