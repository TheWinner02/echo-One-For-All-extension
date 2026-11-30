package dev.brahmkshatriya.echo.oneforall.providers.monochrome

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.util.Base64

class MonochromeConverterTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parsesSearchTracksAndIsrc() {
        val raw = """
            {
              "version": "2.7",
              "data": {
                "tracks": {
                  "items": [
                    {
                      "id": 22560694,
                      "title": "Instant Crush",
                      "version": "feat. Julian Casablancas",
                      "duration": 337,
                      "explicit": false,
                      "isrc": "USQX91300108",
                      "artist": { "id": 123, "name": "Daft Punk", "picture": "abcd-ef12" },
                      "album": { "id": 456, "title": "Random Access Memories", "cover": "1111-2222-3333", "releaseDate": "2013-05-17" }
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val items = MonochromeConverter.extractSearchItems(json.parseToJsonElement(raw), "tracks")
        assertEquals(1, items.size)
        val track = MonochromeConverter.jsonToTrack(items.first())
        assertNotNull(track)
        assertEquals("mono:track:22560694", track!!.id)
        assertEquals("Instant Crush (feat. Julian Casablancas)", track.title)
        assertEquals("USQX91300108", track.isrc)
        assertEquals(337_000L, track.duration)
        assertEquals("Daft Punk", track.artists.first().name)
        assertEquals("Random Access Memories", track.album?.title)
    }

    @Test
    fun extractsStreamUrlFromBtsManifest() {
        val manifestJson = """{"mimeType":"audio/flac","codecs":"flac","urls":["https://sp-ad-fa.audio.tidal.com/mediatracks/test.flac"]}"""
        val encoded = Base64.getEncoder().encodeToString(manifestJson.toByteArray(Charsets.UTF_8))
        val raw = """
            {
              "version": "2.7",
              "data": {
                "trackId": 22560694,
                "audioQuality": "LOSSLESS",
                "bitDepth": 16,
                "sampleRate": 44100,
                "manifestMimeType": "application/vnd.tidal.bts",
                "manifest": "$encoded"
              }
            }
        """.trimIndent()
        val info = MonochromeConverter.extractStreamInfo(json.parseToJsonElement(raw), "LOSSLESS")
        assertNotNull(info)
        assertEquals("https://sp-ad-fa.audio.tidal.com/mediatracks/test.flac", info!!.url)
        assertEquals("LOSSLESS", info.quality)
        assertEquals(16, info.bitDepth)
        assertEquals(44100, info.sampleRate)
    }
}
