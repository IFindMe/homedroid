package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The hidden engine's command line, ports and config parsing — no Android, no process. */
class SyncEngineCoreTest {
    @Test fun commandRunsHeadlessWithItsOwnGuiAddress() {
        val cmd = SyncEngineCore.command("/data/lib/libsyncthing.so", "/data/sync-engine")
        assertEquals("/data/lib/libsyncthing.so", cmd[0])
        assertEquals("serve", cmd[1]) // v2 subcommand; a bare binary would open the wizard
        assertTrue(cmd.contains("--home=/data/sync-engine"))
        // The Supervisor owns restarts, the user never sees a wizard, and nothing checks for upgrades.
        assertTrue(cmd.contains("--no-browser"))
        assertTrue(cmd.contains("--no-restart"))
        assertTrue(cmd.contains("--no-upgrade"))
        // The GUI/API stays on loopback: the coordinator drives it, phones never reach it.
        assertTrue(cmd.contains("--gui-address=127.0.0.1:${SyncEngineCore.GUI_PORT}"))
    }

    @Test fun enginePortsNeverCollideWithTheSyncthingModule() {
        // The catalog's Syncthing module uses the defaults 8384 (GUI), 22000 (sync), 21027 (discovery).
        assertEquals(8385, SyncEngineCore.GUI_PORT)
        assertEquals(22001, SyncEngineCore.LISTEN_PORT)
        assertEquals(21028, SyncEngineCore.DISCOVERY_PORT)
    }

    @Test fun configOverridesKeepTheEngineOffTheInternet() {
        val o = SyncEngineCore.configOverrides()
        assertEquals("tcp://0.0.0.0:${SyncEngineCore.LISTEN_PORT}", o["listenAddress"])
        assertEquals("${SyncEngineCore.DISCOVERY_PORT}", o["localAnnouncePort"])
        // Zero telemetry: no global discovery, no relays, no upgrade checks, no browser.
        assertEquals("false", o["globalAnnounceEnabled"])
        assertEquals("false", o["relaysEnabled"])
        assertEquals("0", o["autoUpgradeIntervalH"])
        assertEquals("false", o["startBrowser"])
    }

    @Test fun apiKeyIsReadFromTheEngineConfig() {
        val xml = """
            <configuration version="52">
              <gui enabled="true">
                <apikey>CpKDMbyFyxJbunHu2gaPgxn7CiwNgpQn</apikey>
              </gui>
            </configuration>
        """.trimIndent()
        assertEquals("CpKDMbyFyxJbunHu2gaPgxn7CiwNgpQn", SyncEngineCore.apiKeyFromConfig(xml))
    }

    @Test fun missingOrEmptyApiKeyIsNull() {
        assertNull(SyncEngineCore.apiKeyFromConfig("<configuration version=\"52\"></configuration>"))
        assertNull(SyncEngineCore.apiKeyFromConfig("<gui><apikey>   </apikey></gui>"))
        assertFalse(Regex("<apikey>([^<]+)</apikey>").containsMatchIn("no key here"))
    }
}