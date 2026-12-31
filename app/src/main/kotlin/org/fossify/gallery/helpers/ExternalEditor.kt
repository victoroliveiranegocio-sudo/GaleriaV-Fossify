package org.fossify.gallery.helpers

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** GaleriaV: editar em outro app com escolha salva (comportamento do DrawingV/GaleriaV). */
object ExternalEditor {
    private const val PREFS = "galeriav_external_editor"
    private const val KEY_PKG = "editor_package"
    private const val KEY_CLS = "editor_class"
    private const val KEY_LABEL = "editor_label"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun savedLabel(ctx: Context): String? = prefs(ctx).getString(KEY_LABEL, null)

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(KEY_PKG).remove(KEY_CLS).remove(KEY_LABEL).apply()
    }

    private fun uriFor(ctx: Context, path: String): Uri? {
        // Prefer MediaStore content:// so the editor can save over the original.
        try {
            val cursor = ctx.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                arrayOf(MediaStore.Files.FileColumns._ID),
                MediaStore.Files.FileColumns.DATA + "=?",
                arrayOf(path), null
            )
            cursor?.use {
                if (it.moveToFirst()) {
                    val id = it.getLong(0)
                    return Uri.withAppendedPath(MediaStore.Files.getContentUri("external"), id.toString())
                }
            }
        } catch (_: Exception) {
        }
        return try {
            FileProvider.getUriForFile(ctx, ctx.packageName + ".provider", File(path))
        } catch (_: Exception) {
            null
        }
    }

    private fun mimeFor(path: String): String {
        val ext = path.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/*"
    }

    private fun editors(ctx: Context, mime: String): List<Triple<String, String, String>> {
        val intent = Intent(Intent.ACTION_EDIT).setType(mime)
        val resolved = try {
            ctx.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        } catch (_: Exception) {
            emptyList()
        }
        return resolved
            .filter { it.activityInfo.packageName != ctx.packageName }
            .map {
                Triple(
                    it.activityInfo.packageName,
                    it.activityInfo.name,
                    it.loadLabel(ctx.packageManager).toString()
                )
            }
            .distinctBy { it.first + "/" + it.second }
            .sortedBy { it.third.lowercase() }
    }

    private fun launch(ctx: Context, path: String, pkg: String, cls: String): Boolean {
        val uri = uriFor(ctx, path) ?: return false
        val intent = Intent(Intent.ACTION_EDIT).apply {
            setDataAndType(uri, mimeFor(path))
            component = ComponentName(pkg, cls)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            clipData = android.content.ClipData.newRawUri("media", uri)
        }
        return try {
            ctx.grantUriPermission(
                pkg, uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Edit [path] in the saved editor, or ask once and save the choice. */
    fun edit(activity: Activity, path: String) {
        val pkg = prefs(activity).getString(KEY_PKG, null)
        val cls = prefs(activity).getString(KEY_CLS, null)
        if (pkg != null && cls != null) {
            if (launch(activity, path, pkg, cls)) return
            clear(activity)
            Toast.makeText(activity, "App de edição indisponível, escolha outro", Toast.LENGTH_SHORT).show()
        }
        choose(activity, mimeFor(path)) { chosen ->
            if (chosen != null) launch(activity, path, chosen.first, chosen.second)
        }
    }

    /** Selector used both on first edit and from Settings to change the choice. */
    fun choose(activity: Activity, mime: String = "image/*", onChosen: ((Triple<String, String, String>?) -> Unit)? = null) {
        val options = editors(activity, mime)
        if (options.isEmpty()) {
            Toast.makeText(activity, "Nenhum app de edição encontrado", Toast.LENGTH_SHORT).show()
            onChosen?.invoke(null)
            return
        }
        val labels = options.map { it.third }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Editar em outro app")
            .setItems(labels) { _, which ->
                val chosen = options[which]
                prefs(activity).edit()
                    .putString(KEY_PKG, chosen.first)
                    .putString(KEY_CLS, chosen.second)
                    .putString(KEY_LABEL, chosen.third)
                    .apply()
                onChosen?.invoke(chosen)
            }
            .setNeutralButton("Perguntar ao editar") { _, _ ->
                clear(activity)
                onChosen?.invoke(null)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> onChosen?.invoke(null) }
            .show()
    }
}
