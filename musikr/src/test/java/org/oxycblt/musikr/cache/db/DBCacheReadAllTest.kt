/*
 * Copyright (c) 2026 Auxio Project
 * DBCacheReadAllTest.kt is part of Auxio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.oxycblt.musikr.cache.db

import android.net.Uri
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.oxycblt.musikr.cache.CachedFile
import org.oxycblt.musikr.fs.Components
import org.oxycblt.musikr.fs.File
import org.oxycblt.musikr.fs.Path
import org.oxycblt.musikr.fs.Volume

class DBCacheReadAllTest {
    private val volume = Volume.ThirdParty(mockk(relaxed = true))
    private val resolvePath = { _: Uri, components: Components -> Path(volume, components) }

    @Test
    fun readAll_completeRows_rebuildsFiles() = runTest {
        val uri = mockk<Uri>(relaxed = true)
        val cache = cacheOf(song(uri, path = "Music/Album/01.mp3"))

        val files = cache.readAll(resolvePath)

        assertNotNull(files)
        assertEquals(1, files!!.size)
        val file = files[0].file
        assertEquals(uri, file.uri)
        assertEquals(Path(volume, Components.parseUnix("Music/Album/01.mp3")), file.path)
        assertEquals(SIZE, file.size)
        assertEquals(FS_MIME_TYPE, file.mimeType)
        assertEquals(MODIFIED_MS, file.modifiedMs)
        assertEquals(ADDED_MS, files[0].addedMs)
        assertEquals("Title", files[0].audio?.tags?.name)
    }

    @Test
    fun readAll_rowWithoutPath_isUnusable() = runTest {
        val cache =
            cacheOf(
                song(mockk(relaxed = true), path = "Music/01.mp3"),
                song(mockk(relaxed = true), path = null),
            )

        assertNull(cache.readAll(resolvePath))
    }

    @Test
    fun readAll_unresolvablePath_isUnusable() = runTest {
        val cache = cacheOf(song(mockk(relaxed = true), path = "Music/01.mp3"))

        assertNull(cache.readAll { _, _ -> null })
    }

    @Test
    fun readAll_rowsThatAreNotSongs_areSkipped() = runTest {
        val cache =
            cacheOf(
                song(mockk(relaxed = true), path = "Music/01.mp3"),
                song(mockk(relaxed = true), path = null).copy(mimeType = null),
            )

        assertEquals(1, cache.readAll(resolvePath)?.size)
    }

    @Test
    fun hasOutdatedDetails_comparesWithTheRowsReadAtStart() = runTest {
        val uri = mockk<Uri>(relaxed = true)
        val oldUri = mockk<Uri>(relaxed = true)
        val newUri = mockk<Uri>(relaxed = true)
        val cache =
            cacheOf(song(uri, path = "Music/01.mp3"), song(oldUri, path = null))
        cache.readAll { _, _ -> null }

        assertFalse(cache.hasOutdatedDetails(cachedFile(uri, "Music/01.mp3")))
        assertTrue(cache.hasOutdatedDetails(cachedFile(uri, "Music/Moved/01.mp3")))
        assertTrue(cache.hasOutdatedDetails(cachedFile(oldUri, "Music/02.mp3")))
        assertFalse(cache.hasOutdatedDetails(cachedFile(newUri, "Music/03.mp3")))
    }

    private fun cacheOf(vararg rows: CachedFileData): DBCache {
        val readDao = mockk<CacheReadDao>()
        coEvery { readDao.selectAllSongs() } returns rows.toList()
        return DBCache.from(readDao)
    }

    private fun cachedFile(uri: Uri, path: String) =
        CachedFile(
            File(
                uri = uri,
                path = Path(volume, Components.parseUnix(path)),
                addedMs = mockk(relaxed = true),
                modifiedMs = MODIFIED_MS,
                mimeType = FS_MIME_TYPE,
                size = SIZE,
                parent = null,
            ),
            audio = null,
            addedMs = ADDED_MS,
        )

    private fun song(uri: Uri, path: String?) =
        CachedFileData(
            uri = uri,
            modifiedMs = MODIFIED_MS,
            path = path,
            size = SIZE,
            fsMimeType = FS_MIME_TYPE,
            addedMs = ADDED_MS,
            mimeType = "audio/mpeg",
            durationMs = 1000,
            bitrateKbps = 320,
            sampleRateHz = 44100,
            musicBrainzId = null,
            name = "Title",
            sortName = null,
            track = 1,
            disc = null,
            subtitle = null,
            date = null,
            albumMusicBrainzId = null,
            albumName = "Album",
            albumSortName = null,
            releaseTypes = listOf(),
            artistMusicBrainzIds = listOf(),
            artistNames = listOf("Artist"),
            artistSortNames = listOf(),
            albumArtistMusicBrainzIds = listOf(),
            albumArtistNames = listOf(),
            albumArtistSortNames = listOf(),
            genreNames = listOf(),
            replayGainTrackAdjustment = null,
            replayGainAlbumAdjustment = null,
            coverId = null,
        )

    private companion object {
        const val MODIFIED_MS = 1_700_000_000_000L
        const val ADDED_MS = 1_600_000_000_000L
        const val SIZE = 4_000_000L
        const val FS_MIME_TYPE = "audio/mpeg"
    }
}
