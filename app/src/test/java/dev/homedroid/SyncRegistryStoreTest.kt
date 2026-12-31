package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The registry's on-disk state: durable persistence, merges, claims and release, exercised
 * directly against a temp folder (the file seam is deliberately Context-free).
 */
class SyncRegistryStoreTest {
    @Rule @JvmField val tmp = TemporaryFolder()

    private fun newStore(name: String = "reg.json"): Pair<File, Sync.RegistryStore> {
        val f = tmp.newFile(name)
        return f to Sync.RegistryStore(f)
    }

    private fun rec(module: String, owner: String, epoch: Long) =
        SyncCore.Record(module, owner, epoch, owner, epoch * 1000)

    @Test fun aMissingOrCorruptFileLoadsAsEmpty() {
        val missing = Sync.RegistryStore(File(tmp.root, "never-written.json"))
        assertEquals(SyncCore.Registry(), missing.get())
        val corrupt = tmp.newFile("corrupt.json").apply { writeText("{not json") }
        assertEquals(SyncCore.Registry(), Sync.RegistryStore(corrupt).get())
    }

    @Test fun claimsPersistAndReload() {
        val (file, s1) = newStore()
        s1.claim("vaultwarden", "phoneA", now = 1000)
        s1.claim("jellyfin", "phoneA", now = 2000)
        // A second store over the same file (a server restart) sees the same registry.
        val reopened = Sync.RegistryStore(file)
        assertEquals("phoneA", reopened.get().owner("vaultwarden"))
        assertEquals(1L, reopened.get().epoch("vaultwarden"))
        assertEquals("phoneA", reopened.get().owner("jellyfin"))
    }

    @Test fun applyRemoteMergesPersistsAndReportsChanges() {
        val (file, s) = newStore()
        s.claim("m", "phoneA", now = 1)
        val incoming = SyncCore.Registry(mapOf("m" to rec("m", "phoneB", 2)))
        assertNotNull(s.applyRemote(incoming)) // something changed
        assertEquals("phoneB", s.get().owner("m"))
        assertEquals(2L, s.get().epoch("m"))
        // The same view again changes nothing.
        assertNull(s.applyRemote(incoming))
        // And it survived a reload from the same file.
        assertEquals("phoneB", Sync.RegistryStore(file).get().owner("m"))
    }

    @Test fun releaseDropsOnlyTheDepartedPhonesRecords() {
        val s = newStore().second
        s.claim("m1", "phoneGone", now = 1)
        s.claim("m2", "phoneA", now = 2)
        assertNotNull(s.release("phoneGone"))
        assertNull(s.get().record("m1"))
        assertEquals("phoneA", s.get().owner("m2"))
        assertNull(s.release("phoneGone")) // nothing left to release
    }

    @Test fun resetForgetsEverythingAfterLeaving() {
        val (file, s) = newStore()
        s.claim("m", "phoneA", now = 1)
        s.reset()
        assertEquals(SyncCore.Registry(), s.get())
        assertEquals(SyncCore.Registry(), Sync.RegistryStore(file).get())
    }
}
