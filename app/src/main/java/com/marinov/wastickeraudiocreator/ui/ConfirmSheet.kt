package com.marinov.wastickeraudiocreator.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.marinov.wastickeraudiocreator.R

/**
 * Generic destructive-action confirmation as a bottom sheet.
 * The listener is the parent fragment when shown from one, otherwise the activity.
 */
class ConfirmSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onConfirm(action: String)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.sheet_confirm, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val action = arguments?.getString(ARG_ACTION).orEmpty()
        val destructive = arguments?.getBoolean(ARG_DESTRUCTIVE, true) ?: true

        view.findViewById<TextView>(R.id.tv_title).text = arguments?.getString(ARG_TITLE).orEmpty()
        view.findViewById<TextView>(R.id.tv_message).text = arguments?.getString(ARG_MESSAGE).orEmpty()

        val icon = view.findViewById<ImageView>(R.id.iv_icon)
        val confirm = view.findViewById<MaterialButton>(R.id.btn_confirm)
        confirm.text = arguments?.getString(ARG_CONFIRM).orEmpty()

        if (destructive) {
            val error = MaterialColors.getColor(view, androidx.appcompat.R.attr.colorError)
            val onError = MaterialColors.getColor(view, com.google.android.material.R.attr.colorOnError)
            icon.setImageResource(R.drawable.ic_warning)
            icon.imageTintList = ColorStateList.valueOf(error)
            confirm.backgroundTintList = ColorStateList.valueOf(error)
            confirm.setTextColor(onError)
            confirm.iconTint = ColorStateList.valueOf(onError)
        }

        confirm.setOnClickListener {
            val listener = (parentFragment as? Listener) ?: (activity as? Listener)
            listener?.onConfirm(action)
            dismissAllowingStateLoss()
        }
        view.findViewById<MaterialButton>(R.id.btn_cancel).setOnClickListener {
            dismissAllowingStateLoss()
        }
    }

    companion object {
        const val TAG = "confirm_sheet"
        private const val ARG_ACTION = "action"
        private const val ARG_TITLE = "title"
        private const val ARG_MESSAGE = "message"
        private const val ARG_CONFIRM = "confirm"
        private const val ARG_DESTRUCTIVE = "destructive"

        fun newInstance(
            action: String,
            title: String,
            message: String,
            confirmLabel: String,
            destructive: Boolean = true
        ): ConfirmSheet = ConfirmSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_ACTION, action)
                putString(ARG_TITLE, title)
                putString(ARG_MESSAGE, message)
                putString(ARG_CONFIRM, confirmLabel)
                putBoolean(ARG_DESTRUCTIVE, destructive)
            }
        }
    }
}