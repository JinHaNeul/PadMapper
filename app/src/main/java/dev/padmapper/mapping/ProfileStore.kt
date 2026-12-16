package dev.padmapper.mapping

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.padmapper.util.DiagLog
import java.io.File

/**
 * Profiles live only in app-private storage: filesDir/profiles/NAME.json.
 * Defaults bundled in assets/profiles are copied there on first run (never over user edits,
 * unless "Reset defaults" is used). Import/export go through the Storage Access Framework, so no
 * storage permission is needed.
 */
class ProfileStore(private val context: Context) {

    companion object {
        private const val MAX_IMPORT_BYTES = 256 * 1024
    }

    val dir: File = File(context.filesDir, "profiles").apply { mkdirs() }

    fun installDefaults(overwrite: Boolean = false) {
        val names = context.assets.list("profiles") ?: return
        for (n in names.filter { it.endsWith(".json") }) {
            val f = File(dir, n)
            if (f.exists() && !overwrite) continue
            context.assets.open("profiles/$n").use { input -> f.outputStream().use { input.copyTo(it) } }
        }
    }

    fun list(): List<String> = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
        ?.map { it.name }?.sorted() ?: emptyList()

    fun load(fileName: String): MappingConfig {
        val f = File(dir, sanitize(fileName))
        return MappingConfig.parse(f.readText())
    }

    /** Copy a user-picked document into filesDir/profiles after validating it. Returns the file name. */
    fun import(uri: Uri): Result<String> = runCatching {
        val cr = context.contentResolver
        var display = "imported.json"
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { display = it }
        }
        val bytes = cr.openInputStream(uri)?.use { input ->
            val buf = input.readNBytesCompat(MAX_IMPORT_BYTES + 1)
            require(buf.size <= MAX_IMPORT_BYTES) { "file is larger than ${MAX_IMPORT_BYTES / 1024} KB" }
            buf
        } ?: error("cannot open the selected file")
        val text = bytes.toString(Charsets.UTF_8)
        val cfg = MappingConfig.parse(text) // throws with a readable message on bad JSON
        val errors = cfg.validate().filter { it.startsWith("error") }
        require(errors.isEmpty()) { errors.joinToString("; ") }
        var name = sanitize(display)
        if (!name.endsWith(".json")) name += ".json"
        File(dir, name).writeText(text)
        DiagLog.i("Imported profile '${cfg.name}' as $name")
        name
    }

    /** Write a stored profile to a user-chosen document (ACTION_CREATE_DOCUMENT). */
    fun export(fileName: String, uri: Uri): Result<Unit> = runCatching {
        val f = File(dir, sanitize(fileName))
        context.contentResolver.openOutputStream(uri, "wt")?.use { out -> f.inputStream().use { it.copyTo(out) } }
            ?: error("cannot write to the selected location")
    }

    fun delete(fileName: String) {
        File(dir, sanitize(fileName)).delete()
    }

    /** Keep only a plain file name: no paths, no hidden files. */
    private fun sanitize(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.')
        return cleaned.ifEmpty { "profile.json" }.take(80)
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < limit) {
            val n = read(buf, 0, minOf(buf.size, limit - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
