package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.time.Instant

/**
 * [ExportImportCore]: export names and listing, import metadata checks, destination rules.
 * Pure JVM; the tar bytes themselves are covered by [TarCoreTest].
 */
class ExportImportCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    // --- names ---

    @Test fun namesUseUtcWithoutColonsAndRoundTrip() {
        val t = Instant.parse("2026-12-16T03:04:05Z")
        val name = ExportImportCore.fileName("jellyfin", t)
        assertEquals("jellyfin-20261216T030405Z.tar.gz", name)
        assertFalse(':' in name)
        assertEquals(t, ExportImportCore.parseName(name, "jellyfin"))
    }

    @Test fun fractionsAreDropped() {
        assertEquals("a-20260101T000001Z.tar.gz", ExportImportCore.fileName("a", Instant.parse("2026-01-01T00:00:01.987Z")))
    }

    @Test fun lookalikesDoNotParse() {
        for (n in listOf("jellyfin-20261316T030405Z.tar.gz", "jellyfin-20261216T030405Z.tar.gz.partial", "jellyfin-20261216T030405Z.tgz",
            "jellyfin-20261216T030405.tar.gz", "xjellyfin-20261216T030405Z.tar.gz", "jellyfin-20261216T030405Z.tar.gz.bak",
            "jellyfin-2026-12-16.tar.gz", "jellyfin-20261216T240000Z.tar.gz", "Jellyfin-20261216T030405Z.tar.gz")) assertNull(n, ExportImportCore.parseName(n, "jellyfin"))
        assertNull(ExportImportCore.parseName("sonarr-4k-20261216T030405Z.tar.gz", "sonarr"))
        assertNotNull(ExportImportCore.parseName("sonarr-4k-20261216T030405Z.tar.gz", "sonarr-4k"))
        assertNull(ExportImportCore.parseName("jellyfin-20261216T030405Z.tar.gz", "../jellyfin"))
    }

    @Test fun partialNames() {
        val t = Instant.parse("2026-12-16T03:04:05Z")
        assertTrue(ExportImportCore.isPartial(ExportImportCore.partialName("a", t), "a"))
        assertFalse(ExportImportCore.isPartial(ExportImportCore.fileName("a", t), "a"))
        assertFalse(ExportImportCore.isPartial(ExportImportCore.partialName("a", t), "b"))
        assertFalse(ExportImportCore.isPartial("notes.partial", "a"))
    }

    // --- listing ---

    @Test fun listShowsOnlyOurFilesNewestFirst() {
        val dir = tmp.newFolder("exports")
        val t1 = Instant.parse("2026-12-16T03:04:05Z")
        val t2 = Instant.parse("2026-12-17T03:04:05Z")
        File(dir, ExportImportCore.fileName("jellyfin", t1)).writeText("a")
        File(dir, ExportImportCore.fileName("jellyfin", t2)).writeText("bb")
        File(dir, "notes.txt").writeText("x")
        File(dir, ExportImportCore.fileName("sonarr", t2)).writeText("y")
        File(dir, ExportImportCore.fileName("jellyfin", t1).removeSuffix(".tar.gz")).mkdirs() // a folder with a lookalike name
        val list = ExportImportCore.list(dir, "jellyfin")
        assertEquals(listOf(t2, t1), list.map { it.time })
        assertEquals(listOf(2L, 1L), list.map { it.bytes })
        assertTrue(ExportImportCore.list(dir, "../jellyfin").isEmpty())
    }

    @Test fun importSourceRejectsPathsAndUnknownNames() {
        val dir = tmp.newFolder("exports2")
        val t = Instant.parse("2026-12-16T03:04:05Z")
        val name = ExportImportCore.fileName("jellyfin", t)
        File(dir, name).writeText("a")
        assertNotNull(ExportImportCore.importSource(dir, "jellyfin", name))
        assertNull(ExportImportCore.importSource(dir, "jellyfin", "../exports2/$name"))
        assertNull(ExportImportCore.importSource(dir, "jellyfin", "sub/$name"))
        assertNull(ExportImportCore.importSource(dir, "jellyfin", "notes.txt"))
        assertNull(ExportImportCore.importSource(dir, "sonarr", name))
    }

    // --- metadata ---

    private fun meta(module: String = "jellyfin", roots: List<String> = listOf("data0", "appdata")) =
        ExportImportCore.parseMeta(ExportImportCore.metaJson(module, "Jellyfin", Instant.parse("2026-12-16T03:04:05Z"), false, roots).toString())

    @Test fun metaRoundTrips() {
        val m = meta()
        assertNotNull(m)
        assertEquals("jellyfin", m!!.module)
        assertEquals("Jellyfin", m.name)
        assertEquals(Instant.parse("2026-12-16T03:04:05Z"), m.at)
        assertFalse(m.library)
        assertEquals(setOf("data0", "appdata"), m.roots)
    }

    @Test fun malformedMetaIsNull() {
        assertNull(ExportImportCore.parseMeta(null))
        assertNull(ExportImportCore.parseMeta(""))
        assertNull(ExportImportCore.parseMeta("not json"))
        assertNull(ExportImportCore.parseMeta("""{"format":2,"module":"jellyfin","roots":[]}""")) // unknown format
        assertNull(ExportImportCore.parseMeta("""{"format":1,"module":"../etc","roots":[]}""")) // bad module id
        assertNull(ExportImportCore.parseMeta("""{"format":1,"module":"","roots":[]}"""))
    }

    @Test fun checkMetaRejectsForeignOrIllFittingExports() {
        // A missing marker is refused outright.
        assertNotNull(ExportImportCore.checkMeta(null, "jellyfin", 1, false))
        // The right module with fitting roots passes.
        assertNull(ExportImportCore.checkMeta(meta(), "jellyfin", 1, false))
        // Another module's export is refused.
        assertNotNull(ExportImportCore.checkMeta(meta("sonarr"), "jellyfin", 1, false))
        // Roots the module cannot hold are refused.
        assertNotNull(ExportImportCore.checkMeta(meta(roots = listOf("data0", "data1", "appdata")), "jellyfin", 1, false))
        assertNotNull(ExportImportCore.checkMeta(meta(roots = listOf("data0", "appdata", "library")), "jellyfin", 1, false))
        // The same export fits a module that does have a library.
        assertNull(ExportImportCore.checkMeta(meta(roots = listOf("data0", "appdata", "library")), "jellyfin", 1, true))
    }

    // --- confirmation ---

    @Test fun confirmsOnlyExactNames() {
        assertTrue(ExportImportCore.confirms("Jellyfin", "jellyfin"))
        assertTrue(ExportImportCore.confirms(" jellyfin ", "jellyfin"))
        assertFalse(ExportImportCore.confirms("sonarr", "jellyfin"))
        assertFalse(ExportImportCore.confirms(null, "jellyfin"))
        assertFalse(ExportImportCore.confirms("", "jellyfin"))
        assertFalse(ExportImportCore.confirms("jellyfin", ""))
    }

    // --- destination and space ---

    @Test fun destinationMustBeInsideAKnownRoot() {
        val root = tmp.newFolder("drive")
        val inside = File(root, "Homedroid exports")
        assertTrue(ExportImportCore.destination(inside.path, listOf(root)).isSuccess)
        assertTrue(ExportImportCore.destination(root.path, listOf(root)).isSuccess)
        assertTrue(ExportImportCore.destination(inside.path + "/../exports", listOf(root)).isSuccess)
        assertTrue(ExportImportCore.destination("/nowhere/at/all", listOf(root)).isFailure)
        assertTrue(ExportImportCore.destination("", listOf(root)).isFailure)
        assertTrue(ExportImportCore.destination("relative/path", listOf(root)).isFailure)
        assertTrue(ExportImportCore.destination("/etc", listOf(root)).isFailure)
    }

    @Test fun isInsideResolvesLinks() {
        val parent = tmp.newFolder("parent")
        val child = File(parent, "child").apply { mkdirs() }
        assertTrue(ExportImportCore.isInside(child, parent))
        assertTrue(ExportImportCore.isInside(parent, parent))
        val link = File(parent, "link").apply { Files.createSymbolicLink(toPath(), parent.toPath()) }
        assertTrue(ExportImportCore.isInside(link, parent)) // resolves to the parent itself
        assertFalse(ExportImportCore.isInside(tmp.root, child))
    }

    @Test fun spaceChecks() {
        assertTrue(ExportImportCore.hasRoom(ExportImportCore.estimate(1_000_000L), 2_000_000_000L))
        assertFalse(ExportImportCore.hasRoom(ExportImportCore.estimate(1_000_000L), 1_000_000L))
        // The estimate always leaves headroom over the raw bytes.
        assertTrue(ExportImportCore.estimate(1_000_000L) > 1_000_000L)
    }

    @Test fun exportDirLivesUnderTheFolder() {
        val dest = tmp.newFolder("dest")
        val dir = ExportImportCore.exportDir(dest, "jellyfin")
        assertEquals(File(File(dest, "Homedroid exports"), "jellyfin"), dir)
    }
}