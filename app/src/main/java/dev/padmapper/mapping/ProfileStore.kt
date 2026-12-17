package dev.padmapper.mapping

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.AtomicFile
import dev.padmapper.display.ScreenMetrics
import dev.padmapper.display.ScreenSize
import dev.padmapper.util.DiagLog
import java.io.File

/**
 * Layout templates ("profiles") live only in app-private storage: filesDir/profiles/NAME.json.
 *
 * - Defaults bundled in assets/profiles are copied there on first run (never over user edits,
 *   unless "Reset defaults" is used), and can be used as the base of a new template.
 * - Create / duplicate / rename / delete / save all stay inside filesDir. Writes are atomic
 *   ([AtomicFile]), so a crash mid-save cannot leave a half-written layout behind.
 * - Import/export go through the Storage Access Framework, so no storage permission is needed.
 * - The active template is remembered in the private "settings" preferences.
 *
 * - Files hold normalized [LayoutTemplate]s (schema 2, coordinates 0.0-1.0). [load] resolves one
 *   to pixels for the current screen ([ScreenMetrics]) and [save] normalizes the editor's pixel
 *   layout back. Old schema 1 (pixel) files are migrated in place by [installDefaults] and are
 *   still accepted by [load] and [import].
 *
 * Every change is announced to [addListener] listeners on the main thread, so the activity, the
 * floating pill, the marker overlay and the running mapper all stay in step.
 */
class ProfileStore(context: Context) {

    private val context: Context = context.applicationContext

    data class ProfileInfo(
        val fileName: String,
        /** The template's `name` field, shown in the UI. Falls back to the file name. */
        val displayName: String,
        val game: String,
        /** Non-null if the file cannot be parsed. */
        val error: String? = null,
    )

    sealed class Event {
        data object ListChanged : Event()
        data class Saved(val fileName: String) : Event()
        data class Renamed(val from: String, val to: String) : Event()
        data class Deleted(val fileName: String) : Event()
        data class ActiveChanged(val fileName: String) : Event()
    }

    companion object {
        private const val MAX_IMPORT_BYTES = 256 * 1024
        const val MAX_PROFILES = 100
        const val MAX_NAME_LENGTH = 40
        private const val PREFS = "settings"
        private const val KEY_ACTIVE = "profile"
        private const val DEFAULT_ACTIVE = "pubg.json"

        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val listeners = mutableSetOf<(Event) -> Unit>()

        fun addListener(l: (Event) -> Unit) = synchronized(listeners) { listeners += l }
        fun removeListener(l: (Event) -> Unit) = synchronized(listeners) { listeners -= l }

        private fun emit(e: Event) {
            val snapshot = synchronized(listeners) { listeners.toList() }
            val run = { snapshot.forEach { l -> runCatching { l(e) }.onFailure { DiagLog.e("Profile listener failed", it) } } }
            if (Looper.myLooper() == Looper.getMainLooper()) run() else main.post(run)
        }

        /**
         * File name for a display name: lower-case letters, digits and '_' only, so it can never
         * contain a path separator. Pure function, unit-tested.
         */
        fun slugFor(displayName: String): String {
            val s = displayName.lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(MAX_NAME_LENGTH)
                .trimEnd('_')
            return s.ifEmpty { "layout" }
        }

        /** Returns a problem with a proposed display name, or null if it is fine. */
        fun checkName(displayName: String): String? {
            val n = displayName.trim()
            return when {
                n.isEmpty() -> "Enter a name"
                n.length > MAX_NAME_LENGTH -> "Use at most $MAX_NAME_LENGTH characters"
                n.any { it.isISOControl() } -> "The name contains control characters"
                else -> null
            }
        }

        /** An empty layout for a display of [width] x [height] (stored in landscape). */
        fun blank(name: String, width: Int, height: Int) = MappingConfig(
            name = name,
            referenceWidth = maxOf(width, height),
            referenceHeight = minOf(width, height),
            gyro = GyroConfig(enabled = false),
        )
    }

    val dir: File = File(this.context.filesDir, "profiles").apply { mkdirs() }

    private val prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- bundled defaults

    fun bundledDefaults(): List<String> =
        (context.assets.list("profiles") ?: emptyArray()).filter { it.endsWith(".json") }.sorted()

    fun loadBundledTemplate(fileName: String): LayoutTemplate {
        require(fileName in bundledDefaults()) { "no bundled profile $fileName" }
        return context.assets.open("profiles/$fileName").use { LayoutCodec.decode(it.readBytes().toString(Charsets.UTF_8)).template }
    }

    /** A bundled default resolved to pixels for [screen] (the current display by default). */
    fun loadBundled(fileName: String, screen: ScreenSize = screen()): MappingConfig =
        CoordinateMapper.toPixels(loadBundledTemplate(fileName), screen).config

    fun installDefaults(overwrite: Boolean = false) {
        var changed = false
        for (n in bundledDefaults()) {
            val f = File(dir, n)
            if (f.exists() && !overwrite) continue
            context.assets.open("profiles/$n").use { input -> writeAtomic(f, input.readBytes()) }
            changed = true
        }
        migrateLegacy()
        if (changed) emit(Event.ListChanged)
    }

    /** Rewrite schema 1 (pixel) files as normalized schema 2, once. Unreadable files are left alone. */
    private fun migrateLegacy() {
        for (n in list()) {
            val f = File(dir, n)
            runCatching {
                val d = LayoutCodec.decode(AtomicFile(f).readFully().toString(Charsets.UTF_8))
                if (d.migrated) {
                    writeAtomic(f, LayoutCodec.encode(d.template).toByteArray(Charsets.UTF_8))
                    DiagLog.i("Migrated layout $n from schema ${d.sourceSchema} (pixels) to normalized schema ${LayoutTemplate.CURRENT_SCHEMA}")
                }
            }.onFailure { DiagLog.w("Cannot migrate layout $n: ${it.message}") }
        }
    }

    /** Current landscape display size (WindowMetrics), read fresh each time. */
    fun screen(): ScreenSize = ScreenMetrics.current(context)

    // ---------------------------------------------------------------- listing / active

    fun list(): List<String> = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
        ?.map { it.name }?.sorted() ?: emptyList()

    fun profiles(): List<ProfileInfo> = list().map { file ->
        try {
            val c = loadTemplate(file)
            ProfileInfo(file, c.name.ifBlank { file.removeSuffix(".json") }, c.game)
        } catch (t: Throwable) {
            ProfileInfo(file, file.removeSuffix(".json"), "", t.message ?: "unreadable")
        }
    }.sortedBy { it.displayName.lowercase() }

    fun exists(fileName: String) = File(dir, sanitize(fileName)).isFile

    /** The template that the mapper and the overlay use. Falls back to the first one that exists. */
    var active: String
        get() {
            val want = prefs.getString(KEY_ACTIVE, DEFAULT_ACTIVE) ?: DEFAULT_ACTIVE
            return if (exists(want)) want else list().firstOrNull() ?: want
        }
        set(value) {
            val v = sanitize(value)
            if (prefs.getString(KEY_ACTIVE, null) == v) return
            prefs.edit().putString(KEY_ACTIVE, v).apply()
            emit(Event.ActiveChanged(v))
        }

    /** The stored, normalized template (schema 1 files are migrated in memory). */
    fun loadTemplate(fileName: String): LayoutTemplate {
        val f = File(dir, sanitize(fileName))
        return LayoutCodec.decode(AtomicFile(f).readFully().toString(Charsets.UTF_8)).template
    }

    /** The template resolved to pixels for [screen], with any aspect-ratio warnings. */
    fun resolve(fileName: String, screen: ScreenSize = screen()): CoordinateMapper.Resolved =
        CoordinateMapper.toPixels(loadTemplate(fileName), screen)

    /** The template in pixels for [screen] (the current display by default). */
    fun load(fileName: String, screen: ScreenSize = screen()): MappingConfig = resolve(fileName, screen).config

    // ---------------------------------------------------------------- create / save / rename / delete

    /**
     * Save a pixel layout (from the editor) over [fileName]. Its coordinates are converted to
     * normalized 0.0-1.0 using its own pixel space (referenceWidth x referenceHeight).
     * Fails (and writes nothing) if the layout has errors.
     */
    fun save(fileName: String, cfg: MappingConfig): Result<Unit> = runCatching {
        val errors = cfg.validate().filter { it.startsWith("error") }
        require(errors.isEmpty()) { errors.joinToString("; ") }
        saveTemplate(fileName, CoordinateMapper.toNormalized(cfg)).getOrThrow()
    }

    /** Save a normalized template over [fileName]. */
    fun saveTemplate(fileName: String, t: LayoutTemplate): Result<Unit> = runCatching {
        val errors = t.validate().filter { it.startsWith("error") }
        require(errors.isEmpty()) { errors.joinToString("; ") }
        val f = File(dir, sanitize(fileName))
        writeAtomic(f, LayoutCodec.encode(t).toByteArray(Charsets.UTF_8))
        DiagLog.i("Saved layout '${t.name}' as ${f.name}")
        emit(Event.Saved(f.name))
    }

    /** New template named [displayName], starting from the pixel layout [base]. Returns the new file name. */
    fun create(displayName: String, base: MappingConfig): Result<String> =
        runCatching { CoordinateMapper.toNormalized(base) }.mapCatching { createTemplate(displayName, it).getOrThrow() }

    /** New template named [displayName], starting from [base]. Returns the new file name. */
    fun createTemplate(displayName: String, base: LayoutTemplate): Result<String> = runCatching {
        val name = displayName.trim()
        checkName(name)?.let { error(it) }
        check(list().size < MAX_PROFILES) { "You already have $MAX_PROFILES layouts; delete one first" }
        require(profiles().none { it.displayName.equals(name, ignoreCase = true) }) { "A layout called '$name' already exists" }
        val file = uniqueFileName(slugFor(name))
        saveTemplate(file, base.copy(name = name)).getOrThrow()
        emit(Event.ListChanged)
        file
    }

    fun duplicate(fileName: String, newDisplayName: String): Result<String> =
        runCatching { loadTemplate(fileName) }.mapCatching { createTemplate(newDisplayName, it).getOrThrow() }

    /** Rename the template (its `name` and its file name). Returns the new file name. */
    fun rename(fileName: String, newDisplayName: String): Result<String> = runCatching {
        val old = sanitize(fileName)
        val name = newDisplayName.trim()
        checkName(name)?.let { error(it) }
        require(profiles().none { it.fileName != old && it.displayName.equals(name, ignoreCase = true) }) {
            "A layout called '$name' already exists"
        }
        val t = loadTemplate(old).copy(name = name)
        val wanted = slugFor(name) + ".json"
        val target = if (wanted == old) old else uniqueFileName(slugFor(name))
        saveTemplate(target, t).getOrThrow()
        if (target != old) {
            File(dir, old).delete()
            if (prefs.getString(KEY_ACTIVE, null) == old) prefs.edit().putString(KEY_ACTIVE, target).apply()
            emit(Event.Renamed(old, target))
        }
        emit(Event.ListChanged)
        target
    }

    fun delete(fileName: String) {
        val f = File(dir, sanitize(fileName))
        if (f.delete()) {
            DiagLog.i("Deleted layout ${f.name}")
            emit(Event.Deleted(f.name))
            emit(Event.ListChanged)
        }
    }

    // ---------------------------------------------------------------- import / export (SAF)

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
        // Throws with a readable message on bad JSON. Schema 1 (pixel) files are converted.
        val decoded = LayoutCodec.decode(text)
        val t = decoded.template
        if (decoded.migrated) {
            // Also run the old pixel checks, so a broken schema 1 file is reported in its own units.
            val legacy = MappingConfig.parse(text).validate().filter { it.startsWith("error") }
            require(legacy.isEmpty()) { legacy.joinToString("; ") }
        }
        val errors = t.validate().filter { it.startsWith("error") }
        require(errors.isEmpty()) { errors.joinToString("; ") }
        check(list().size < MAX_PROFILES) { "You already have $MAX_PROFILES layouts; delete one first" }
        var name = sanitize(display)
        if (!name.endsWith(".json")) name += ".json"
        writeAtomic(File(dir, name), LayoutCodec.encode(t).toByteArray(Charsets.UTF_8))
        DiagLog.i("Imported profile '${t.name}' as $name" + if (decoded.migrated) " (converted from pixels to normalized)" else "")
        emit(Event.Saved(name))
        emit(Event.ListChanged)
        name
    }

    /** Write a stored profile to a user-chosen document (ACTION_CREATE_DOCUMENT). */
    fun export(fileName: String, uri: Uri): Result<Unit> = runCatching {
        val f = File(dir, sanitize(fileName))
        context.contentResolver.openOutputStream(uri, "wt")?.use { out -> f.inputStream().use { it.copyTo(out) } }
            ?: error("cannot write to the selected location")
    }

    // ---------------------------------------------------------------- helpers

    private fun uniqueFileName(slug: String): String {
        var n = "$slug.json"
        var i = 2
        while (File(dir, n).exists()) n = "${slug}_${i++}.json"
        return n
    }

    private fun writeAtomic(f: File, bytes: ByteArray) {
        val af = AtomicFile(f)
        val out = af.startWrite()
        try {
            out.write(bytes)
            af.finishWrite(out)
        } catch (t: Throwable) {
            af.failWrite(out)
            throw t
        }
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
