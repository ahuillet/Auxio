/*
 * Copyright (c) 2026 Auxio Project
 * DeleteSongFileDialog.kt is part of Auxio.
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

package org.oxycblt.auxio.music.decision

import android.os.Bundle
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.activityViewModels
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import org.oxycblt.auxio.R
import org.oxycblt.auxio.databinding.DialogDeletePlaylistBinding
import org.oxycblt.auxio.music.MusicRepository
import org.oxycblt.auxio.music.MusicViewModel
import org.oxycblt.auxio.music.resolve
import org.oxycblt.auxio.ui.ViewBindingMaterialDialogFragment
import org.oxycblt.musikr.Song
import timber.log.Timber as L

/**
 * A [ViewBindingMaterialDialogFragment] that asks the user to confirm the deletion of the audio
 * file of a [Song], showing its title and file path.
 */
@AndroidEntryPoint
class DeleteSongFileDialog : ViewBindingMaterialDialogFragment<DialogDeletePlaylistBinding>() {
    private val musicModel: MusicViewModel by activityViewModels()
    private val args: DeleteSongFileDialogArgs by navArgs()
    @Inject lateinit var musicRepository: MusicRepository
    private var song: Song? = null

    override fun onConfigDialog(builder: AlertDialog.Builder) {
        builder
            .setTitle(R.string.lbl_confirm_delete_file)
            .setPositiveButton(R.string.lbl_delete) { _, _ ->
                song?.let { musicModel.deleteSongFile(it) }
            }
            .setNegativeButton(R.string.lbl_cancel, null)
    }

    override fun onCreateBinding(inflater: LayoutInflater) =
        DialogDeletePlaylistBinding.inflate(inflater)

    override fun onBindingCreated(
        binding: DialogDeletePlaylistBinding,
        savedInstanceState: Bundle?,
    ) {
        super.onBindingCreated(binding, savedInstanceState)
        val song = musicRepository.library?.findSong(args.songUid)
        if (song == null) {
            L.d("No song to delete, navigating away")
            findNavController().navigateUp()
            return
        }
        this.song = song
        val context = requireContext()
        binding.deletionInfo.text =
            getString(
                R.string.fmt_delete_file_info,
                song.name.resolve(context),
                song.path.resolve(context),
            )
    }
}
