package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/**
 * Manual export and import of modules (see [ExportImport]): the metadata every `.tar.gz` export
 * carries, how those files are named and found again, and the destination rules. No Android
 * imports; tested in [ExportImportCoreTest].
 *
 * An export is a plain `.tar.gz` (any computer opens it) holding one metadata file and the
 * module's persistent folders under their root names ("data0", "appdata", "library"). An import
 * is refused unless the metadata names a module Homedroid knows and its roots fit that module.
 */
object ExportImportCore {
    /** Folder made under the destination; everything this feature writes is inside it. */
    const val FOLDER = "Homedroid exports"
    const val EXT = "tar.gz"
    const val PARTIAL_EXT = "partial"
    /** The metadata file at the top of every export tar. */
    const val META_NAME = "homedroid-export.json"
    const val FORMAT = 1

    /** No colons: FAT and exFAT drives (most USB sticks) refuse them in names. */
    private val STAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).withResolverStyle(ResolverStyle.STRICT)
    private val MODULE_ID = Regex("[a-z0-9][a-z0-9-]{0,63}")
    private const val MARGIN_BYTES = 64L shl 20

    fun validModuleId(id: String) = MODULE_ID.matches(id)

    // --- metadata -----------------------------------------------------------------------------

    /** The metadata JSON written as the first entry of every export tar. */
    fun metaJson(module: String, name: String, at: Instant, library: Boolean, roots: List<String>): JSONObject =
        JSONObject()
            .put("format", FORMAT)
            .put("module", module)
            .put("name", name)
            .put("time", at.toEpochMilli())
            .put("library", library)
            .put("roots", JSONArray(roots))

    /** The metadata of an export, or an error text when the file is not one of ours. */
    class Meta(val module: String, val name: String, val at: Instant, val library: Boolean, val roots: Set<String>)

    /** Parses [json] (the metadata file of an upload); null when it is missing or malformed. */
    fun parseMeta(json: String?): Meta? {
        val o = json?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        if (o.optInt("format", -1) != FORMAT) return null
        val module = o.optString("module")
        if (!validModuleId(module)) return null
        val roots = o.optJSONArray("roots")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()
        return Meta(module, o.optString("name"), Instant.ofEpochMilli(o.optLong("time")), o.optBoolean("library"), roots)
    }

    /**
     * Checks an import's metadata against module [module]: it must name that module, and its
     * roots must be folders [module] can hold ([dataCount] settings folders, "appdata", and
     * "library" only when the module has one). Returns an error, or null when it fits.
     */
    fun checkMeta(meta: Meta?, module: String, dataCount: Int, hasLibrary: Boolean): String? {
        if (meta == null) return "This file is not a Homedroid export (no ${META_NAME} inside)"
        if (meta.module != module) return "This export belongs to ${meta.name.ifBlank { meta.module }}, not to this module"
        val allowed = (0 until dataCount).map { "data$it" } + "appdata" + (if (hasLibrary) listOf("library") else emptyList())
        val extra = meta.roots.filter { it !in allowed }
        return if (extra.isEmpty()) null else "This export doesn't fit ${module} (it holds ${extra.first()})"
    }

    /** Whether typed [text] confirms importing over [moduleName]'s data. */
    fun confirms(text: String?, moduleName: String) = text != null && text.trim().equals(moduleName.trim(), ignoreCase = true) && moduleName.isNotBlank()

    // --- names ------------------------------------------------------------------------------

    /** `<module>-<UTC timestamp>.tar.gz`, to the second. */
    fun fileName(module: String, at: Instant) = "$module-${STAMP.format(at.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))}.$EXT"

    fun partialName(module: String, at: Instant) = fileName(module, at) + ".$PARTIAL_EXT"

    /** When the export of [module] named [name] was made, or null for any other name (even a lookalike). */
    fun parseName(name: String, module: String): Instant? {
        if (!validModuleId(module)) return null
        val m = Regex("${Regex.escape(module)}-(\\d{8}T\\d{6}Z)\\.$EXT").matchEntire(name) ?: return null
        return try { Instant.from(STAMP.parse(m.groupValues[1])) } catch (_: Exception) { null }
    }

    /** Whether [name] is an unfinished export of [module] left behind by a failed or interrupted run. */
    fun isPartial(name: String, module: String): Boolean =
        name.endsWith(".$PARTIAL_EXT") && parseName(name.removeSuffix(".$PARTIAL_EXT"), module) != null

    /** An export file as listed on the page. */
    class Entry(val name: String, val time: Instant, val bytes: Long) {
        fun toJson(): JSONObject = JSONObject().put("name", name).put("time", time.toEpochMilli()).put("bytes", bytes)
    }

    /** The exports of [module] in [dir], newest first; only regular files with our exact names. */
    fun list(dir: File, module: String): List<Entry> {
        if (!validModuleId(module)) return emptyList()
        val base = try { dir.canonicalFile } catch (_: Exception) { return emptyList() }
        return base.listFiles().orEmpty().mapNotNull { f ->
            val path = f.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) return@mapNotNull null
            parseName(f.name, module)?.let { Entry(f.name, it, f.length()) }
        }.sortedWith(compareByDescending<Entry> { it.time }.thenByDescending { it.name })
    }

    /** The file to import: a listed export of [module] in [dir] (a bare name, not a path), or null. */
    fun importSource(dir: File, module: String, name: String): File? =
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) null
        else list(dir, module).firstOrNull { it.name == name }?.let { File(dir.canonicalFile, it.name) }

    /** Where exports of [module] go under [destination]. */
    fun exportDir(destination: File, module: String) = File(File(destination, FOLDER), module)

    // --- space and destination --------------------------------------------------------------

    /** What an export of [bytes] of files takes: gzip usually shrinks, headers add a little. */
    fun estimate(bytes: Long) = bytes + bytes / 50 + (1L shl 20)

    fun hasRoom(estimate: Long, free: Long) = free >= estimate + MARGIN_BYTES

    /** [child] is [parent] or lies inside it, comparing real paths (links resolved). */
    fun isInside(child: File, parent: File): Boolean = try {
        val c = child.canonicalFile.toPath(); val p = parent.canonicalFile.toPath()
        c.startsWith(p)
    } catch (_: Exception) { false }

    /**
     * The real path of [path] if it is one of [roots] or inside one (links resolved, so a link
     * on a drive can't point somewhere else), or an error text.
     */
    fun destination(path: String, roots: List<File>): kotlin.Result<File> {
        fun fail(m: String) = kotlin.Result.failure<File>(IllegalArgumentException(m))
        val p = path.trim()
        if (p.isEmpty()) return fail("Pick where to save the export")
        if (!p.startsWith("/") || '\u0000' in p) return fail("That folder isn't on a drive Homedroid can see")
        val dir = try { File(p).canonicalFile } catch (_: Exception) { return fail("That folder isn't on a drive Homedroid can see") }
        if (roots.none { isInside(dir, it) }) return fail("That folder isn't on a drive Homedroid can see")
        return kotlin.Result.success(dir)
    }
}