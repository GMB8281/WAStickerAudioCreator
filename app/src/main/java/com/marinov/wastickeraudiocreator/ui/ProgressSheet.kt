package com.marinov.wastickeraudiocreator.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.marinov.wastickeraudiocreator.R

class ProgressSheet : BottomSheetDialogFragment() {

    private var titleView: TextView? = null
    private var subtitleView: TextView? = null
    private var progressView: LinearProgressIndicator? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.sheet_progress, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        isCancelable = false

        val title = arguments?.getString(ARG_TITLE).orEmpty()
        val subtitle = arguments?.getString(ARG_SUBTITLE)

        titleView = view.findViewById(R.id.tv_title)
        subtitleView = view.findViewById(R.id.tv_subtitle)
        progressView = view.findViewById(R.id.progress_indicator)

        titleView?.text = title
        if (subtitle.isNullOrEmpty()) {
            subtitleView?.visibility = View.GONE
        } else {
            subtitleView?.visibility = View.VISIBLE
            subtitleView?.text = subtitle
        }

        val initialProgress = arguments?.getInt(ARG_PROGRESS, -1) ?: -1
        val isIndeterminate = arguments?.getBoolean(ARG_INDETERMINATE, true) ?: true
        updateProgress(initialProgress, isIndeterminate)
    }

    fun update(
        title: String,
        subtitle: String?,
        progress: Int,
        indeterminate: Boolean
    ) {
        titleView?.text = title
        if (subtitle.isNullOrEmpty()) {
            subtitleView?.visibility = View.GONE
        } else {
            subtitleView?.visibility = View.VISIBLE
            subtitleView?.text = subtitle
        }
        updateProgress(progress, indeterminate)
    }

    private fun updateProgress(progress: Int, indeterminate: Boolean) {
        progressView?.isIndeterminate = indeterminate
        if (!indeterminate && progress >= 0) {
            progressView?.setProgressCompat(progress.coerceIn(0, 100), false)
        }
    }

    override fun onDestroyView() {
        titleView = null
        subtitleView = null
        progressView = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "progress_sheet"

        private const val ARG_TITLE = "title"
        private const val ARG_SUBTITLE = "subtitle"
        private const val ARG_PROGRESS = "progress"
        private const val ARG_INDETERMINATE = "indeterminate"

        fun newInstance(
            title: String,
            subtitle: String? = null,
            progress: Int = 0,
            indeterminate: Boolean = true
        ): ProgressSheet {
            return ProgressSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_TITLE, title)
                    subtitle?.let { putString(ARG_SUBTITLE, it) }
                    putInt(ARG_PROGRESS, progress)
                    putBoolean(ARG_INDETERMINATE, indeterminate)
                }
            }
        }
    }
}