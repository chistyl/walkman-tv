package com.walkman.tv.source

import com.walkman.tv.data.model.SourceID
import com.walkman.tv.data.model.Track
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class OtherSourceFinderTest {

    @Test
    fun searchesOnlyEnabledAlternativePlatforms() = runBlocking {
        val requested = mutableListOf<SourceID>()
        val searcher = object : MusicSearcher {
            override suspend fun search(source: SourceID, keyword: String, page: Int): List<Track> {
                requested += source
                return listOf(track(source))
            }
        }

        val original = track(SourceID.KG)
        val allowed = setOf(SourceID.KW, SourceID.WY)
        val matches = OtherSourceFinder(searcher).findMatches(
            track = original,
            allowedSources = allowed,
        )

        assertEquals(setOf(SourceID.KW, SourceID.WY), requested.toSet())
        assertEquals(2, requested.size)
        assertEquals(setOf(SourceID.KW, SourceID.WY), matches.map { it.source }.toSet())
        assertEquals(original.id, original.id)
    }

    private fun track(source: SourceID) = Track(
        id = Track.makeID(source, "song-1"),
        name = "測試歌曲",
        singer = "測試歌手",
        source = source,
        songmid = "song-1",
        duration = 210,
    )
}
