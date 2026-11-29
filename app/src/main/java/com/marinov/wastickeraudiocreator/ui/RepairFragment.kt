package com.marinov.wastickeraudiocreator.ui

import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.marinov.wastickeraudiocreator.R
import com.marinov.wastickeraudiocreator.whatsapp.WhatsAppManager
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Repair screen: lists the stickers.db backups WhatsApp keeps and restores
 * one of them through the native root routine.
 */
class RepairFragment : Fragment(), ConfirmSheet.Listener {

    private var llBackups: LinearLayout? = null
    private var tvEmpty: TextView? = null
    private var tvDbStatus: TextView? = null
    private var progress: LinearProgressIndicator? = null
    private var btnRestoreLatest: MaterialButton? = null
    private var btnRefresh: MaterialButton? = null

    private var backups: List<WhatsAppManager.Backup> = emptyList()
    private var busy = false
    private var pendingRestore: String? = null
    private var progressSheet: ProgressSheet? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_repair, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        llBackups = view.findViewById(R.id.ll_backups)
        tvEmpty = view.findViewById(R.id.tv_empty_backups)
        tvDbStatus = view.findViewById(R.id.tv_db_status)
        progress = view.findViewById(R.id.progress_repair)
        btnRestoreLatest = view.findViewById(R.id.btn_restore_latest)
        btnRefresh = view.findViewById(R.id.btn_refresh)

        btnRefresh?.setOnClickListener { load() }
        btnRestoreLatest?.setOnClickListener { askRestore(null) }
        setActionsEnabled(false)
        load()
    }

    private fun setActionsEnabled(enabled: Boolean) {
        btnRefresh?.isEnabled = enabled && !busy
        btnRestoreLatest?.isEnabled = enabled && backups.isNotEmpty() && !busy
    }

    private fun load() {
        if (busy) return
        busy = true
        setActionsEnabled(false)
        progress?.visibility = View.VISIBLE
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val status = WhatsAppManager.listBackups(ctx)
            busy = false
            if (view == null) return@launch
            progress?.visibility = View.GONE
            render(status)
        }
    }

    private fun render(status: WhatsAppManager.RepairStatus) {
        val ctx = context ?: return
        if (!status.ok) {
            tvDbStatus?.text = getString(R.string.repair_read_failed, status.error ?: "")
            backups = emptyList()
            llBackups?.removeAllViews()
            tvEmpty?.visibility = View.VISIBLE
            tvEmpty?.setText(R.string.repair_no_backups)
            setActionsEnabled(true)
            return
        }

        tvDbStatus?.text = if (status.dbExists) {
            getString(
                R.string.repair_db_info,
                Formatter.formatFileSize(ctx, status.dbSize),
                formatWhen(status.dbMtimeMs)
            )
        } else {
            getString(R.string.repair_db_missing)
        }

        backups = status.backups
        val container = llBackups ?: return
        container.removeAllViews()
        val inflater = LayoutInflater.from(container.context)

        for (b in backups) {
            val row = inflater.inflate(R.layout.item_backup, container, false) as MaterialCardView
            row.findViewById<TextView>(R.id.tv_backup_name).text = formatWhen(b.mtimeMs)
            row.findViewById<TextView>(R.id.tv_backup_info).text =
                getString(R.string.repair_backup_info, Formatter.formatFileSize(ctx, b.size))
            row.findViewById<MaterialButton>(R.id.btn_restore).setOnClickListener { askRestore(b.name) }
            container.addView(row)
        }

        tvEmpty?.visibility = if (backups.isEmpty()) View.VISIBLE else View.GONE
        setActionsEnabled(true)
    }

    private fun askRestore(name: String?) {
        if (busy) return
        pendingRestore = name
        ConfirmSheet.newInstance(
            action = ACTION_RESTORE,
            title = getString(R.string.repair_confirm_title),
            message = getString(R.string.repair_confirm_msg),
            confirmLabel = getString(R.string.repair_restore)
        ).show(childFragmentManager, ConfirmSheet.TAG)
    }

    override fun onConfirm(action: String) {
        if (action != ACTION_RESTORE) return
        val name = pendingRestore
        pendingRestore = null
        doRestore(name)
    }

    private fun doRestore(name: String?) {
        if (busy) return
        busy = true
        setActionsEnabled(false)
        progressSheet = ProgressSheet.newInstance(getString(R.string.repair_restoring))
        progressSheet?.show(parentFragmentManager, ProgressSheet.TAG)
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val r = WhatsAppManager.restoreBackup(ctx, name)
            progressSheet?.dismissAllowingStateLoss()
            progressSheet = null
            busy = false
            if (view == null) return@launch
            if (r.ok) context?.toast(R.string.repair_restored)
            else context?.toast(r.error ?: getString(R.string.repair_restore_failed))
            load()
        }
    }

    private fun formatWhen(ms: Long): String =
        if (ms <= 0L) "—"
        else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))

    override fun onDestroyView() {
        super.onDestroyView()
        llBackups = null
        tvEmpty = null
        tvDbStatus = null
        progress = null
        btnRestoreLatest = null
        btnRefresh = null
    }

    private companion object {
        const val ACTION_RESTORE = "restore"
    }
}