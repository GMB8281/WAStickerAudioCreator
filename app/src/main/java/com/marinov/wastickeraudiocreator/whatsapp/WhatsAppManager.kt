package com.marinov.wastickeraudiocreator.whatsapp

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import com.marinov.wastickeraudiocreator.stickers.MediaUtils
import com.marinov.wastickeraudiocreator.stickers.PackRepository
import com.marinov.wastickeraudiocreator.stickers.Sticker
import com.marinov.wastickeraudiocreator.stickers.StickerPack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object WhatsAppManager {

    const val WA_PACKAGE = "com.whatsapp"

    data class Result(val ok: Boolean, val error: String? = null, val raw: JSONObject? = null)

    data class Backup(val name: String, val size: Long, val mtimeMs: Long)

    data class RepairStatus(
        val ok: Boolean,
        val error: String? = null,
        val dbExists: Boolean = false,
        val dbSize: Long = 0L,
        val dbMtimeMs: Long = 0L,
        val backups: List<Backup> = emptyList()
    )

    private fun parse(s: String): Result = try {
        val o = JSONObject(s)
        val ok = o.optBoolean("ok")
        var err = o.optString("error").takeIf { it.isNotEmpty() }
        if (!ok && err != null && err.contains("staging stickers.db")) {
            err = "WhatsApp stickers.db not found or unreadable. Open WhatsApp and sign in at least once before injecting. [$err]"
        }
        Result(ok, err, o)
    } catch (e: Exception) {
        Result(false, "bad native response")
    }

    private fun common(ctx: Context): JSONObject = JSONObject()
        .put("app_uid", Process.myUid())
        .put("package", WA_PACKAGE)
        .put("stage_dir", File(ctx.cacheDir, "wa_stage").absolutePath)
        .put("relaunch", true)

    fun whatsappInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(WA_PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** First call may block on the Magisk grant prompt (120 s timeout in Rust). */
    suspend fun requestRoot(): Result = withContext(Dispatchers.IO) {
        parse(WhatsAppBridge.nativeRootStatus())
    }

    suspend fun checkEnvironment(ctx: Context): Result = withContext(Dispatchers.IO) {
        parse(WhatsAppBridge.nativeEnvCheck(common(ctx).put("relaunch", false).toString()))
    }

    /** Add (replace=false) or update (replace=true, same UUID) a pack in WhatsApp. */
    suspend fun addPack(ctx: Context, pack: StickerPack, replace: Boolean): Result =
        withContext(Dispatchers.IO) {
            if (pack.stickers.isEmpty()) return@withContext Result(false, "pack has no stickers")
            val tray = MediaUtils.makeTrayPng(ctx, pack)
            val arr = JSONArray()
            for (st in pack.stickers) {
                arr.put(
                    JSONObject()
                        .put("webp_path", PackRepository.mediaFile(st.webpFile).absolutePath)
                        .put("opus_path", st.opusFile?.let { PackRepository.mediaFile(it).absolutePath } ?: JSONObject.NULL)
                        .put("emoji", st.emoji)
                        .put("duration", st.durationSeconds)
                )
            }
            val req = common(ctx)
                .put("pack_id", pack.id)
                .put("name", pack.name)
                .put("publisher", pack.publisher)
                .put("tray_path", tray.absolutePath)
                .put("replace", replace)
                .put("stickers", arr)
            parse(WhatsAppBridge.nativeInjectPack(req.toString()))
        }

    /** Inject one sticker into WhatsApp favorites (always hash-rotated in Rust). */
    suspend fun addFavorite(ctx: Context, st: Sticker): Result = withContext(Dispatchers.IO) {
        val req = common(ctx)
            .put("webp_path", PackRepository.mediaFile(st.webpFile).absolutePath)
            .put("opus_path", st.opusFile?.let { PackRepository.mediaFile(it).absolutePath } ?: JSONObject.NULL)
            .put("emoji", st.emoji)
            .put("duration", st.durationSeconds)
        parse(WhatsAppBridge.nativeInjectFavorite(req.toString()))
    }

    suspend fun removePack(ctx: Context, packId: String): Result = withContext(Dispatchers.IO) {
        parse(WhatsAppBridge.nativeRemovePack(common(ctx).put("pack_id", packId).toString()))
    }

    // ------------------------------------------------------------------
    // Repair
    // ------------------------------------------------------------------

    suspend fun listBackups(ctx: Context): RepairStatus = withContext(Dispatchers.IO) {
        val res = parse(
            WhatsAppBridge.nativeListBackups(common(ctx).put("relaunch", false).toString())
        )
        if (!res.ok || res.raw == null) {
            return@withContext RepairStatus(false, res.error ?: "unknown error")
        }
        val o = res.raw
        val db = o.optJSONObject("db")
        val arr = o.optJSONArray("backups") ?: JSONArray()
        val list = ArrayList<Backup>(arr.length())
        for (i in 0 until arr.length()) {
            val b = arr.getJSONObject(i)
            list.add(
                Backup(
                    name = b.optString("name"),
                    size = b.optLong("size"),
                    mtimeMs = b.optLong("mtime_ms")
                )
            )
        }
        RepairStatus(
            ok = true,
            dbExists = db?.optBoolean("exists") ?: false,
            dbSize = db?.optLong("size") ?: 0L,
            dbMtimeMs = db?.optLong("mtime_ms") ?: 0L,
            backups = list
        )
    }

    /** [name] null = restore the newest backup. */
    suspend fun restoreBackup(ctx: Context, name: String?): Result = withContext(Dispatchers.IO) {
        val req = common(ctx)
        if (name != null) req.put("backup", name)
        parse(WhatsAppBridge.nativeRestoreBackup(req.toString()))
    }
}