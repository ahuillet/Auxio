/*
 * Copyright (c) 2024 Auxio Project
 * Musikr.kt is part of Auxio.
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
 
package org.oxycblt.musikr

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.oxycblt.musikr.covers.CoverResult
import org.oxycblt.musikr.pipeline.EvaluateStep
import org.oxycblt.musikr.pipeline.ExploreStep
import org.oxycblt.musikr.pipeline.Explored
import org.oxycblt.musikr.pipeline.ExtractStep
import org.oxycblt.musikr.pipeline.Extracted
import org.oxycblt.musikr.pipeline.RawPlaylist
import org.oxycblt.musikr.pipeline.RawSong
import org.oxycblt.musikr.util.merge
import org.oxycblt.musikr.util.tryAsyncWith

/**
 * A highly opinionated, multi-threaded device music library.
 *
 * Use this to load music with [run].
 *
 * Note the following:
 * 1. Musikr's API surface is intended to be primarily "stateless", with side-effects mostly
 *    contained within [Storage]. It's your job to manage long-term state.
 * 2. There are no "defaults" in Musikr. You should think carefully about the parameters you are
 *    specifying and know consider they are desirable or not.
 * 3. Musikr is currently not extendable, so if you're embedding this elsewhere you should be ready
 *    to fork and modify the source code.
 */
interface Musikr {
    /**
     * Start loading music using the given config and the configuration provided earlier.
     *
     * @param onProgress Optional callback to receive progress on the current status of the music
     *   pipeline. Warning: These events will be rapid-fire.
     * @return A handle to the newly created library alongside further cleanup.
     */
    suspend fun run(onProgress: suspend (IndexingProgress) -> Unit = {}): LibraryResult

    /**
     * Build the library from the cache alone, without walking the music folders or reading any
     * song file, as the last complete [run] left it. It is meant to be shown while [run] checks
     * the files, and is the same library as [run] gives when no file has changed.
     *
     * Nothing is written: no cache entry nor cover is added or removed.
     *
     * @return The library, or null if the cache cannot rebuild the whole library (old cache rows,
     *   unsupported file system, volume not mounted, empty cache).
     */
    suspend fun loadCached(): MutableLibrary?

    companion object {
        /**
         * Create a new instance from the given configuration.
         *
         * @param context The context to use for loading resources.
         * @param config Side-effect laden storage for use within the music loader **and** when
         *   mutating [MutableLibrary]. You should take responsibility for managing their long-term
         *   state.
         * @param interpretation The configuration to use for interpreting certain vague tags. This
         *   should be configured by the user, if possible.
         */
        fun new(context: Context, config: Config): Musikr =
            MusikrImpl(
                config,
                ExploreStep.from(context, config),
                ExtractStep.from(context, config),
                EvaluateStep.new(context, config, config.interpretation),
            )
    }
}

/** Simple library handle returned by [Musikr.run]. */
interface LibraryResult {
    val library: MutableLibrary

    /**
     * Clean up expired resources. This should be done as soon as possible after music loading to
     * reduce storage use.
     *
     * This may have unexpected results if previous [Library]s are in circulation across your app,
     * so use it once you've fully updated your state.
     */
    suspend fun cleanup()
}

/** Music loading progress as reported by the music pipeline. */
sealed interface IndexingProgress {
    /**
     * Currently indexing and extracting tags from device music.
     *
     * @param explored The amount of music currently found from the given [Query].
     * @param loaded The amount of music that has had metadata extracted and parsed.
     */
    data class Songs(val loaded: Int, val explored: Int) : IndexingProgress

    /**
     * Currently creating the music graph alongside I/O finalization.
     *
     * There is no way to measure progress on these events.
     */
    data object Indeterminate : IndexingProgress
}

private class MusikrImpl(
    private val config: Config,
    private val exploreStep: ExploreStep,
    private val extractStep: ExtractStep,
    private val evaluateStep: EvaluateStep,
) : Musikr {
    override suspend fun run(onProgress: suspend (IndexingProgress) -> Unit) = coroutineScope {
        onProgress(IndexingProgress.Songs(0, 0))
        var explored = 0
        var loaded = 0
        val exploredChannel = Channel<Explored>(Channel.UNLIMITED)
        val exploredTask = exploreStep.explore(this, exploredChannel)
        val trackedExploredChannel = Channel<Explored>(Channel.UNLIMITED)
        val trackedExploredTask =
            tryAsyncWith(trackedExploredChannel, Dispatchers.Main) {
                for (item in exploredChannel) {
                    explored++
                    onProgress(IndexingProgress.Songs(loaded, explored))
                    trackedExploredChannel.send(item)
                }
            }
        val extractedChannel = Channel<Extracted>(Channel.UNLIMITED)
        val extractedTask = extractStep.extract(this, trackedExploredChannel, extractedChannel)
        val trackedExtractedChannel = Channel<Extracted>(Channel.UNLIMITED)
        val trackedExtractedTask =
            tryAsyncWith(trackedExtractedChannel, Dispatchers.Main) {
                for (item in extractedChannel) {
                    loaded++
                    onProgress(IndexingProgress.Songs(loaded, explored))
                    trackedExtractedChannel.send(item)
                }
                onProgress(IndexingProgress.Indeterminate)
            }
        val library = evaluateStep.evaluate(trackedExtractedChannel)
        merge(exploredTask, extractedTask, trackedExploredTask, trackedExtractedTask).await()
        LibraryResultImpl(config, library)
    }

    override suspend fun loadCached(): MutableLibrary? =
        withContext(Dispatchers.IO) {
            val storage = config.storage
            var volumeUnknown = false
            val all =
                storage.cache.readAll { uri, components ->
                    config.fs.resolveCachedPath(uri, components).also { if (it == null) volumeUnknown = true }
                }
            val cached = all?.filter { it.audio != null }
            if (cached.isNullOrEmpty()) {
                // Why the library waits for the complete load (read on the car without ADB)
                android.util.Log.i(
                    "Musikr",
                    "Cached library unusable: " +
                        when {
                            volumeUnknown -> "music folder's volume not known (USB stick not mounted yet?)"
                            all == null -> "cache rows without their file details yet (first load after the update?)"
                            else -> "cache empty"
                        },
                )
                return@withContext null
            }
            // Same covers as a complete load gives, each checked once. A cover that cannot be
            // found now is left out instead of reading its song again: the complete load that
            // follows will deal with it.
            val covers =
                cached
                    .mapNotNullTo(mutableSetOf()) { it.audio?.coverId }
                    .map { id -> async { id to storage.covers.obtain(id) } }
                    .awaitAll()
                    .toMap()
            val songs = Channel<Extracted>(Channel.UNLIMITED)
            for (cachedFile in cached) {
                val audio = requireNotNull(cachedFile.audio)
                val cover =
                    when (val result = audio.coverId?.let { covers[it] }) {
                        is CoverResult.Hit -> result.cover
                        else -> null
                    }
                songs.send(
                    RawSong(cachedFile.file, audio.properties, audio.tags, cover, cachedFile.addedMs)
                )
            }
            for (playlist in storage.storedPlaylists.read()) {
                songs.send(RawPlaylist(playlist))
            }
            songs.close()
            evaluateStep.evaluate(songs)
        }
}

private class LibraryResultImpl(private val config: Config, override val library: MutableLibrary) :
    LibraryResult {
    override suspend fun cleanup() {
        config.storage.covers.cleanup(library.songs.mapNotNull { it.cover })
    }
}
