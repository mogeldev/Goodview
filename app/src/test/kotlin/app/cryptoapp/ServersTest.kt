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

    @Test fun savedPasswordNeverFollowsAChangedConnection() {
        val old = Server("dav", "https://a/dav/", "me", "sealed")
        assertEquals("sealed", keptPass(old, old.copy(pass = ""), forget = false))
        assertEquals("", keptPass(old, old.copy(url = "https://b/dav/"), forget = false))
        assertEquals("", keptPass(old, old.copy(user = "you"), forget = false))
        assertEquals("", keptPass(old, old.copy(type = "smb"), forget = false))
        assertEquals("", keptPass(old, old, forget = true))
        assertEquals("", keptPass(null, old, forget = false))
    }

    @Test fun storesThePasswordOnlyWhenAsked() {
        val seal = { p: String -> "sealed:$p" }
        assertEquals("", passToSave(keep = false, typed = "pw", used = "pw", saved = "old", seal = seal))
        assertEquals("sealed:pw", passToSave(keep = true, typed = "pw", used = "pw", saved = "old", seal = seal))
        assertEquals("old", passToSave(keep = true, typed = "", used = "pw", saved = "old", seal = seal)) // saved one used as is
        assertEquals("", passToSave(keep = true, typed = "", used = "", saved = "", seal = seal)) // nothing to store
    }

    @Test fun savedServersRoundTrip() {
        val list = listOf(
            Server("dav", "https://h/dav/", "u", "sealed", listOf(VaultLink("", "A"), VaultLink("", "B/C"))),
            Server("smb", "nas", "", "", emptyList()),
            Server("local", "content://com.android.externalstorage.documents/tree/primary%3AVaults", vaults = listOf(VaultLink("", "")), title = "Vaults"),
        )
        assertEquals("Vaults", list[2].host)
        assertEquals("Phone", list[2].label)
        assertEquals(list, loadServers(serversJson(list)) { error("legacy keys must not be read") })
    }
}
