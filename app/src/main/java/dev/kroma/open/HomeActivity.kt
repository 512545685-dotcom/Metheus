package dev.kroma.open

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/**
 * The app's screen as the system starts it. The launcher does not name it but one of the aliases in the manifest, one per icon
 * ([AppIcon]): the first of them keeps the name MainActivity, which home screens made before the icons could be changed point to.
 * The app's own intents name this class, which is always on.
 */
class HomeActivity : MainActivity() {
    private var awaitingAllFilesAccess = false
    private var allFilesDialog: AlertDialog? = null

    override fun onResume() {
        super.onResume()
        if (awaitingAllFilesAccess) {
            awaitingAllFilesAccess = false
            if (Folders.hasAllFilesAccess()) {
                getSharedPreferences("kroma", Context.MODE_PRIVATE)
                    .edit().remove("all_files_prompt_dismissed").apply()
                Logs.add("storage: all-files access granted, switching to Download/Metheus")
                recreate()
                return
            }
        }
        maybePromptAllFilesAccess()
    }

    override fun onDestroy() {
        allFilesDialog?.dismiss()
        allFilesDialog = null
        super.onDestroy()
    }

    private fun maybePromptAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (Folders.hasAllFilesAccess()) return
        val pr = getSharedPreferences("kroma", Context.MODE_PRIVATE)
        if (pr.getBoolean("all_files_prompt_dismissed", false)) return
        if (allFilesDialog?.isShowing == true) return

        allFilesDialog = AlertDialog.Builder(this)
            .setTitle("开启公共存储访问权限")
            .setMessage("授予「所有文件访问权限」后，云山谣将从 /sdcard/Download/Metheus 读取与保存模型和 LoRA，卸载或重装 App 不会丢失模型文件。")
            .setCancelable(true)
            .setPositiveButton("去授权") { _, _ ->
                awaitingAllFilesAccess = true
                val intent = Folders.manageAllFilesIntent(this)
                    ?: Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                runCatching { startActivity(intent) }.onFailure {
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                }
            }
            .setNegativeButton("暂不") { _, _ ->
                pr.edit().putBoolean("all_files_prompt_dismissed", true).apply()
            }
            .setOnDismissListener { allFilesDialog = null }
            .show()
    }
}
