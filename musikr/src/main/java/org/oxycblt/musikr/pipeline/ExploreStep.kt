/*
 * Copyright (c) 2024 Auxio Project
 * ExploreStep.kt is part of Auxio.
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
 
package org.oxycblt.musikr.pipeline

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import org.oxycblt.musikr.Config
import org.oxycblt.musikr.Storage
import org.oxycblt.musikr.cache.CacheResult
import org.oxycblt.musikr.cache.CachedFile
import org.oxycblt.musikr.covers.Cover
import org.oxycblt.musikr.covers.CoverResult
import org.oxycblt.musikr.fs.FS
import org.oxycblt.musikr.fs.File
import org.oxycblt.musikr.playlist.m3u.M3U
import org.oxycblt.musikr.util.mapParallel
import org.oxycblt.musikr.util.merge
import org.oxycblt.musikr.util.tryAsyncWith

internal interface ExploreStep {
    suspend fun explore(scope: CoroutineScope, explored: Channel<Explored>): Deferred<Result<Unit>>

    companion object {
        fun from(context: Context, config: Config): ExploreStep =
            ExploreStepImpl(config.fs, config.storage)
    }
}

private class ExploreStepImpl(private val fs: FS, private val storage: Storage) : ExploreStep {
    override suspend fun explore(
        scope: CoroutineScope,
        explored: Channel<Explored>,
    ): Deferred<Result<Unit>> {
        val startMs = System.currentTimeMillis()
        val stats = Stats()
        // All the songs of an album usually share one cover. Checking a folder cover
        // (cover.jpg) opens it through the content provider, which is slow on a USB stick, so
        // each cover is checked once per load instead of once per song.
        val obtainedCovers = ConcurrentHashMap<String, CoverResult<out Cover>>()
        suspend fun obtainCover(id: String): CoverResult<out Cover> =
            obtainedCovers[id]
                ?: storage.covers.obtain(id).also { result -> obtainedCovers[id] = result }
        val files = Channel<File>(Channel.UNLIMITED)
        val filesTask = fs.explore(files)

        val classified = Channel<Classified>(Channel.UNLIMITED)
        val classifiedTask =
            scope.mapParallel(PARALLELISM, files, classified, Dispatchers.IO) { file ->
                stats.files.incrementAndGet()
                if (
                    file.mimeType == M3U.MIME_TYPE ||
                        (!file.mimeType.startsWith("audio/") &&
                            file.mimeType != "application/ogg" &&
                            file.mimeType != "application/x-ogg" &&
                            file.mimeType != "application/octet-stream")
                ) {
                    return@mapParallel Finalized(NotAudio)
                }
                when (val cacheResult = storage.cache.read(file)) {
                    is CacheResult.Hit -> {
                        stats.hits.incrementAndGet()
                        NeedsHydration(cacheResult.file)
                    }
                    is CacheResult.Stale -> {
                        stats.stale.incrementAndGet()
                        Finalized(NewSong(cacheResult.file))
                    }
                    is CacheResult.Miss -> {
                        stats.misses.incrementAndGet()
                        Finalized(NewSong(cacheResult.file))
                    }
                }
            }

        val finalized = Channel<Finalized>(Channel.UNLIMITED)
        val exploredTask =
            scope.mapParallel(PARALLELISM, classified, finalized, Dispatchers.IO) { item ->
                when (item) {
                    is Finalized -> item
                    is NeedsHydration -> {
                        val audio = item.cachedFile.audio ?: return@mapParallel Finalized(NotAudio)
                        val coverId =
                            when (val result = audio.coverId?.let { id -> obtainCover(id) }) {
                                is CoverResult.Hit -> result.cover
                                is CoverResult.Miss -> {
                                    // The cached tags are fine, but the song is read again from
                                    // the file to find its cover.
                                    stats.coverMisses.incrementAndGet()
                                    return@mapParallel Finalized(NewSong(item.cachedFile.file))
                                }
                                null -> null
                            }

                        Finalized(
                            RawSong(
                                item.cachedFile.file,
                                audio.properties,
                                audio.tags,
                                coverId,
                                item.cachedFile.addedMs,
                            )
                        )
                    }
                }
            }
        val playlists = Channel<Explored>(Channel.UNLIMITED)
        val playlistsTask =
            scope.tryAsyncWith(playlists, Dispatchers.IO) {
                for (playlist in storage.storedPlaylists.read()) {
                    val rawPlaylist = RawPlaylist(playlist)
                    it.send(rawPlaylist)
                }
            }

        val mergeTask =
            scope.tryAsyncWith(explored, Dispatchers.Main) {
                for (item in finalized) {
                    it.send(item.explored)
                }
                // Always logged, release builds included: this tells whether a slow start comes
                // from walking the folders or from songs being read again.
                Log.i(
                    TAG,
                    "Explored ${stats.files} files in ${System.currentTimeMillis() - startMs} ms: " +
                        "${stats.hits} cached, ${stats.stale} modified, ${stats.misses} new, " +
                        "${stats.coverMisses} cached without their cover",
                )
                for (playlist in playlists) {
                    it.send(playlist)
                }
            }

        return scope.merge(filesTask, classifiedTask, exploredTask, playlistsTask, mergeTask)
    }

    private sealed interface Classified

    private data class NeedsHydration(val cachedFile: CachedFile) : Classified

    private data class Finalized(val explored: Explored) : Classified

    private class Stats {
        val files = AtomicInteger()
        val hits = AtomicInteger()
        val stale = AtomicInteger()
        val misses = AtomicInteger()
        val coverMisses = AtomicInteger()
    }

    private companion object {
        const val PARALLELISM = 8
        const val TAG = "Musikr"
    }
}
