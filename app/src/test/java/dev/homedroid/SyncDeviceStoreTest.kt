package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The engine device-id exchange store: persistence, lenient loading, idempotent sets. */
class SyncDeviceStoreTest {
    @Rule @JvmField val tmp = TemporaryFolder()

    @Test fun aMissingOrCorruptFileLoadsAsEmpty() {
        assertEquals(emptyMap<String, String>(), Sync.DeviceStore(File(tmp.root, "never.json")).get())
        val corrupt = tmp.newFile("corrupt.json").apply { writeText("nope") }
        assertEquals(emptyMap<String, String>(), Sync.DeviceStore(corrupt).get())
    }

    @Test fun setsPersistAndReload() {
        val file = File(tmp.root, "devices.json")
        Sync.DeviceStore(file).set("phoneA", "DEV-AAAA")
        Sync.DeviceStore(file).set("phoneB", "DEV-BBBB")
        val reopened = Sync.DeviceStore(file).get()
        assertEquals(mapOf("phoneA" to "DEV-AAAA", "phoneB" to "DEV-BBBB"), reopened)
    }

    @Test fun settingTheSameIdAgainChangesNothing() {
        val file = File(tmp.root, "devices.json")
        val s = Sync.DeviceStore(file)
        s.set("phoneA", "DEV-AAAA")
        val before = file.readText()
        s.set("phoneA", "DEV-AAAA")
        assertEquals(before, file.readText()) // no rewrite, no churn
        assertEquals(mapOf("phoneA" to "DEV-AAAA"), s.get())
    }

    @Test fun emptyDeviceIdsAreDroppedOnLoad() {
        val file = tmp.newFile("devices.json").apply { writeText("""{"phoneA":"","phoneB":"DEV-B"}""") }
        assertEquals(mapOf("phoneB" to "DEV-B"), Sync.DeviceStore(file).get())
    }
}