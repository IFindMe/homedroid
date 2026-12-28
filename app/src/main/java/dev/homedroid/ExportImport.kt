package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.time.Instant

/**
 * Manual export and import of modules to plain `.tar.gz` files (see [ExportImportCore]).
 *
 * An export is the module's persistent folders — settings, database and optionally its library —
 * plus a small metadata file, written to a folder on internal storage or a USB drive, or streamed
 * straight to the browser as a download. An import uploads such a file (or picks one from a drive)
 * and is refused unless its metadata names a module Homedroid knows and its folders fit it.
 *
 * Both run as one job on [ServerService]'s installer queue, behind any install or update, and each
 * module is held stopped only while its own file is written or replaced.
 */
class ExportImport(context: Context) {
    private val ctx: Context = context.applicationContext

    companion object {
        private val lock = Any()
        @Volatile var running = false
            private set
    }

    // --- destination ----------------------------------------------------------------------

    /** A volume as exports see it: where to write on it (a pre-Android-11 secondary volume only allows its own folder). */
    private class Target(val label: String, val root: File, val volume: Volume)

    private fun targets(): List<Target> = Storage.volumes(ctx).mapNotNull { v ->
        val root = (if (v.appDirOnly) v.appDir else v.root) ?: return@mapNotNull null
        Target(v.label, try { root.canonicalFile } catch (_: Exception) { root }, v)
    }

    /** The folder to write under, or why not: drive missing, or All files access not given. */
    private fun destinationFor(path: String): File {
        val all = targets()
        val dest = ExportImportCore.destination(path, all.map { it.root }).getOrElse {
            throw IOException("The export destination isn't available: is the drive connected?")
        }
        val t = all.first { ExportImportCore.isInside(dest, it.root) }
        if (!t.root.isDirectory) throw IOException("${t.label} isn't connected")
        if (Storage.needsAccess(t.volume) && !Storage.hasAccess(ctx)) {
            throw IOException("Homedroid needs All files access to write to ${t.label}; allow it in the phone's settings")
        }
        return dest
    }

    // --- export -----------------------------------------------------------------------------

    /**
     * Exports [app] as one `.tar.gz` into its folder under [dest], as a job. With [programs] the
     * module's Alpine packages are collected first as .apk files at their installed versions and
     * travel under the "rootfs" root. [pause] runs a block with the module's own services stopped
     * and brings them back afterwards, however it ends. Runs on the installer thread.
     */
    fun export(app: AppDef, library: Boolean, programs: Boolean, destination: String, pause: (AppDef, () -> Unit) -> Unit) {
        val paths = Paths(ctx)
        val apps = Apps(ctx, paths)
        val alpine = Alpine(ctx, paths)
        val cfg = Config(ctx)
        Jobs.begin("Exporting ${app.name}", app.name)
        running = true
        var staged: List<ExportImportCore.Program>? = null
        var staging = false // whether .apk files may be sitting in Alpine's staging folder
        val error = try {
            if (!apps.isInstalled(app)) throw IOException("${app.name} isn't installed")
            val dest = destinationFor(destination)
            val dir = ExportImportCore.exportDir(dest, app.id)
            val progNames = if (programs) ExportImportCore.programsOf(app.update.kind, app.update.packages)
                ?: throw IOException("${app.name}'s programs are not Alpine packages, so there is nothing to export") else null
            var roots = exportRoots(app, apps, alpine, cfg, library)
            if (progNames != null) {
                staging = true
                staged = stagePrograms(app, alpine, progNames)
                roots += TarCore.Root(ExportImportCore.PROG_ROOT, programDir(alpine))
            }
            // Never write the export into what it is exporting (a library kept on the drive itself).
            if (roots.any { ExportImportCore.isInside(dir, it.dir) }) throw IOException("The export folder is inside ${app.name}'s own data; pick another destination")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create ${dir.path}")
            if (!dir.canWrite()) throw IOException("Can't write to ${dir.path}")
            val bytes = roots.sumOf { folderBytes(it.dir, it.skip) }
            val estimate = ExportImportCore.estimate(bytes)
            if (!ExportImportCore.hasRoom(estimate, dir.usableSpace)) {
                throw IOException("Not enough space: ${app.name} needs about ${mb(estimate)} and the drive has ${mb(dir.usableSpace)} free")
            }
            val what = buildList { add("settings"); add("data"); if (library) add("library"); if (staged != null) add("programs") }
                .let { it.take(it.size - 1).joinToString(", ") + " and " + it.last() }
            Jobs.line("${app.name}: ${mb(bytes)} of $what to ${dir.path}")
            var at = Instant.now()
            while (File(dir, ExportImportCore.fileName(app.id, at)).exists()) at = at.plusSeconds(1)
            val final = File(dir, ExportImportCore.fileName(app.id, at))
            val partial = File(dir, ExportImportCore.partialName(app.id, at))
            try {
                // Only this module's own services are stopped, and only while its file is written.
                pause(app) { writeTar(app, roots, library, staged, partial, bytes) }
                Files.move(partial.toPath(), final.toPath())
            } catch (e: Exception) {
                partial.delete()
                throw e
            }
            Jobs.line("Wrote ${final.name} (${mb(final.length())})")
            null
        } catch (e: Exception) {
            e.message ?: e.toString()
        } finally {
            if (staging) runCatching { alpine.removeGuestHost(programDir(alpine)) }
            running = false
        }
        Jobs.finish(error)
    }

    /** The folder the export stages the .apk files in, inside Alpine. */
    private fun programDir(alpine: Alpine) = File(alpine.root, ExportImportCore.PROG_DIR.trim('/'))

    /** Runs the staging script in Alpine and returns the packages it collected, in order. */
    private fun stagePrograms(app: AppDef, alpine: Alpine, names: List<String>): List<ExportImportCore.Program> {
        Jobs.line("Collecting ${app.name}'s programs")
        val seen = mutableListOf<String>()
        val rc = alpine.run(ExportImportCore.stageScript(names), { line -> seen += line; Jobs.line(line) }, progress = true)
        if (rc != 0) throw IOException("Collecting ${app.name}'s programs failed (exit $rc)")
        val programs = seen.mapNotNull(ExportImportCore::progLine)
        if (programs.size != names.size) throw IOException("Not every package of ${app.name} was collected; the export stopped")
        return programs
    }

    /** The tar roots of [app]: its data folders, appdata and (with [library]) its library. */
    private fun exportRoots(app: AppDef, apps: Apps, alpine: Alpine, cfg: Config, library: Boolean): List<TarCore.Root> =
        apps.archiveRoots(app, cfg, alpine, library).map { TarCore.Root(it.name, it.dir, it.skip) }

    /** Writes [roots] as a `.tar.gz` to [partial], metadata first; the caller renames it into place. */
    private fun writeTar(app: AppDef, roots: List<TarCore.Root>, library: Boolean, programs: List<ExportImportCore.Program>?, partial: File, bytes: Long) {
        val meta = ExportImportCore.metaJson(app.id, app.name, Instant.now(), library, roots.map { it.prefix },
            programs?.let { ExportImportCore.Programs(System.getProperty("os.arch"), it) })
        var shown = 0L
        FileOutputStream(partial).use { out ->
            TarCore.writeGz(roots, out, ExportImportCore.META_NAME to meta.toString().toByteArray()) { done ->
                Jobs.reportBytes(done, bytes.takeIf { it > 0 }, JobProgressCore.PHASE_COPY)
                if (done - shown >= maxOf(bytes / 10, 64L shl 20)) { shown = done; Jobs.line("  ${mb(done)} of ${mb(bytes)}") }
            }
            out.flush()
            out.fd.sync()
        }
    }

    /** Bytes of regular files under [dir], skipping [skip] when set. */
    private fun folderBytes(dir: File, skip: File?): Long {
        var total = 0L
        val base = dir.toPath()
        if (!Files.exists(base, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return 0
        val skipPath = skip?.canonicalFile?.toPath()
        Files.walkFileTree(base, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun preVisitDirectory(dir: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (skipPath != null && dir != base && dir.toFile().canonicalFile.toPath() == skipPath) return java.nio.file.FileVisitResult.SKIP_SUBTREE
                return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (attrs.isRegularFile && !(skipPath != null && file.toFile().canonicalFile.toPath() == skipPath)) total += attrs.size()
                return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: java.nio.file.Path, exc: IOException) = java.nio.file.FileVisitResult.CONTINUE
        })
        return total
    }

    // --- import -----------------------------------------------------------------------------

    /**
     * Imports the `.tar.gz` at [file] into [module]: its metadata is checked against the module,
     * the tar's folders replace the module's data and — when the file carries programs — its
     * packages are put back with `apk add` at the exported versions. The module is installed
     * first when missing (its programs before its install script, so nothing is re-downloaded)
     * and kept off until the data is in place. [pause] stops only this module while its files are
     * replaced. [staged] means [file] is a temporary upload and is deleted afterwards.
     * Runs on the installer thread.
     */
    fun importFrom(module: String, file: File, staged: Boolean, pause: (AppDef, () -> Unit) -> Unit,
                    install: (AppDef) -> Unit, enable: (AppDef) -> Unit) {
        val paths = Paths(ctx)
        val apps = Apps(ctx, paths)
        val alpine = Alpine(ctx, paths)
        val cfg = Config(ctx)
        val app = apps.catalog.firstOrNull { it.id == module }
        Jobs.begin("Importing ${app?.name ?: module}", app?.name)
        running = true
        val error = try {
            if (app == null) throw IOException("There is no module called $module")
            val meta = FileInputStream(file).use { ExportImportCore.parseMeta(TarCore.readMetadata(it)) }
            ExportImportCore.checkMeta(meta, module, app.data.size, apps.libraryDir(app, cfg, alpine) != null)?.let { throw IOException(it) }
            val arch = Oci.archFor(paths.libDir)
            if (app.arches.isNotEmpty() && arch !in app.arches) throw IOException("${app.name} isn't available for this phone's CPU ($arch)")
            val programs = meta!!.programs
            if (programs != null && programs.packages.isNotEmpty()) {
                val phoneArch = System.getProperty("os.arch")
                if (programs.arch != phoneArch) {
                    throw IOException("The programs in this export were captured on a ${programs.arch} phone and this phone is $phoneArch; export again without them or import on a matching phone")
                }
            }
            val fresh = !apps.isInstalled(app)
            val room = paths.root.usableSpace - (256L shl 20)
            if (file.length() > room) throw IOException("Not enough space on this phone: the file is ${mb(file.length())} and ${mb(room)} is free")
            val restoreProgs = programs != null && programs.packages.isNotEmpty()
            try {
                if (restoreProgs) {
                    Jobs.line("Restoring ${app.name}'s programs: " + programs.packages.joinToString(", ") { "${it.name} ${it.version}" })
                    FileInputStream(file).use { TarCore.extractPrefixed(it, ExportImportCore.PROG_ROOT, programDir(alpine)) }
                    if (fresh) {
                        // Before the install script, so its `apk add` finds the packages already there.
                        alpine.ensure(Jobs::line)
                        installPrograms(app, alpine)
                    }
                }
                if (fresh) { Jobs.line("Installing ${app.name} first"); install(app) }
                val roots = apps.archiveRoots(app, cfg, alpine, meta.library)
                Jobs.line("Replacing ${app.name}'s data with ${file.name} (${mb(file.length())})")
                pause(app) {
                    try {
                        // An installed module keeps running until now: its packages change under a stop.
                        if (restoreProgs && !fresh) installPrograms(app, alpine)
                        // Replace the settings and database; a library is merged, never emptied.
                        for (p in app.data) alpine.removeGuest(p)
                        val lib = apps.libraryDir(app, cfg, alpine)?.canonicalFile
                        apps.dataDir(app).listFiles().orEmpty().filter { lib == null || it.canonicalFile != lib }.forEach(alpine::removeGuestHost)
                        val byName = roots.associateBy { it.name }
                        FileInputStream(file).use { TarCore.unpackInto(it, byName.mapValues { it.value.dir }) }
                    } catch (e: Exception) {
                        throw IOException(e.message ?: e.toString())
                    }
                }
                if (fresh) enable(app)
                Jobs.line("${app.name} imported")
                null
            } finally {
                if (restoreProgs) runCatching { alpine.removeGuestHost(programDir(alpine)) }
            }
        } catch (e: Exception) {
            e.message ?: e.toString()
        } finally {
            if (staged) runCatching { file.delete() }
            running = false
        }
        Jobs.finish(error)
    }

    /** Installs the .apk files the export staged in Alpine's program folder, keeping apk's database consistent. */
    private fun installPrograms(app: AppDef, alpine: Alpine) {
        val rc = alpine.run("apk add --allow-untrusted ${ExportImportCore.PROG_DIR}/*.apk", Jobs::line, progress = true)
        if (rc != 0) throw IOException("apk add of ${app.name}'s exported programs exited with $rc")
    }

    private fun mb(bytes: Long) = if (bytes >= 1L shl 30) "%.1f GB".format(java.util.Locale.ROOT, bytes / 1073741824.0) else "${(bytes shr 20).coerceAtLeast(if (bytes > 0) 1 else 0)} MB"

    private fun encode(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** Staged uploads older than a day are leftovers of a job that never ran; drop them. */
    private fun cleanStaged() {
        val dir = File(ctx.filesDir, "imports")
        dir.listFiles()?.forEach { f -> if (System.currentTimeMillis() - f.lastModified() > 86_400_000L) f.delete() }
    }

    /**
     * Builds the export of [app] into a temp file and streams it to the browser as a download.
     * The module is stopped only while the temp file is written; the copy to the client runs with
     * the module back up, and the temp file is deleted when the connection ends.
     */
    private fun download(app: AppDef, library: Boolean, programs: Boolean): Response {
        val paths = Paths(ctx)
        val apps = Apps(ctx, paths)
        val alpine = Alpine(ctx, paths)
        val cfg = Config(ctx)
        var roots = exportRoots(app, apps, alpine, cfg, library)
        var staged: List<ExportImportCore.Program>? = null
        if (programs) {
            val names = ExportImportCore.programsOf(app.update.kind, app.update.packages)
                ?: return Response.error(409, "${app.name}'s programs are not Alpine packages, so there is nothing to export")
            staged = try {
                stagePrograms(app, alpine, names)
            } catch (e: Exception) {
                runCatching { alpine.removeGuestHost(programDir(alpine)) }
                return Response.error(502, e.message ?: e.toString())
            }
            roots += TarCore.Root(ExportImportCore.PROG_ROOT, programDir(alpine))
        }
        val bytes = roots.sumOf { folderBytes(it.dir, it.skip) }
        if (!ExportImportCore.hasRoom(ExportImportCore.estimate(bytes), ctx.cacheDir.usableSpace)) {
            return Response.error(507, "Not enough space on this phone to build the export: it needs about ${mb(ExportImportCore.estimate(bytes))}")
        }
        val temp = File(ctx.cacheDir, "export-${app.id}-${System.currentTimeMillis()}.tar.gz")
        val error = try {
            ServerService.withModuleStopped(app) { writeTar(app, roots, library, staged, temp, bytes) }
            null
        } catch (e: Exception) {
            temp.delete()
            e.message ?: e.toString()
        } finally {
            if (staged != null) runCatching { alpine.removeGuestHost(programDir(alpine)) }
        }
        if (error != null) return Response.error(409, error)
        val name = ExportImportCore.fileName(app.id, Instant.now())
        return Response(
            200, ByteArray(0), "application/gzip",
            mapOf("Content-Disposition" to "attachment; filename*=UTF-8''" + encode(name)),
            stream = { out -> FileInputStream(temp).use { it.copyTo(out) } },
            length = temp.length(),
            onClose = { temp.delete() },
        )
    }

    // --- the dashboard's endpoints -----------------------------------------------------------

    private fun json(): JSONObject {
        val apps = Apps(ctx, Paths(ctx))
        val all = targets()
        val granted = Storage.hasAccess(ctx)
        return JSONObject()
            .put("names", JSONObject().also { n -> apps.catalog.forEach { n.put(it.id, it.name) } })
            .put("modules", JSONArray(apps.installed().map { JSONObject().put("id", it.id).put("name", it.name).put("library", it.storagePath != null)
                .put("programs", ExportImportCore.programsOf(it.update.kind, it.update.packages) != null) }))
            .put("volumes", JSONArray(all.map { t ->
                JSONObject().put("label", t.label).put("path", t.root.path).put("removable", t.volume.removable)
                    .put("free", t.root.freeSpace).put("needsAccess", Storage.needsAccess(t.volume) && !granted)
            }))
            .put("folder", ExportImportCore.FOLDER).put("ext", ExportImportCore.EXT)
            .put("metaName", ExportImportCore.META_NAME).put("format", ExportImportCore.FORMAT)
            .put("running", running)
    }

    fun handle(r: Request, seg: List<String>): Response {
        return when {
            r.method == "GET" && seg.isEmpty() -> Response.json(json())
            r.method == "GET" && seg == listOf("files") -> {
                val module = r.query["module"].orEmpty()
                if (!ExportImportCore.validModuleId(module)) return Response.error(400, "Pick a module")
                val dest = r.query["destination"].orEmpty()
                if (dest.isEmpty()) return Response.json(JSONObject().put("files", JSONArray()))
                val dir = try { ExportImportCore.exportDir(destinationFor(dest), module) } catch (e: IOException) { return Response.error(409, e.message ?: "The destination isn't available") }
                // Each file's metadata is its first tar entry, so reading it is cheap; the import
                // dialog shows what the file holds before asking to confirm.
                val base = try { dir.canonicalFile } catch (_: Exception) { dir }
                Response.json(JSONObject().put("files", JSONArray(ExportImportCore.list(dir, module).map { e ->
                    val meta = runCatching { FileInputStream(File(base, e.name)).use { ExportImportCore.parseMeta(TarCore.readMetadata(it)) } }.getOrNull()
                    val programs: List<ExportImportCore.Program> = meta?.programs?.packages.orEmpty()
                    JSONObject().put("name", e.name).put("time", e.time.toEpochMilli()).put("bytes", e.bytes)
                        .put("library", meta?.library ?: false)
                        .put("programs", JSONArray(programs.map { p -> JSONObject().put("name", p.name).put("version", p.version) }))
                })))
            }
            r.method == "GET" && seg == listOf("download") -> {
                val module = r.query["module"].orEmpty()
                val apps = Apps(ctx, Paths(ctx))
                val app = apps.catalog.firstOrNull { it.id == module } ?: return Response.error(404, "There is no module called $module")
                if (!apps.isInstalled(app)) return Response.error(409, "${app.name} isn't installed")
                download(app, r.query["library"] == "1", r.query["programs"] == "1")
            }
            r.method == "POST" && seg == listOf("export") -> {
                val o = r.json()
                val module = o.optString("module")
                val apps = Apps(ctx, Paths(ctx))
                val app = apps.catalog.firstOrNull { it.id == module } ?: return Response.error(404, "There is no module called $module")
                if (!apps.isInstalled(app)) return Response.error(409, "${app.name} isn't installed")
                val destination = o.optString("destination")
                if (destination.isEmpty()) return Response.error(400, "Pick where to save the export")
                try { destinationFor(destination) } catch (e: IOException) { return Response.error(409, e.message ?: "The destination isn't available") }
                if (Jobs.running) return Response.error(409, "Another job is running; wait for it to finish")
                ServerService.exportModule(ctx, module, o.optBoolean("library"), o.optBoolean("programs"), destination)
                Response.ok()
            }
            r.method == "POST" && seg == listOf("import") -> {
                val module = r.query["module"].orEmpty()
                val apps = Apps(ctx, Paths(ctx))
                val app = apps.catalog.firstOrNull { it.id == module } ?: return Response.error(404, "There is no module called $module")
                if (!ExportImportCore.confirms(r.query["confirm"], app.name)) return Response.error(400, "Type the module's name to confirm")
                if (Jobs.running) return Response.error(409, "Another job is running; wait for it to finish")
                // The upload is streamed to a staged file first; the job checks its metadata and refuses anything that doesn't fit.
                cleanStaged()
                val staged = File(File(ctx.filesDir, "imports"), "upload-${System.currentTimeMillis()}.tar.gz")
                staged.parentFile!!.mkdirs()
                try {
                    if (!r.bodyTo(FileOutputStream(staged))) throw IOException("The upload did not finish")
                } catch (e: Exception) {
                    staged.delete()
                    return Response.error(400, e.message ?: "The upload could not be read")
                }
                ServerService.importModule(ctx, module, staged.path, true)
                Response.ok()
            }
            r.method == "POST" && seg == listOf("import-file") -> {
                val o = r.json()
                val module = o.optString("module")
                val apps = Apps(ctx, Paths(ctx))
                val app = apps.catalog.firstOrNull { it.id == module } ?: return Response.error(404, "There is no module called $module")
                if (!ExportImportCore.confirms(o.optString("confirm"), app.name)) return Response.error(400, "Type the module's name to confirm")
                val destination = o.optString("destination")
                if (destination.isEmpty()) return Response.error(400, "Pick where the exports are kept")
                if (Jobs.running) return Response.error(409, "Another job is running; wait for it to finish")
                val dir = try { ExportImportCore.exportDir(destinationFor(destination), module) } catch (e: IOException) { return Response.error(409, e.message ?: "The destination isn't available") }
                val file = ExportImportCore.importSource(dir, module, o.optString("file")) ?: return Response.error(404, "That export isn't in the folder")
                ServerService.importModule(ctx, module, file.path, false)
                Response.ok()
            }
            else -> Response.error(404, "no such endpoint")
        }
    }
}