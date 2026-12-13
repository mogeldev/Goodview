package app.cryptoapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress

class RemoteTest {
    @Test fun webDavUploadsNeverOverwrite() {
        val stored = HashMap<String, String>() // a tiny WebDAV server that honours If-None-Match like Nextcloud
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                val path = x.requestURI.path
                val code = when {
                    x.requestMethod == "PUT" && x.requestHeaders.getFirst("If-None-Match") == "*" && path in stored -> 412
                    x.requestMethod == "PUT" -> { stored[path] = x.requestBody.readBytes().decodeToString(); 201 }
                    x.requestMethod == "DELETE" -> if (stored.remove(path) != null) 204 else 404
                    else -> 405
                }
                x.sendResponseHeaders(code, -1); x.close()
            }
            start()
        }
        try {
            WebDav("http://127.0.0.1:${http.address.port}/dav/", "u", "p").use { dav ->
                dav.create("d/a.c9r") { it.write("first".toByteArray()) }
                assertEquals("first", stored["/dav/d/a.c9r"])
                val e = assertThrows(IOException::class.java) { dav.create("d/a.c9r") { it.write("second".toByteArray()) } }
                assertTrue(e.message!!.contains("already exists"))
                assertEquals("first", stored["/dav/d/a.c9r"])
                dav.delete("d/a.c9r", false)
                assertTrue(stored.isEmpty())
            }
        } finally { http.stop(0) }
    }

    private fun parse(xml: String, self: String) =
        parsePropfind(xml.byteInputStream(), self.split('/').filter { it.isNotEmpty() }).map { it.name to it.isDir }

    @Test fun parsesNextcloudStyle() {
        val xml = """<?xml version="1.0"?>
            <d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">
              <d:response><d:href>/remote.php/dav/files/u/My%20Vault/d/AB/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
              <d:response><d:href>/remote.php/dav/files/u/My%20Vault/d/AB/abc%3D%3D.c9r</d:href>
                <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>1234</d:getcontentlength></d:prop></d:propstat></d:response>
              <d:response><d:href>/remote.php/dav/files/u/My%20Vault/d/AB/sub.c9r/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
            </d:multistatus>"""
        assertEquals(listOf("abc==.c9r" to false, "sub.c9r" to true), parse(xml, "remote.php/dav/files/u/My Vault/d/AB"))
        assertEquals(1234L, parsePropfind(xml.byteInputStream(), "remote.php/dav/files/u/My Vault/d/AB".split('/')).first().size)
    }

    @Test fun parsesApacheStyleWithFullUrlsAndUnencodedSpace() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
            <multistatus xmlns="DAV:">
              <response><href>http://nas:8080/dav/v/</href>
                <propstat><prop><resourcetype><collection/></resourcetype></prop></propstat></response>
              <response><href>http://nas:8080/dav/v/my file.c9r</href>
                <propstat><prop><resourcetype/></prop></propstat></response>
            </multistatus>"""
        assertEquals(listOf("my file.c9r" to false), parse(xml, "dav/v"))
    }

    @Test fun allowsPlainHttpOnlyForLocalHosts() {
        listOf("192.168.1.5", "10.0.0.2", "172.20.1.1", "127.0.0.1", "100.100.1.1", "nas", "nas.local", "fd00::1", "::1")
            .forEach { assertTrue(it, isLocalHost(it)) }
        listOf("example.com", "10.example.com", "172.32.0.1", "8.8.8.8", "fdroid.org")
            .forEach { assertFalse(it, isLocalHost(it)) }
    }
}
