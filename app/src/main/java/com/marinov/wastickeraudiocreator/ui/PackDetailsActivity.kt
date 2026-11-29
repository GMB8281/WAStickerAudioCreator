package com.marinov.wastickeraudiocreator.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.marinov.wastickeraudiocreator.R
import com.marinov.wastickeraudiocreator.stickers.PackRepository
import com.marinov.wastickeraudiocreator.stickers.Sticker
import com.marinov.wastickeraudiocreator.stickers.StickerPack
import com.marinov.wastickeraudiocreator.whatsapp.WhatsAppManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PackDetailsActivity : AppCompatActivity(),
    CreateStickerSheet.StickerReceiver,
    StickerOptionsSheet.Listener,
    ConfirmSheet.Listener {

    private lateinit var pack: StickerPack
    private lateinit var adapter: StickerGridAdapter
    private lateinit var tvName: TextView
    private lateinit var tvPublisher: TextView
    private lateinit var btnPrimary: MaterialButton
    private lateinit var btnRemove: MaterialButton

    private var deleting = false
    private var pendingStickerId: String? = null
    private var progressSheet: ProgressSheet? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PackRepository.init(this)

        val id = intent.getStringExtra(EXTRA_ID)
        val p = id?.let { PackRepository.byId(it) }
        if (p == null) { finish(); return }
        pack = p

        setContentView(R.layout.activity_pack_details)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.title = getString(R.string.pack_details)
        toolbar.setNavigationIcon(R.drawable.ic_back)
        toolbar.setNavigationContentDescription(R.string.cd_back)
        toolbar.setNavigationOnClickListener { finish() }

        tvName = findViewById(R.id.tv_pack_name)
        tvPublisher = findViewById(R.id.tv_publisher)
        btnPrimary = findViewById(R.id.btn_primary)
        btnRemove = findViewById(R.id.btn_remove)

        adapter = StickerGridAdapter(
            onStickerClick = { st ->
                StickerOptionsSheet.newInstance(st.id)
                    .show(supportFragmentManager, StickerOptionsSheet.TAG)
            },
            onAddClick = { CreateStickerSheet().show(supportFragmentManager, "create_sticker") }
        )
        val rv = findViewById<RecyclerView>(R.id.rv_stickers)
        rv.layoutManager = GridLayoutManager(this, 3)
        rv.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_edit_name).setOnClickListener {
            inputDialog(getString(R.string.edit_name), getString(R.string.pack_name), pack.name) {
                pack.name = it
                PackRepository.upsert(pack)
                refresh()
            }
        }
        findViewById<MaterialButton>(R.id.btn_edit_publisher).setOnClickListener {
            inputDialog(getString(R.string.edit_publisher), getString(R.string.publisher), pack.publisher) {
                pack.publisher = it
                PackRepository.upsert(pack)
                refresh()
            }
        }

        btnPrimary.setOnClickListener { addToWhatsApp() }
        btnRemove.setOnClickListener {
            ConfirmSheet.newInstance(
                action = ACTION_DELETE_PACK,
                title = getString(R.string.confirm_delete_pack_title),
                message = getString(R.string.confirm_delete_pack_msg),
                confirmLabel = getString(R.string.delete_pack)
            ).show(supportFragmentManager, ConfirmSheet.TAG)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::pack.isInitialized) refresh()
    }

    private fun refresh() {
        tvName.text = pack.name
        tvPublisher.text = pack.publisher
        adapter.submit(pack.stickers)
        btnPrimary.setText(if (pack.addedToWhatsApp) R.string.update_pack else R.string.add_pack)
        // Deleting is always available, even for packs never sent to WhatsApp.
        btnRemove.visibility = View.VISIBLE
        btnRemove.setText(R.string.delete_pack)
    }

    // ------------------------------------------------------------------
    // Sheets
    // ------------------------------------------------------------------

    override fun onStickerAction(stickerId: String, action: String) {
        val st = pack.stickers.find { it.id == stickerId } ?: return
        when (action) {
            StickerOptionsSheet.ACTION_FAVORITE -> runWhatsAppTask(
                getString(R.string.adding_sticker),
                { WhatsAppManager.addFavorite(this, st) }
            ) { toast(R.string.sticker_added) }

            StickerOptionsSheet.ACTION_REMOVE -> {
                pendingStickerId = stickerId
                ConfirmSheet.newInstance(
                    action = ACTION_REMOVE_STICKER,
                    title = getString(R.string.confirm_remove_sticker_title),
                    message = getString(R.string.confirm_remove_sticker_msg),
                    confirmLabel = getString(R.string.remove_sticker)
                ).show(supportFragmentManager, ConfirmSheet.TAG)
            }
        }
    }

    override fun onConfirm(action: String) {
        when (action) {
            ACTION_DELETE_PACK -> deletePack()
            ACTION_REMOVE_STICKER -> {
                val id = pendingStickerId ?: return
                pendingStickerId = null
                PackRepository.removeSticker(pack.id, id)
                toast(R.string.sticker_removed)
                refresh()
            }
        }
    }

    // ------------------------------------------------------------------
    // WhatsApp add / update
    // ------------------------------------------------------------------

    private fun addToWhatsApp() {
        if (pack.stickers.isEmpty()) { toast(R.string.stickers_required); return }
        val wasAdded = pack.addedToWhatsApp
        runWhatsAppTask(
            getString(R.string.adding_pack),
            { WhatsAppManager.addPack(this, pack, replace = wasAdded) }
        ) {
            pack.addedToWhatsApp = true
            pack.addedAt = System.currentTimeMillis()
            PackRepository.upsert(pack)
            toast(if (wasAdded) R.string.pack_updated else R.string.pack_added)
            refresh()
        }
    }

    /**
     * Removes from WhatsApp (when it was added) AND from the app data.
     * The local removal is unconditional and runs AFTER the native call has
     * fully returned, so WhatsApp being force-stopped/relaunched by the Rust
     * side can never interrupt it — and it also runs when the WhatsApp
     * removal fails.
     */
    private fun deletePack() {
        if (deleting) return
        deleting = true
        btnPrimary.isEnabled = false
        btnRemove.isEnabled = false
        progressSheet = ProgressSheet.newInstance(getString(R.string.deleting_pack))
        progressSheet?.show(supportFragmentManager, ProgressSheet.TAG)

        val appCtx = applicationContext
        val packId = pack.id
        val wasAdded = pack.addedToWhatsApp

        lifecycleScope.launch {
            var waError: String? = null
            if (wasAdded) {
                waError = try {
                    val r = WhatsAppManager.removePack(appCtx, packId)
                    if (r.ok) null else (r.error ?: "unknown error")
                } catch (e: Exception) {
                    e.message ?: "error"
                }
            }
            // Always delete locally, no matter what happened above.
            withContext(Dispatchers.IO) { PackRepository.removePack(packId) }

            progressSheet?.dismissAllowingStateLoss()
            progressSheet = null
            deleting = false

            if (waError != null) {
                toast(getString(R.string.pack_deleted_local_only, waError))
            } else {
                toast(R.string.pack_deleted)
            }
            finish()
        }
    }

    override fun onStickerCreated(sticker: Sticker) {
        pack.stickers.add(sticker)
        PackRepository.upsert(pack)
        toast(R.string.sticker_created)
        refresh()
    }

    companion object {
        private const val EXTRA_ID = "pack_id"
        const val ACTION_DELETE_PACK = "delete_pack"
        const val ACTION_REMOVE_STICKER = "remove_sticker"

        fun start(ctx: Context, packId: String) {
            ctx.startActivity(Intent(ctx, PackDetailsActivity::class.java).putExtra(EXTRA_ID, packId))
        }
    }
}