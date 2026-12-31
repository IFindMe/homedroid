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

    @Test fun optionOverridesKeepTheEngineOffTheInternet() {
        // PUT /rest/config/options merges, so this partial body is the whole override. v2's field
        // is listenAddresses (a list), not v1's listenAddress string — getting that wrong is what
        // left the engine on the default port with relays on.
        val o = SyncEngineCore.optionOverrides()
        val addrs = o.getJSONArray("listenAddresses")
        assertEquals(1, addrs.length())
        assertEquals("tcp://0.0.0.0:${SyncEngineCore.LISTEN_PORT}", addrs.getString(0))
        assertEquals(SyncEngineCore.DISCOVERY_PORT, o.getInt("localAnnouncePort"))
        assertEquals("[ff12::8384]:${SyncEngineCore.DISCOVERY_PORT}", o.getString("localAnnounceMCAddr"))
        // Zero telemetry: no global discovery, no relays, no upgrade checks, no browser.
        assertFalse(o.getBoolean("globalAnnounceEnabled"))
        assertFalse(o.getBoolean("relaysEnabled"))
        assertEquals(0, o.getInt("autoUpgradeIntervalH"))
        assertFalse(o.getBoolean("startBrowser"))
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

    @Test fun ownerSendsAndReceivesReplicaOnlyReceives() {
        assertEquals("sendreceive", SyncEngineCore.folderType(true))
        assertEquals("receiveonly", SyncEngineCore.folderType(false))
    }

    @Test fun ownerFolderHasNoVersioningReplicaGetsTrash() {
        val owner = SyncEngineCore.folderJson("vaultwarden", "Vaultwarden", "/data/appdata/vaultwarden", true, listOf("DEV1"))
        assertFalse(owner.has("versioning")) // the owner keeps its full disk for data
        val replica = SyncEngineCore.folderJson("vaultwarden", "Vaultwarden", "/data/appdata/vaultwarden", false, listOf("DEV1"))
        val v = replica.getJSONObject("versioning")
        assertEquals("staggered", v.getString("type"))
        assertEquals(SyncEngineCore.VERSIONING_KEEP, v.getJSONObject("params").getString("keep"))
    }

    @Test fun folderJsonCarriesIdLabelPathTypeAndDevices() {
        val f = SyncEngineCore.folderJson("jellyfin", "Jellyfin", "/data/appdata/jellyfin", true, listOf("DEV1", "DEV2"))
        assertEquals("homedroid-jellyfin", f.getString("id"))
        assertEquals("Homedroid sync: Jellyfin", f.getString("label"))
        assertEquals("/data/appdata/jellyfin", f.getString("path"))
        assertEquals("sendreceive", f.getString("type"))
        assertEquals(2, f.getJSONArray("devices").length())
        assertEquals("DEV1", f.getJSONArray("devices").getJSONObject(0).getString("deviceID"))
        assertEquals("DEV2", f.getJSONArray("devices").getJSONObject(1).getString("deviceID"))
        // An owner with no members shares to nobody but keeps the folder.
        assertEquals(0, SyncEngineCore.folderJson("m", "M", "/p", true, emptyList()).getJSONArray("devices").length())
    }

    @Test fun deviceJsonCarriesStaticAddresses() {
        val d = SyncEngineCore.deviceJson("DEVABC", "phone-2", listOf("tcp://10.0.0.5:22001"))
        assertEquals("DEVABC", d.getString("deviceID"))
        assertEquals("phone-2", d.getString("name"))
        assertEquals("tcp://10.0.0.5:22001", d.getJSONArray("addresses").getString(0))
    }

    @Test fun listenAddressUsesTheEngineSyncPort() {
        assertEquals("tcp://192.168.1.7:22001", SyncEngineCore.listenAddress("192.168.1.7"))
    }
}