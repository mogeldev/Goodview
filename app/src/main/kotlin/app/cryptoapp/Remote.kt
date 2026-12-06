package app.cryptoapp

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.EnumSet
import javax.xml.parsers.DocumentBuilderFactory

/** [size] is the stored (encrypted) size in bytes, 0 when the server does not say. */
class Entry(val name: String, val isDir: Boolean, val size: Long = 0)

/** Minimal read-only file access. Paths are '/'-separated and relative to the share / base URL; "" is the root. */
interface Remote : AutoCloseable {
    fun list(path: String): List<Entry>
    fun open(path: String): InputStream
}

private fun segs(p: String) = p.split('/').filter { it.isNotEmpty() }

/** Hosts where plain http is acceptable: loopback, private and Tailscale ranges, mDNS and single-label LAN names. */
internal fun isLocalHost(h: String): Boolean {
    val host = h.lowercase()
    if (':' in host) return host == "::1" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")
    if (Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(host))
        return Regex("""^(127|10)\.|^192\.168\.|^172\.(1[6-9]|2\d|3[01])\.|^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.""").containsMatchIn(host)
    return host == "localhost" || host.endsWith(".local") || '.' !in host
}

/** Parses a PROPFIND Depth:1 reply. [self] = decoded path segments of the listed folder, which the reply also contains. */
internal fun parsePropfind(xml: InputStream, self: List<String>): List<Entry> {
    val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true; isExpandEntityReferences = false }
    try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Exception) {} // block XXE where supported
    val rs = f.newDocumentBuilder().parse(xml).getElementsByTagNameNS("DAV:", "response")
    return (0 until rs.length).mapNotNull { i ->
        val r = rs.item(i) as Element
        val href = r.getElementsByTagNameNS("DAV:", "href").item(0)?.textContent?.trim() ?: return@mapNotNull null
        val s = segs(URI(href.replace(" ", "%20")).path) // some servers send unencoded spaces
        val size = r.getElementsByTagNameNS("DAV:", "getcontentlength").item(0)?.textContent?.trim()?.toLongOrNull() ?: 0
        if (s == self || s.isEmpty()) null else Entry(s.last(), r.getElementsByTagNameNS("DAV:", "collection").length > 0, size)
    }
}

// shortcut: preemptive Basic auth only (no Digest/NTLM), upgrade if a server needs it
class WebDav(base: String, user: String, pass: String) : Remote {
    private val root = base.toHttpUrl()
    private val auth = if (user.isEmpty()) null else Credentials.basic(user, pass)
    private val http = OkHttpClient()

    init {
        require(root.isHttps || isLocalHost(root.host)) {
            "Plain http:// would send your password unencrypted. Use https://, or a local network address."
        }
    }

    private fun url(path: String, dir: Boolean): HttpUrl = root.newBuilder().apply {
        // base URL may end in "/" (empty last segment): drop it before appending
        if (root.pathSegments.last().isEmpty()) removePathSegment(root.pathSegments.size - 1)
        segs(path).forEach(::addPathSegment)
        if (dir) addPathSegment("")
    }.build()

    private fun request(url: HttpUrl) = Request.Builder().url(url).apply { auth?.let { header("Authorization", it) } }

    override fun list(path: String): List<Entry> {
        val u = url(path, true)
        val body = """<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/></prop></propfind>"""
            .toRequestBody("application/xml".toMediaType())
        val req = request(u).method("PROPFIND", body).header("Depth", "1").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("WebDAV ${r.code} for /$path")
            return parsePropfind(r.body.byteStream(), u.pathSegments.filter { it.isNotEmpty() })
        }
    }

    override fun open(path: String): InputStream {
        val r = http.newCall(request(url(path, false)).build()).execute()
        if (!r.isSuccessful) { r.close(); throw IOException("WebDAV ${r.code} for /$path") }
        return r.body.byteStream() // closing the stream releases the response
    }

    override fun close() { http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }
}

class Smb(host: String, share: String, user: String, pass: String) : Remote {
    private val client = SMBClient()
    private val disk: DiskShare

    init {
        try {
            // no username = guest; an empty-user context makes smbj crash deriving keys from a null session key
            val auth = if (user.isEmpty()) AuthenticationContext.guest() else AuthenticationContext(user, pass.toCharArray(), "")
            val session = client.connect(host).authenticate(auth)
            disk = session.connectShare(share) as DiskShare
        } catch (t: Throwable) {
            client.close() // wrong password etc.: don't leak the connection threads
            throw t
        }
    }

    private fun p(path: String) = path.replace('/', '\\')

    override fun list(path: String): List<Entry> = disk.list(p(path))
        .filter { it.fileName != "." && it.fileName != ".." }
        .map { Entry(it.fileName, it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L, it.endOfFile) }

    override fun open(path: String): InputStream {
        val f = disk.openFile(p(path), EnumSet.of(AccessMask.GENERIC_READ), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)
        return object : FilterInputStream(f.inputStream) {
            override fun close() { super.close(); f.close() }
        }
    }

    override fun close() = client.close()
}
