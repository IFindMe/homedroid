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

    // --- programs (the module's Alpine packages, as .apk files) ------------------------------

    /** Where the export stages the .apk files inside Alpine, and the tar root name they travel under. */
    const val PROG_DIR = "/opt/homedroid-programs"
    const val PROG_ROOT = "rootfs"

    /** One package the export captured, at its installed version. */
    data class Program(val name: String, val version: String)

    /** The programs section of an export's metadata: which phone's CPU they fit and which packages they are. */
    data class Programs(val arch: String, val packages: List<Program>)

    /** The packages an export's "programs" option can capture: an apk-kind module's, or null. */
    fun programsOf(kind: String, packages: List<String>): List<String>? =
        if (kind == "apk" && packages.isNotEmpty()) packages else null

    /**
     * The script the export runs in Alpine to collect [packages] as .apk files under [PROG_DIR],
     * each at the version installed on this phone: the version comes from apk's database, the file
     * name from the package index, and the download from the configured repositories. One "PROG
     * name version" line per package on stdout (see [progLine]); a non-zero exit with a message on
     * stderr when a package is missing, absent from the index or not downloadable.
     */
    fun stageScript(packages: List<String>): String {
        require(packages.isNotEmpty()) { "no packages to stage" }
        val names = packages.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
        return """
            set -eu
            dir=$PROG_DIR
            rm -rf "${'$'}dir"
            mkdir -p "${'$'}dir"
            apk update >/dev/null 2>&1 || true # offline: fall back to the index already on the phone
            for p in $names; do
              ver=${'$'}(awk -v P="${'$'}p" 'index(${'$'}0,"P:")==1{n=substr(${'$'}0,3)} index(${'$'}0,"V:")==1{if(n==P){print substr(${'$'}0,3);exit}}' /lib/apk/db/installed)
              if [ -z "${'$'}ver" ]; then echo "The package ${'$'}p is not installed on this phone" >&2; exit 3; fi
              f=${'$'}(tar -xzOf /etc/apk/APKINDEX.tar.gz APKINDEX 2>/dev/null | awk -v P="${'$'}p" -v V="${'$'}ver" 'index(${'$'}0,"P:")==1{n=substr(${'$'}0,3)} index(${'$'}0,"V:")==1{v=substr(${'$'}0,3)} index(${'$'}0,"F:")==1{if(n==P&&v==V){print substr(${'$'}0,3);exit}}')
              if [ -z "${'$'}f" ]; then echo "The apk index holds no file for ${'$'}p ${'$'}ver; update the module and try again" >&2; exit 4; fi
              ok=
              for repo in ${'$'}(cat /etc/apk/repositories 2>/dev/null); do
                case "${'$'}repo" in http*) ;; *) continue ;; esac
                base=${'$'}{repo%%/v*}
                if wget -q -T 60 -O "${'$'}dir/${'$'}{f##*/}" "${'$'}base/${'$'}f"; then ok=1; break; fi
              done
              if [ -z "${'$'}ok" ]; then echo "Could not download ${'$'}p ${'$'}ver from the apk repositories" >&2; exit 5; fi
              echo "PROG ${'$'}p ${'$'}ver"
            done
        """.trimIndent()
    }

    /** One "PROG name version" line the [stageScript] prints, or null for any other line. */
    fun progLine(line: String): Program? {
        val parts = line.trim().split(' ')
        return if (parts.size == 3 && parts[0] == "PROG" && validModuleId(parts[1]) && parts[2].isNotEmpty()) Program(parts[1], parts[2]) else null
    }

    fun validModuleId(id: String) = MODULE_ID.matches(id)

    // --- metadata -----------------------------------------------------------------------------

    /** The metadata JSON written as the first entry of every export tar; [programs] only when the export captured them. */
    fun metaJson(module: String, name: String, at: Instant, library: Boolean, roots: List<String>, programs: Programs? = null): JSONObject {
        val o = JSONObject()
            .put("format", FORMAT)
            .put("module", module)
            .put("name", name)
            .put("time", at.toEpochMilli())
            .put("library", library)
            .put("roots", JSONArray(roots))
        programs?.let { prog ->
            o.put("programs", JSONObject()
                .put("arch", prog.arch)
                .put("packages", JSONArray(prog.packages.map { JSONObject().put("name", it.name).put("version", it.version) })))
        }
        return o
    }

    /** The metadata of an export, or an error text when the file is not one of ours. */
    class Meta(val module: String, val name: String, val at: Instant, val library: Boolean, val roots: Set<String>, val programs: Programs? = null)

    /** Parses [json] (the metadata file of an upload); null when it is missing or malformed. */
    fun parseMeta(json: String?): Meta? {
        val o = json?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        if (o.optInt("format", -1) != FORMAT) return null
        val module = o.optString("module")
        if (!validModuleId(module)) return null
        val roots = o.optJSONArray("roots")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()
        val programs = o.optJSONObject("programs")?.let { po ->
            val arch = po.optString("arch")
            val packages = po.optJSONArray("packages")?.let { a -> (0 until a.length()).mapNotNull { i ->
                a.optJSONObject(i)?.let { p -> Program(p.optString("name"), p.optString("version")) }
            } }.orEmpty().filter { it.name.isNotEmpty() && it.version.isNotEmpty() }
            if (arch.isEmpty() && packages.isEmpty()) null else Programs(arch, packages)
        }
        return Meta(module, o.optString("name"), Instant.ofEpochMilli(o.optLong("time")), o.optBoolean("library"), roots, programs)
    }

    /**
     * Checks an import's metadata against module [module]: it must name that module, and its
     * roots must be folders [module] can hold ([dataCount] settings folders, "appdata",
     * "library" only when the module has one, and "rootfs" only when the file carries programs).
     * Returns an error, or null when it fits.
     */
    fun checkMeta(meta: Meta?, module: String, dataCount: Int, hasLibrary: Boolean): String? {
        if (meta == null) return "This file is not a Homedroid export (no ${META_NAME} inside)"
        if (meta.module != module) return "This export belongs to ${meta.name.ifBlank { meta.module }}, not to this module"
        val allowed = (0 until dataCount).map { "data$it" } + "appdata" +
            (if (hasLibrary) listOf("library") else emptyList()) +
            (if (meta.programs != null) listOf(PROG_ROOT) else emptyList())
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