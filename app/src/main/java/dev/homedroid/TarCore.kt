package dev.homedroid

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * A minimal tar reader and writer for [ExportImport]: exports are plain `.tar.gz` files any
 * computer can open. No Android imports; tested in [TarCoreTest].
 *
 * Only what module data needs: regular files, directories and symlinks (kept as links, never
 * followed — proot stores hard links as symlinks with absolute targets). Extraction refuses any
 * entry whose path escapes the destination folder or passes through a symlinked directory, the
 * same rules as [AppArchive].
 */
object TarCore {
    private const val BLOCK = 512
    private const val NAME_LEN = 100
    private const val PREFIX_LEN = 155

    /** One tar entry. [mtime] is seconds since the epoch; [size] is the body length in bytes. */
    sealed class Entry(val name: String) {
        class Dir(name: String) : Entry(name)
        class File(name: String, val size: Long, val mtime: Long, val mode: Int = -1) : Entry(name)
        class Link(name: String, val target: String) : Entry(name)
    }

    /** A folder to write under [prefix] inside the tar; [skip] is one nested path to leave out. */
    class Root(val prefix: String, val dir: File, val skip: File? = null)

    // ---- writing ---------------------------------------------------------------------------

    /** Writes [roots] gzipped to [out]. Each entry is prefixed with its root name inside the tar. */
    fun writeGz(roots: List<Root>, out: OutputStream, meta: Pair<String, ByteArray>? = null, progress: (Long) -> Unit = {}) {
        GZIPOutputStream(out).use { gz -> write(roots, gz, meta, progress) }
    }

    /** Writes [roots] as tar blocks on [out], one padded entry per file, dir or symlink. [meta] goes first, at the top level. */
    fun write(roots: List<Root>, out: OutputStream, meta: Pair<String, ByteArray>? = null, progress: (Long) -> Unit = {}) {
        val tar = DataOutputStream(out.buffered(1 shl 16))
        var sent = 0L
        meta?.let { (name, bytes) ->
            header(tar, name, '0', mode = 0b110_100_100, size = bytes.size.toLong(), mtime = System.currentTimeMillis() / 1000)
            tar.write(bytes)
            val pad = (-bytes.size % BLOCK).toInt()
            if (pad > 0) tar.write(ByteArray(pad))
        }
        for (root in roots) {
            // A module may never have created one of its folders (e.g. appdata/ for an app that
            // keeps no secret and no library): there is nothing to archive, so skip it, exactly
            // like AppArchive.walk does for a cluster move. A path that exists but is not a
            // directory is still an error worth reporting.
            if (!Files.exists(root.dir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            require(root.dir.isDirectory) { "not a directory: ${root.dir}" }
            walk(root) { name, path, attrs ->
                val entryName = if (root.prefix.isEmpty()) name else "${root.prefix}/$name"
                when {
                    attrs.isSymbolicLink -> header(tar, entryName, '2', linkText = Files.readSymbolicLink(path).toString())
                    attrs.isDirectory -> {
                        // Directory entries have size 0 and no body block.
                        header(tar, entryName, '5', mode = rwxrwxrwx(), mtime = attrs.lastModifiedTime().toMillis() / 1000)
                    }
                    attrs.isRegularFile -> {
                        val size = attrs.size()
                        header(tar, entryName, '0', mode = mode(path), size = size, mtime = attrs.lastModifiedTime().toMillis() / 1000)
                        Files.newInputStream(path).use { input ->
                            var left = size
                            while (left > 0) {
                                val chunk = ByteArray(minOf(left, 1 shl 16).toInt())
                                val n = input.read(chunk)
                                if (n < 0) throw IOException("file shrank while exporting: $entryName")
                                tar.write(chunk, 0, n)
                                left -= n
                                sent += n
                                progress(sent)
                            }
                        }
                        val pad = (-size % BLOCK).toInt()
                        if (pad > 0) tar.write(ByteArray(pad))
                    }
                }
            }
        }
        tar.write(ByteArray(2 * BLOCK)) // end-of-archive marker: two zero blocks
        tar.flush()
    }

    /** One 512-byte ustar header plus its body (link target or empty); callers write the body bytes. */
    private fun header(
        tar: DataOutputStream, name: String, type: Char, mode: Int = rwxrwxrwx(),
        size: Long = 0, mtime: Long = 0, linkText: String? = null,
    ) {
        val h = ByteArray(BLOCK)
        fun put(field: String, at: Int) {
            val bytes = field.toByteArray(Charsets.US_ASCII)
            require(bytes.size <= BLOCK - at) { "tar field too long: $field" }
            System.arraycopy(bytes, 0, h, at, bytes.size)
        }
        // Long names split across the ustar prefix (head) and name (tail) fields.
        val nameBytes = name.toByteArray(Charsets.US_ASCII)
        if (nameBytes.size <= NAME_LEN) put(name, 0)
        else {
            val cut = name.lastIndexOf('/', NAME_LEN - 1)
            require(cut in 1 until NAME_LEN) { "tar entry name too long: $name" }
            val tail = name.substring(cut + 1)
            require(tail.toByteArray(Charsets.US_ASCII).size <= NAME_LEN && name.substring(0, cut).toByteArray(Charsets.US_ASCII).size <= PREFIX_LEN) {
                "tar entry name too long: $name"
            }
            put(tail, 0)
            put(name.substring(0, cut), 345)
        }
        writeOctal(h, 100, mode.toLong(), 8)
        writeOctal(h, 108, 0, 8) // uid
        writeOctal(h, 116, 0, 8) // gid
        writeOctal(h, 124, if (type == '5') 0 else size, 12)
        writeOctal(h, 136, mtime, 12)
        h[156] = type.code.toByte()
        linkText?.let { put(it, 157) }
        put("ustar\u000000", 257)
        writeOctal(h, 148, checksum(h).toLong(), 8) // computed with the checksum field read as spaces (POSIX rule)
        tar.write(h)
    }

    /** Sum of the header bytes with the checksum field (148..155) treated as eight spaces. */
    private fun checksum(h: ByteArray): Int {
        var sum = 0
        for (i in h.indices) sum += if (i in 148..155) 0x20 else h[i].toInt() and 0xFF
        return sum
    }

    private fun verifyChecksum(h: ByteArray) {
        val stored = readOctal(h, 148, 8)
        var sum = 8 * 0x20 // the checksum field counts as eight spaces (POSIX rule)
        for (i in h.indices) if (i !in 148..155) sum += h[i].toInt() and 0xFF
        if (sum.toLong() != stored && sum.toLong() - 8 * 0x20 != stored) throw IOException("bad tar header checksum")
    }

    /** Writes [value] as zero-padded octal with a trailing NUL, [digits] wide. */
    private fun writeOctal(h: ByteArray, at: Int, value: Long, digits: Int) {
        require(value >= 0) { "negative tar field" }
        val text = value.toString(8).padStart(digits - 1, '0')
        require(text.length < digits) { "tar octal overflow at $at" }
        System.arraycopy(text.toByteArray(), 0, h, at, text.length)
        h[at + text.length] = 0
    }

    private fun rwxrwxrwx(): Int = 0b111_111_111

    private fun mode(path: Path): Int = try {
        Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).sumOf { 1 shl (8 - it.ordinal) }
    } catch (_: Exception) { -1 }

    /** Best-effort permission restore; ignored where the filesystem has no POSIX permissions. */
    private fun setMode(target: Path, mode: Int) {
        if (mode < 0) return
        try {
            Files.setPosixFilePermissions(
                target, PosixFilePermission.values().filter { mode and (1 shl (8 - it.ordinal)) != 0 }.toSet(),
            )
        } catch (_: Exception) {}
    }

    // ---- reading ---------------------------------------------------------------------------

    /**
     * Reads a tar stream, calling [each] for every entry with its content stream (valid until
     * [each] returns; skip it to pass over the body). Throws on anything malformed. Never touches
     * the filesystem — [unpack] adds path safety against a destination folder.
     */
    fun read(input: InputStream, each: (Entry, () -> InputStream) -> Unit) {
        val tar = DataInputStream(input.buffered(1 shl 16))
        val h = ByteArray(BLOCK)
        while (true) {
            tar.readFully(h)
            if (h.all { it == 0.toByte() }) return // end-of-archive marker
            verifyChecksum(h)
            val name = cstring(h, 0, NAME_LEN)
            val prefix = cstring(h, 345, PREFIX_LEN)
            val fullName = if (prefix.isEmpty()) name else "$prefix/$name"
            val type = h[156].toInt().toChar()
            val size = readOctal(h, 124, 12)
            val mtime = readOctal(h, 136, 12)
            val mode = readOctal(h, 100, 8).toInt()
            val entry = when (type) {
                '5' -> Entry.Dir(fullName)
                '0', '\u0000' -> Entry.File(fullName, size, mtime, mode)
                '2' -> Entry.Link(fullName, cstring(h, 157, 100))
                else -> throw IOException("unsupported tar entry type '$type' in $fullName")
            }
            if (entry is Entry.File) {
                val pad = (-size % BLOCK).toInt()
                var paddingSkipped = false
                var drained = false
                fun skipPadding() {
                    if (!paddingSkipped && pad > 0) { tar.skip(pad.toLong()); paddingSkipped = true }
                }
                val stream = object : InputStream() {
                    var left = size
                    override fun read(): Int {
                        if (left <= 0) { skipPadding(); return -1 }
                        left--
                        return tar.read()
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (left <= 0) { skipPadding(); return -1 }
                        val n = tar.read(b, off, minOf(len, left.toInt()))
                        if (n >= 0) left -= n
                        return n
                    }
                    override fun available() = minOf(left, Int.MAX_VALUE.toLong()).toInt()
                    override fun close() {
                        drained = true
                        var skip = left
                        while (skip > 0) {
                            val n = tar.skip(minOf(skip, Int.MAX_VALUE.toLong()))
                            if (n <= 0) break
                            skip -= n
                        }
                        left = 0
                        skipPadding()
                    }
                }
                each(entry) { stream }
                // Whatever the callback left unread (or never opened), drain so the next header lines up.
                if (!drained) {
                    var skip = stream.available().toLong()
                    while (skip > 0) {
                        val n = tar.skip(minOf(skip, Int.MAX_VALUE.toLong()))
                        if (n <= 0) break
                        skip -= n
                    }
                    skipPadding()
                }
            } else each(entry) { throw IOException("body stream requested for a non-file entry") }
        }
    }

    /**
     * Extracts a `.tar.gz` stream into [dest], creating regular files, directories and symlinks
     * whose paths stay inside [dest]. Existing content is replaced by the caller before unpacking.
     * Refuses tars with no entries (a plain gzip of one file is not a tar).
     */
    fun unpack(gzip: InputStream, dest: Path) {
        val base = dest.toRealPath()
        var entries = 0
        read(GZIPInputStream(gzip.buffered(1 shl 16))) { entry, body ->
            entries++
            val target = resolveSafely(base, entry.name)
            when (entry) {
                is Entry.Dir -> Files.createDirectories(target)
                is Entry.Link -> {
                    Files.deleteIfExists(target)
                    Files.createSymbolicLink(target, java.nio.file.Paths.get(entry.target))
                }
                is Entry.File -> {
                    Files.createDirectories(target.parent)
                    Files.deleteIfExists(target)
                    body().use { input -> Files.newOutputStream(target).use { input.copyTo(it) } }
                    setMode(target, entry.mode)
                    if (entry.mtime > 0) Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.fromMillis(entry.mtime * 1000))
                }
            }
        }
        if (entries == 0) throw IOException("empty tar")
    }

    /**
     * Extracts a `.tar.gz` into the folders of [roots], keyed by the root prefix each entry
     * carries ("data0/...", "appdata/...", "library/..."). Entries outside every root, entries
     * with `..`, and entries passing through a symlinked folder are refused; the metadata file
     * ([ExportImportCore.META_NAME]) is skipped. Existing content is replaced by the caller.
     */
    fun unpackInto(gzip: InputStream, roots: Map<String, java.io.File>, progress: (Long) -> Unit = {}) {
        var written = 0L
        read(GZIPInputStream(gzip.buffered(1 shl 16))) { entry, body ->
            val parts = entry.name.split('/')
            if (parts[0] == ExportImportCore.META_NAME && parts.size == 1) return@read // our own marker, not module data
            val root = roots[parts[0]] ?: throw IOException("unexpected data in archive: ${parts[0]}")
            val base = root.toPath()
            var target = base
            for (part in parts.drop(1)) {
                if (part.isEmpty() || part == "." || part == ".." || '\u0000' in part) throw IOException("bad path in archive: ${entry.name}")
                if (Files.isSymbolicLink(target)) throw IOException("archive writes through a link: ${entry.name}")
                target = target.resolve(part)
            }
            when (entry) {
                is Entry.Dir -> Files.createDirectories(target)
                is Entry.Link -> {
                    target.parent?.let(Files::createDirectories)
                    Files.deleteIfExists(target)
                    Files.createSymbolicLink(target, java.nio.file.Paths.get(entry.target))
                }
                is Entry.File -> {
                    Files.createDirectories(target.parent)
                    Files.deleteIfExists(target)
                    body().use { input -> Files.newOutputStream(target).use { input.copyTo(it) } }
                    setMode(target, entry.mode)
                    if (entry.mtime > 0) Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.fromMillis(entry.mtime * 1000))
                    written += entry.size
                    progress(written)
                }
            }
        }
    }

    /**
     * Extracts only the entries under [prefix] (the prefix is stripped) into [dest], creating the
     * folder when missing. Same safety rules as [unpackInto]: no `..`, no writing through a link.
     * Entries outside the prefix are skipped; used by [ExportImport] to restore the programs.
     */
    fun extractPrefixed(gzip: InputStream, prefix: String, dest: File, progress: (Long) -> Unit = {}) {
        var written = 0L
        val base = dest.toPath()
        Files.createDirectories(base)
        read(GZIPInputStream(gzip.buffered(1 shl 16))) { entry, body ->
            if (!entry.name.startsWith("$prefix/")) return@read
            val target = resolveSafely(base, entry.name.removePrefix("$prefix/"))
            when (entry) {
                is Entry.Dir -> Files.createDirectories(target)
                is Entry.Link -> {
                    target.parent?.let(Files::createDirectories)
                    Files.deleteIfExists(target)
                    Files.createSymbolicLink(target, java.nio.file.Paths.get(entry.target))
                }
                is Entry.File -> {
                    Files.createDirectories(target.parent)
                    Files.deleteIfExists(target)
                    body().use { input -> Files.newOutputStream(target).use { input.copyTo(it) } }
                    setMode(target, entry.mode)
                    if (entry.mtime > 0) Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.fromMillis(entry.mtime * 1000))
                    written += entry.size
                    progress(written)
                }
            }
        }
    }

    /** Reads the metadata file from a `.tar.gz` stream without extracting anything else. Stops at the first match. */
    fun readMetadata(gzip: InputStream, entryName: String = "homedroid-export.json"): String? {
        var result: String? = null
        try {
            read(GZIPInputStream(gzip.buffered(1 shl 16))) { entry, body ->
                if (result == null && entry is Entry.File && entry.name == entryName) {
                    result = body().use { it.readBytes().toString(Charsets.UTF_8) }
                    throw Found() // stop scanning: exports write the metadata first, and tars can be huge
                }
            }
        } catch (_: Found) {}
        return result
    }

    /** Internal signal to stop [read] early; never escapes [readMetadata]. */
    private class Found : RuntimeException()

    /** Joins [name] under [base], refusing absolute paths, `..` segments and symlinked folders. */
    fun resolveSafely(base: Path, name: String): Path {
        if (name.isEmpty() || name.startsWith("/")) throw IOException("tar entry with no path: $name")
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) throw IOException("tar entry with no path: $name")
        if (parts.any { it == ".." }) throw IOException("tar entry escapes the archive: $name")
        var path = base
        for ((i, part) in parts.withIndex()) {
            path = path.resolve(part)
            if (i < parts.size - 1 && Files.isSymbolicLink(path)) {
                throw IOException("tar entry passes through a symlink: $name")
            }
        }
        return path
    }

    private fun cstring(h: ByteArray, at: Int, len: Int): String {
        var end = at
        val stop = at + len
        while (end < stop && h[end] != 0.toByte()) end++
        return String(h, at, end - at, Charsets.US_ASCII)
    }

    private fun readOctal(h: ByteArray, at: Int, len: Int): Long {
        val text = cstring(h, at, len).trim()
        if (text.isEmpty()) return 0
        return text.toLongOrNull(radix = 8) ?: throw IOException("bad tar octal field")
    }

    private fun walk(root: Root, visit: (String, Path, BasicFileAttributes) -> Unit) {
        val base = root.dir.toPath()
        if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) return
        val skip = root.skip?.canonicalFile?.toPath()
        Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (skip != null && dir != base && dir.toFile().canonicalFile.toPath() == skip) return FileVisitResult.SKIP_SUBTREE
                if (dir != base) visit(relative(dir), dir, attrs) // the root itself is the prefix, not an entry
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (skip != null && file.toFile().canonicalFile.toPath() == skip) return FileVisitResult.CONTINUE
                visit(relative(file), file, attrs)
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                // Unreadable entries are skipped; exports must not fail on one odd file.
                return FileVisitResult.CONTINUE
            }
            private fun relative(p: Path) = if (p == base) "" else base.relativize(p).toString()
        })
    }
}