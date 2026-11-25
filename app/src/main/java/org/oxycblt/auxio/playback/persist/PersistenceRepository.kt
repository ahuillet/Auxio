/*
 * Copyright (c) 2023 Auxio Project
 * PersistenceRepository.kt is part of Auxio.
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
 
package org.oxycblt.auxio.playback.persist

import androidx.room.withTransaction
import javax.inject.Inject
import org.oxycblt.auxio.music.MusicRepository
import org.oxycblt.auxio.playback.state.PlaybackStateManager
import org.oxycblt.musikr.Music
import org.oxycblt.musikr.MusicParent
import timber.log.Timber as L

/**
 * Manages the persisted playback state in a structured manner.
 *
 * @author Alexander Capehart (OxygenCobalt)
 */
interface PersistenceRepository {
    /** Read the previously persisted [PlaybackStateManager.SavedState]. */
    suspend fun readState(): PlaybackStateManager.SavedState?

    /**
     * Persist a new [PlaybackStateManager.SavedState].
     *
     * @param state The [PlaybackStateManager.SavedState] to persist.
     */
    suspend fun saveState(state: PlaybackStateManager.SavedState?): Boolean

    /**
     * Update only the position of the persisted state, a single small write, if that state is for
     * the given song.
     *
     * @return true if the position was written, false if no state is persisted for that song.
     */
    suspend fun savePosition(songUid: Music.UID, positionMs: Long): Boolean
}

class PersistenceRepositoryImpl
@Inject
constructor(
    private val database: PersistenceDatabase,
    private val playbackStateDao: PlaybackStateDao,
    private val queueDao: QueueDao,
    private val musicRepository: MusicRepository,
) : PersistenceRepository {

    override suspend fun readState(): PlaybackStateManager.SavedState? {
        val library = musicRepository.library?.takeIf { !it.empty() } ?: return null
        val playbackState: PlaybackState
        val heapItems: List<QueueHeapItem>
        val mappingItems: List<QueueShuffledMappingItem>
        try {
            playbackState = playbackStateDao.getState() ?: return null
            heapItems = queueDao.getHeap()
            mappingItems = queueDao.getShuffledMapping()
        } catch (e: Exception) {
            L.e("Unable read playback state")
            L.e(e.stackTraceToString())
            return null
        }

        val heap = heapItems.map { library.findSong(it.uid) }
        val shuffledMapping = mappingItems.map { it.index }
        val parent = playbackState.parentUid?.let { musicRepository.find(it) as? MusicParent }

        return PlaybackStateManager.SavedState(
            positionMs = playbackState.positionMs,
            repeatMode = playbackState.repeatMode,
            parent = parent,
            heap = heap,
            shuffledMapping = shuffledMapping,
            index = playbackState.index,
            songUid = playbackState.songUid,
        )
    }

    override suspend fun saveState(state: PlaybackStateManager.SavedState?): Boolean {
        // Transform saved state into raw state, which can then be written to the database.
        val playbackState =
            state?.let {
                PlaybackState(
                    id = 0,
                    index = it.index,
                    positionMs = it.positionMs,
                    repeatMode = it.repeatMode,
                    songUid = it.songUid,
                    parentUid = it.parent?.uid,
                )
            }

        // Convert the remaining queue information do their database-specific counterparts.
        val heap =
            state?.heap?.mapIndexed { i, song -> QueueHeapItem(i, requireNotNull(song).uid) }
                ?: emptyList()

        val shuffledMapping =
            state?.shuffledMapping?.mapIndexed { i, index -> QueueShuffledMappingItem(i, index) }
                ?: emptyList()

        // One transaction: a save cut short (cancelled by a newer save, or the head unit powered
        // off) leaves the previous state intact instead of an empty or partial one. It also keeps
        // saves running at the same time from mixing their rows.
        try {
            database.withTransaction {
                playbackStateDao.nukeState()
                queueDao.nukeHeap()
                queueDao.nukeShuffledMapping()
                if (playbackState != null) {
                    playbackStateDao.insertState(playbackState)
                    queueDao.insertHeap(heap)
                    queueDao.insertShuffledMapping(shuffledMapping)
                }
            }
        } catch (e: Exception) {
            L.e("Unable to write new state")
            L.e(e.stackTraceToString())
            return false
        }

        L.d("Successfully wrote new state")
        return true
    }

    override suspend fun savePosition(songUid: Music.UID, positionMs: Long): Boolean {
        return try {
            playbackStateDao.updatePosition(songUid, positionMs) > 0
        } catch (e: Exception) {
            L.e("Unable to write position")
            L.e(e.stackTraceToString())
            false
        }
    }
}
