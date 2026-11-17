/*
 * Copyright (c) 2026 Auxio Project
 * SongFileDeleter.kt is part of Auxio.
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

package org.oxycblt.auxio.music

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.FileNotFoundException
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.oxycblt.musikr.Song
import timber.log.Timber as L

/**
 * Deletes the audio file of a [Song] from storage.
 *
 * Deletion goes through the Storage Access Framework, using the persisted read/write grant taken
 * on the music folders chosen in Settings › Music › Music sources. In "File picker" mode the song
 * URI is already a document URI under such a folder. In "System" mode the song URI is a MediaStore
 * URI, which cannot delete files on removable storage on Android 9, so the file is located under a
 * granted music folder instead.
 */
class SongFileDeleter
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val musicSettings: MusicSettings,
) {
    sealed interface Result {
        /** The file was deleted. */
        data object Deleted : Result

        /** The file did not exist anymore. */
        data object AlreadyGone : Result

        /** No music folder with write access contains the file. */
        data object NoAccess : Result

        /** The deletion failed for another reason. */
        data class Failed(val reason: String?) : Result
    }

    suspend fun delete(song: Song): Result =
        withContext(Dispatchers.IO) {
            val documentUri = findDocumentUri(song)
            if (documentUri == null) {
                L.w("No writable document URI for ${song.uri}")
                return@withContext Result.NoAccess
            }
            L.d("Deleting $documentUri")
            try {
                if (DocumentsContract.deleteDocument(context.contentResolver, documentUri)) {
                    Result.Deleted
                } else {
                    Result.Failed(null)
                }
            } catch (e: FileNotFoundException) {
                L.w("File already gone: $e")
                Result.AlreadyGone
            } catch (e: SecurityException) {
                L.e("No permission to delete $documentUri: $e")
                Result.NoAccess
            } catch (e: Exception) {
                L.e("Unable to delete $documentUri: $e")
                Result.Failed(e.message)
            }
        }

    private fun findDocumentUri(song: Song): Uri? {
        if (DocumentsContract.isDocumentUri(context, song.uri)) {
            return song.uri
        }
        // MediaStore URI: find the music folder that contains the file.
        val path = song.path
        for (location in musicSettings.safQuery.source) {
            if (!DocumentsContract.isTreeUri(location.uri)) continue
            if (location.path.volume != path.volume) continue
            if (!location.path.components.contains(path.components)) continue
            val relative = location.path.components.containing(path.components).unixString
            if (relative.isEmpty()) continue
            val treeId = DocumentsContract.getTreeDocumentId(location.uri)
            val documentId = if (treeId.endsWith(':')) treeId + relative else "$treeId/$relative"
            return DocumentsContract.buildDocumentUriUsingTree(location.uri, documentId)
        }
        return null
    }
}
