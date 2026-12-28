package dev.homedroid

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * [TarCore] round-trips, extraction safety and metadata handling. Pure JVM: no Android.
 */
class TarCoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun tree(vararg entries: Pair<String, String?>): File {
        // null value means "symlink to that target is not stored"; here value null = empty file
        val root = tmp.newFolder("src")
        for ((path, content) in entries) {
            val f = File(root, path)
            f.parentFile.mkdirs()
            f.writeText(content ?: "")
        }
        return root
    }

    private fun gzBytesOf(vararg roots: Pair<String, File>): ByteArray =
        gzBytesOfRoots(*roots.map { (prefix, dir) -> TarCore.Root(prefix, dir) }.toTypedArray())

    private fun gzBytesOfRoots(vararg roots: TarCore.Root): ByteArray {
        val out = ByteArrayOutputStream()
        TarCore.writeGz(roots.toList(), out)
        return out.toByteArray()
    }

    @Test
    fun roundTripsFilesDirsAndSymlinks() {
        val src = tmp.newFolder("data")
        File(src, "db").mkdirs()
        File(src, "db/main.sqlite").writeText("settings-and-rows")
        File(src, "top.txt").writeText("hello")
        Files.createSymbolicLink(src.toPath().resolve("link"), File(src, "top.txt").toPath())

        val out = tmp.newFolder("out")
        TarCore.unpack(ByteArrayInputStream(gzBytesOf("data" to src)), out.toPath())

        assertEquals("settings-and-rows", File(out, "data/db/main.sqlite").readText())
        assertEquals("hello", File(out, "data/top.txt").readText())
        val link = Files.readSymbolicLink(out.toPath().resolve("data/link"))
        assertEquals(File(src, "top.txt").toPath(), link)
    }

    @Test
    fun tarIsReadableByStandardTools() {
        val src = tree("a/b.txt" to "content")
        val bytes = gzBytesOf("mod" to src)
        // Gunzip + untar through the platform tools, exactly like a user on a PC would.
        val gz = File(tmp.root, "x.tar.gz").also { it.writeBytes(bytes) }
        val dir = tmp.newFolder("std")
        val p = ProcessBuilder("tar", "-xzf", gz.absolutePath, "-C", dir.absolutePath).redirectErrorStream(true).start()
        val output = p.inputStream.readBytes()
        assertEquals("tar exit ${p.waitFor()}: ${output.decodeToString()}", 0, p.waitFor())
        assertEquals("content", File(dir, "mod/a/b.txt").readText())
    }

    @Test
    fun longNamesUseTheUstarPrefixField() {
        val src = tmp.newFolder("deep")
        val longName = "a".repeat(90) + "/" + "b".repeat(60) + ".txt"
        val f = File(src, longName)
        f.parentFile.mkdirs()
        f.writeText("x")
        val out = tmp.newFolder("out2")
        TarCore.unpack(ByteArrayInputStream(gzBytesOf("mod" to src)), out.toPath())
        assertEquals("x", File(out, "mod/$longName").readText())
    }

    @Test
    fun refusesPathTraversal() {
        val out = tmp.newFolder("safe")
        // Hand-build a tar with an escaping entry: use write() output shape via a crafted stream.
        val bytes = maliciousTar("../escape.txt" to "bad")
        try {
            TarCore.unpack(ByteArrayInputStream(bytes), out.toPath())
            fail("expected refusal")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("escapes"))
        }
        assertFalse(File(out.parentFile, "escape.txt").exists())
    }

    @Test
    fun refusesAbsolutePaths() {
        val out = tmp.newFolder("safe2")
        val bytes = maliciousTar("/etc/evil.txt" to "bad")
        try {
            TarCore.unpack(ByteArrayInputStream(bytes), out.toPath())
            fail("expected refusal")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("no path"))
        }
    }

    @Test
    fun refusesEmptyGzippedFile() {
        // A gzip of one plain file is not a tar: no entries, must be refused.
        val out = tmp.newFolder("safe3")
        val gz = ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gz).use { it.write("just one file, no tar headers".toByteArray()) }
        var refused = false
        try {
            TarCore.unpack(ByteArrayInputStream(gz.toByteArray()), out.toPath())
        } catch (e: IOException) {
            refused = true
        }
        assertTrue("a plain gzipped file must not unpack as a tar", refused)
        assertEquals(0, out.list()!!.size)
    }

    @Test
    fun readMetadataFindsTheExportMarker() {
        // The export writes the metadata at the top level of the tar and module data under a prefix.
        val meta = tmp.newFolder("meta")
        File(meta, "homedroid-export.json").writeText(JSONObject().put("module", "jellyfin").toString())
        val src = tmp.newFolder("data")
        File(src, "other.txt").writeText("x")
        val out = ByteArrayOutputStream()
        TarCore.writeGz(listOf(TarCore.Root("", meta), TarCore.Root("jellyfin", src)), out)
        val json = TarCore.readMetadata(ByteArrayInputStream(out.toByteArray()))
        assertEquals("jellyfin", JSONObject(json!!).getString("module"))
        assertNull(TarCore.readMetadata(ByteArrayInputStream(gzBytesOf("x" to src))))
    }

    @Test
    fun skipsRootsThatWereNeverCreated() {
        // A module's appdata folder may not exist yet (Vaultwarden keeps no secret and no library);
        // the export must skip it like a cluster move does instead of failing on it.
        val src = tmp.newFolder("data")
        File(src, "db.sqlite").writeText("rows")
        val missing = File(tmp.root, "appdata/vaultwarden") // never created
        val bytes = gzBytesOfRoots(TarCore.Root("data0", src), TarCore.Root("appdata", missing))
        val out = tmp.newFolder("out5")
        TarCore.unpack(ByteArrayInputStream(bytes), out.toPath())
        assertEquals("rows", File(out, "data0/db.sqlite").readText())
        assertFalse(File(out, "appdata").exists())
        // A path that exists but is not a directory is still refused.
        val asFile = File(tmp.root, "appdata-file").also { it.writeText("x") }
        try {
            TarCore.writeGz(listOf(TarCore.Root("appdata", asFile)), ByteArrayOutputStream())
            fail("expected refusal")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not a directory"))
        }
    }

    @Test
    fun emptyDirectoryRoundTrips() {
        val src = tmp.newFolder("emptydir")
        File(src, "sub").mkdirs()
        val out = tmp.newFolder("out4")
        TarCore.unpack(ByteArrayInputStream(gzBytesOf("m" to src)), out.toPath())
        assertTrue(File(out, "m/sub").isDirectory)
    }

    @Test
    fun zeroLengthFileRoundTrips() {
        val src = tmp.newFolder("z")
        File(src, "empty.bin").writeText("")
        val out = tmp.newFolder("out5")
        TarCore.unpack(ByteArrayInputStream(gzBytesOf("m" to src)), out.toPath())
        assertTrue(File(out, "m/empty.bin").isFile)
        assertEquals(0L, File(out, "m/empty.bin").length())
    }

    @Test
    fun skipFileIsLeftOutOfTheArchive() {
        val src = tmp.newFolder("withskip")
        File(src, "keep.txt").writeText("keep")
        val nested = File(src, "lib"); nested.mkdirs()
        File(nested, "big.bin").writeText("x".repeat(100))
        val out = tmp.newFolder("out6")
        TarCore.unpack(ByteArrayInputStream(gzBytesOfRoots(TarCore.Root("m", src, nested))), out.toPath())
        assertEquals("keep", File(out, "m/keep.txt").readText())
        assertFalse(File(out, "m/lib").exists())
    }

    /** Builds a gzipped tar whose only entry is [name] with body [body], headers hand-made. */
    private fun maliciousTar(nameToBody: Pair<String, String>): ByteArray {
        val (name, body) = nameToBody
        val header = ByteArray(512)
        name.toByteArray().copyInto(header)
        val sizeStr = body.length.toString(8).padStart(11, '0')
        sizeStr.toByteArray().copyInto(header, 124)
        header[124 + sizeStr.length] = 0
        header[156] = '0'.code.toByte()
        "ustar\u000000".toByteArray().copyInto(header, 257)
        var sum = 0
        for (i in header.indices) sum += if (i in 148..155) 0x20 else header[i].toInt() and 0xFF
        val sumStr = sum.toString(8).padStart(7, '0')
        sumStr.toByteArray().copyInto(header, 148)
        header[155] = 0
        val padded = body.toByteArray().copyOf((body.length + 511) / 512 * 512)
        val tar = ByteArrayOutputStream().apply { write(header); write(padded); write(ByteArray(1024)) }
        val gz = ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gz).use { it.write(tar.toByteArray()) }
        return gz.toByteArray()
    }
}