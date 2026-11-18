/*
 * Copyright (c) 2025 Auxio Project
 * DBCache.kt is part of Auxio.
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

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.oxycblt.musikr.cache.Audio
import org.oxycblt.musikr.cache.Cache
import org.oxycblt.musikr.cache.CacheResult
import org.oxycblt.musikr.cache.CachedFile
import org.oxycblt.musikr.cache.MutableCache
import org.oxycblt.musikr.fs.AddedMs
import org.oxycblt.musikr.fs.Components
import org.oxycblt.musikr.fs.File
import org.oxycblt.musikr.fs.Path
import org.oxycblt.musikr.metadata.Properties
import org.oxycblt.musikr.tag.parse.ParsedTags

/**
 * An immutable [Cache] backed by an internal Room database.
 *
 * Create an instance with [from].
 */
class DBCache private constructor(private val readDao: CacheReadDao) : Cache {
    private var mapping: Map<Uri, CachedFileData>? = null
    private val mappingLock = Mutex()

    override suspend fun read(file: File): CacheResult {
        val currentMapping = mappingLock.withLock {
            mapping ?: readDao.selectAllSongs().associateBy { it.uri }.also { mapping = it }
        }
        val dbSong = currentMapping[file.uri] ?: return CacheResult.Miss(file)
        if (dbSong.modifiedMs != file.modifiedMs) {
            return CacheResult.Stale(file, dbSong.addedMs)
        }
        return CacheResult.Hit(dbSong.toCachedFile(file))
    }

    override suspend fun readAll(resolvePath: (Uri, Components) -> Path?): List<CachedFile>? {
        val rows = readDao.selectAllSongs()
        // The database cannot change before the walk that follows, keep this copy for it.
        mappingLock.withLock { mapping = rows.associateBy { it.uri } }
        val songs = mutableListOf<CachedFile>()
        for (row in rows) {
            if (row.mimeType == null) {
                // Not a song, would be skipped by a complete load as well.
                continue
            }
            // Rows written before these details were stored make the list unusable until
            // the next complete load has filled them in.
            val components = Components.parseUnix(row.path ?: return null)
            val file =
                File(
                    uri = row.uri,
                    path = resolvePath(row.uri, components) ?: return null,
                    addedMs = UnresolvedAddedMs,
                    modifiedMs = row.modifiedMs,
                    mimeType = row.fsMimeType ?: return null,
                    size = row.size ?: return null,
                    parent = null,
                )
            songs.add(row.toCachedFile(file))
        }
        return songs
    }

    /**
     * Whether the row of [cachedFile], as read at the start of this load, lacks or has outdated
     * file details. Rows written during this load are complete and not checked.
     */
    internal suspend fun hasOutdatedDetails(cachedFile: CachedFile): Boolean {
        val row = mappingLock.withLock { mapping?.get(cachedFile.file.uri) } ?: return false
        val file = cachedFile.file
        return row.path != file.path.components.unixString ||
            row.size != file.size ||
            row.fsMimeType != file.mimeType
    }

    private fun CachedFileData.toCachedFile(file: File): CachedFile {
        val dbSong = this
        return CachedFile(
                file,
                dbSong.mimeType?.let {
                    Audio(
                        Properties(
                            dbSong.mimeType,
                            dbSong.durationMs!!,
                            dbSong.bitrateKbps!!,
                            dbSong.sampleRateHz!!,
                        ),
                        ParsedTags(
                            musicBrainzId = dbSong.musicBrainzId,
                            name = dbSong.name,
                            sortName = dbSong.sortName,
                            durationMs = dbSong.durationMs,
                            track = dbSong.track,
                            disc = dbSong.disc,
                            subtitle = dbSong.subtitle,
                            date = dbSong.date,
                            albumMusicBrainzId = dbSong.albumMusicBrainzId,
                            albumName = dbSong.albumName,
                            albumSortName = dbSong.albumSortName,
                            releaseTypes = dbSong.releaseTypes!!,
                            artistMusicBrainzIds = dbSong.artistMusicBrainzIds!!,
                            artistNames = dbSong.artistNames!!,
                            artistSortNames = dbSong.artistSortNames!!,
                            albumArtistMusicBrainzIds = dbSong.albumArtistMusicBrainzIds!!,
                            albumArtistNames = dbSong.albumArtistNames!!,
                            albumArtistSortNames = dbSong.albumArtistSortNames!!,
                            genreNames = dbSong.genreNames!!,
                            replayGainTrackAdjustment = dbSong.replayGainTrackAdjustment,
                            replayGainAlbumAdjustment = dbSong.replayGainAlbumAdjustment,
                        ),
                        coverId = dbSong.coverId,
                    )
                },
                addedMs = dbSong.addedMs,
            )
    }

    /**
     * Forget the in-memory copy of the database, so that the next load reads the songs written
     * during this one. Otherwise, as this instance lives as long as the app, every song added or
     * modified since the app started would be read from its file again at every reload.
     */
    internal suspend fun invalidate() {
        mappingLock.withLock { mapping = null }
    }

    companion object {
        /**
         * Create a new instance of [DBCache] from the given [context].
         *
         * This instance should be a singleton, since it implicitly holds a Room database. As a
         * result, you should only create EITHER a [DBCache] or a [MutableDBCache].
         *
         * @param context The context to use to create the Room database.
         * @return A new instance of [DBCache].
         */
        fun from(context: Context) = from(CacheDatabase.from(context))

        internal fun from(db: CacheDatabase) = DBCache(db.readDao())

        internal fun from(readDao: CacheReadDao) = DBCache(readDao)
    }
}

/**
 * A mutable [Cache] backed by an internal Room database.
 *
 * Create an instance with [from].
 */
class MutableDBCache
private constructor(private val inner: DBCache, private val writeDao: CacheWriteDao) :
    MutableCache {
    override suspend fun read(file: File) = inner.read(file)

    override suspend fun readAll(resolvePath: (Uri, Components) -> Path?) =
        inner.readAll(resolvePath)

    override suspend fun write(cachedFile: CachedFile) {
        writeDao.updateSong(cachedFile.toDbData())
    }

    override suspend fun writeAll(cachedFiles: List<CachedFile>) {
        for (chunk in cachedFiles.chunked(BATCH_SIZE)) {
            writeDao.updateSongs(chunk.map { it.toDbData() })
        }
    }

    override suspend fun cleanup(excluding: List<CachedFile>) {
        // Songs that came from the cache are not written back. Store the file details missing
        // from older rows (or changed without the file being modified) now, so that the next
        // start can show the library from the cache.
        writeAll(excluding.filter { inner.hasOutdatedDetails(it) })
        writeDao.deleteExcludingUris(excluding.mapTo(mutableSetOf()) { it.file.uri.toString() })
        // Cleanup ends a load: the next one must see what this one wrote.
        inner.invalidate()
    }

    companion object {
        /**
         * Create a new instance of [MutableDBCache] from the given [context].
         *
         * This instance should be a singleton, since it implicitly holds a Room database. As a
         * result, you should only create EITHER a [DBCache] or a [MutableDBCache].
         *
         * @param context The context to use to create the Room database.
         * @return A new instance of [MutableDBCache].
         */
        fun from(context: Context): MutableDBCache {
            val db = CacheDatabase.from(context)
            return MutableDBCache(DBCache.from(db), db.writeDao())
        }

        internal fun from(inner: DBCache, writeDao: CacheWriteDao) = MutableDBCache(inner, writeDao)

        private const val BATCH_SIZE = 500
    }
}

/** Cached songs already have their date added, it is never resolved from their [File]. */
private object UnresolvedAddedMs : AddedMs {
    override suspend fun resolve(): Long? = null
}

private fun CachedFile.toDbData() =
    CachedFileData(
        uri = file.uri,
        modifiedMs = file.modifiedMs,
        path = file.path.components.unixString,
        size = file.size,
        fsMimeType = file.mimeType,
        addedMs = addedMs,
        mimeType = audio?.properties?.mimeType,
        durationMs = audio?.properties?.durationMs,
        bitrateKbps = audio?.properties?.bitrateKbps,
        sampleRateHz = audio?.properties?.sampleRateHz,
        musicBrainzId = audio?.tags?.musicBrainzId,
        name = audio?.tags?.name,
        sortName = audio?.tags?.sortName,
        track = audio?.tags?.track,
        disc = audio?.tags?.disc,
        subtitle = audio?.tags?.subtitle,
        date = audio?.tags?.date,
        albumMusicBrainzId = audio?.tags?.albumMusicBrainzId,
        albumName = audio?.tags?.albumName,
        albumSortName = audio?.tags?.albumSortName,
        releaseTypes = audio?.tags?.releaseTypes,
        artistMusicBrainzIds = audio?.tags?.artistMusicBrainzIds,
        artistNames = audio?.tags?.artistNames,
        artistSortNames = audio?.tags?.artistSortNames,
        albumArtistMusicBrainzIds = audio?.tags?.albumArtistMusicBrainzIds,
        albumArtistNames = audio?.tags?.albumArtistNames,
        albumArtistSortNames = audio?.tags?.albumArtistSortNames,
        genreNames = audio?.tags?.genreNames,
        replayGainTrackAdjustment = audio?.tags?.replayGainTrackAdjustment,
        replayGainAlbumAdjustment = audio?.tags?.replayGainAlbumAdjustment,
        coverId = audio?.coverId,
    )
