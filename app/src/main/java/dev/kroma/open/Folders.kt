package dev.kroma.open

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import java.io.File

/**
 * The gallery folders the app saves into (Pictures/<name>, Music/<name>). The app was called Kroma before Metheus: a phone that
 * already used it (terms agreed under an older version, or a Pictures/Kroma folder left from before a reinstall) keeps saving to
 * Kroma, so its pictures stay in one place; a new phone gets Metheus. Decided once, at the first start of a version that has this,
 * and kept, so the folder never changes under the user.
 */
internal object Folders {
    private const val KEY = "media_dir"
    private const val MODEL_DIR_NAME = "Metheus"
    private fun p(ctx: Context) = ctx.getSharedPreferences("kroma", Context.MODE_PRIVATE)

    /** run first thing at start, before the terms screen can write agreed_terms_2 for a new user */
    fun decide(ctx: Context) {
        val pr = p(ctx); if (pr.contains(KEY)) return
        val old = pr.getBoolean("agreed_terms_2", false) || runCatching {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Kroma").isDirectory
        }.getOrDefault(false)
        pr.edit().putString(KEY, if (old) "Kroma" else "Metheus").apply()
        Logs.add("media folder: ${if (old) "Kroma (from before the rename)" else "Metheus"}")
    }

    /** the folder's name under Pictures/ and Music/ */
    fun name(ctx: Context): String = p(ctx).getString(KEY, null) ?: run { decide(ctx); p(ctx).getString(KEY, "Metheus")!! }
    fun pictures(ctx: Context) = "Pictures/" + name(ctx)
    fun music(ctx: Context) = "Music/" + name(ctx)

    /** Whether the app currently has full public storage access (Android 11+). */
    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

    /** Build an Intent to open the system "All files access" settings screen for this app. */
    fun manageAllFilesIntent(ctx: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = Uri.parse("package:${ctx.packageName}")
        }
    }

    /** Public visible model root: Download/Metheus when permitted, falling back to private files dir. */
    fun modelsRoot(ctx: Context): File {
        val fallback = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        if (!hasAllFilesAccess()) return fallback

        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            MODEL_DIR_NAME
        )
        val created = publicDir.isDirectory || runCatching { publicDir.mkdirs() }.getOrDefault(false)
        return if (created && publicDir.canWrite()) publicDir else fallback
    }
}
