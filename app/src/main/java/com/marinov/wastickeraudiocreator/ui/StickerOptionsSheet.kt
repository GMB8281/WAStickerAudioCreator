package com.marinov.wastickeraudiocreator.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.marinov.wastickeraudiocreator.R
import com.marinov.wastickeraudiocreator.stickers.MediaUtils
import com.marinov.wastickeraudiocreator.stickers.PackRepository

/** Bottom sheet replacing the old "sticker options" alert dialog. */
class StickerOptionsSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onStickerAction(stickerId: String, action: String)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.sheet_sticker_options, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val id = arguments?.getString(ARG_ID).orEmpty()
        val ctx = requireContext()
        PackRepository.init(ctx)

        val sticker = PackRepository.all()
            .flatMap { it.stickers }
            .find { it.id == id }

        val preview = view.findViewById<ImageView>(R.id.iv_preview)
        val subtitle = view.findViewById<TextView>(R.id.tv_subtitle)

        if (sticker == null) {
            dismissAllowingStateLoss()
            return
        }

        val thumb = MediaUtils.decodeThumb(PackRepository.mediaFile(sticker.webpFile), 192)
        if (thumb != null) preview.setImageBitmap(thumb)
        else preview.setImageResource(R.drawable.ic_sticker_packs)

        subtitle.setText(
            when {
                sticker.hasAudio && sticker.animated -> R.string.sticker_kind_animated_audio
                sticker.hasAudio -> R.string.sticker_kind_audio
                sticker.animated -> R.string.sticker_kind_animated
                else -> R.string.sticker_kind_static
            }
        )

        view.findViewById<MaterialButton>(R.id.btn_favorite).setOnClickListener {
            (activity as? Listener)?.onStickerAction(id, ACTION_FAVORITE)
            dismissAllowingStateLoss()
        }
        view.findViewById<MaterialButton>(R.id.btn_remove_sticker).setOnClickListener {
            (activity as? Listener)?.onStickerAction(id, ACTION_REMOVE)
            dismissAllowingStateLoss()
        }
        view.findViewById<MaterialButton>(R.id.btn_cancel).setOnClickListener {
            dismissAllowingStateLoss()
        }
    }

    companion object {
        const val TAG = "sticker_options"
        const val ACTION_FAVORITE = "favorite"
        const val ACTION_REMOVE = "remove"
        private const val ARG_ID = "sticker_id"

        fun newInstance(stickerId: String): StickerOptionsSheet =
            StickerOptionsSheet().apply {
                arguments = Bundle().apply { putString(ARG_ID, stickerId) }
            }
    }
}