package app.cryptoapp

import org.junit.Assert.assertEquals
import org.junit.Test

class ServersTest {
    @Test fun migratesTheOneConnectionOf1x() {
        val old = mapOf("type" to "smb", "server" to " nas ", "share" to "photos ", "user" to "me", "vaultPath" to "/A/Vault/", "pass" to "sealed")
        val s = loadServers(null, old::get).single()
        assertEquals(Server("smb", "nas", "me", "sealed", listOf(VaultLink("photos", "A/Vault"))), s)
        assertEquals("Vault", s.vaults.single().name)
    }

    @Test fun migratedWebDavKeepsNoShare() {
        // 1.x left an SMB share in the prefs after switching to WebDAV ("" type meant WebDAV)
        val old = mapOf("type" to "", "server" to "https://h/dav/", "share" to "stale", "vaultPath" to "")
        val s = loadServers(null, old::get).single()
        assertEquals(VaultLink("", ""), s.vaults.single())
        assertEquals("WebDAV", s.proto)
        assertEquals("h", s.host)
    }

    @Test fun nothingSavedMeansNoServers() {
        assertEquals(emptyList<Server>(), loadServers(null) { null })
    }

    @Test fun savedServersRoundTrip() {
        val list = listOf(
            Server("dav", "https://h/dav/", "u", "sealed", listOf(VaultLink("", "A"), VaultLink("", "B/C"))),
            Server("smb", "nas", "", "", emptyList()),
        )
        assertEquals(list, loadServers(serversJson(list)) { error("legacy keys must not be read") })
    }
}
