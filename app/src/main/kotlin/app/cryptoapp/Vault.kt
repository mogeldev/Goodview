package app.cryptoapp

import com.google.common.io.BaseEncoding
import com.google.gson.JsonParser
import org.cryptomator.cryptolib.api.AuthenticationFailedException
import org.cryptomator.cryptolib.api.Cryptor
import org.cryptomator.cryptolib.api.CryptorProvider
import org.cryptomator.cryptolib.common.DecryptingReadableByteChannel
import org.cryptomator.cryptolib.common.MasterkeyFileAccess
import java.io.File
import java.io.InterruptedIOException
import java.nio.channels.Channels
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** [ref] is the directory ID for folders, the remote path of the encrypted file for files. [size]: cleartext bytes, -1 unknown. */
class VEntry(val name: String, val isDir: Boolean, val ref: String, val size: Long = -1)

/** Read-only Cryptomator vault, format 8 (SIV_GCM and SIV_CTRMAC). */
class Vault(private val remote: Remote, private val root: String, password: String) {
    private val cryptor: Cryptor
    // folders and long names cost extra round trips each, so list() resolves 8 at a time; threads start on first use
    private val pool = Executors.newFixedThreadPool(8)

    init {
        val jwt = read(p(root, "vault.cryptomator")).trim().split('.')
        require(jwt.size == 3) { "vault.cryptomator is not a valid JWT" }
        fun json(part: String) = JsonParser.parseString(String(Base64.getUrlDecoder().decode(part))).asJsonObject
        val header = json(jwt[0])
        val kid = header["kid"]?.asString.orEmpty()
        require(kid.startsWith("masterkeyfile:")) { "Only password vaults are supported (key \"$kid\" looks like Cryptomator Hub)" }
        val key = remote.open(p(root, kid.removePrefix("masterkeyfile:"))).use {
            MasterkeyFileAccess(ByteArray(0), SecureRandom()).load(it, password)
        }
        // vault.cryptomator is signed with the raw masterkey: a server that edits the settings is caught here
        val alg = mapOf("HS256" to "HmacSHA256", "HS384" to "HmacSHA384", "HS512" to "HmacSHA512")[header["alg"]?.asString]
            ?: throw IllegalArgumentException("Unsupported vault.cryptomator signature algorithm ${header["alg"]}")
        val sig = Mac.getInstance(alg).apply { init(SecretKeySpec(key.encoded, alg)) }.doFinal("${jwt[0]}.${jwt[1]}".toByteArray())
        require(MessageDigest.isEqual(sig, Base64.getUrlDecoder().decode(jwt[2]))) { "vault.cryptomator signature is invalid: the file was changed" }

        val claims = json(jwt[1])
        val format = claims["format"]?.asInt
        require(format == 8) { "Unsupported vault format $format (only 8 is supported)" }
        val scheme = CryptorProvider.Scheme.valueOf(claims["cipherCombo"].asString)
        cryptor = CryptorProvider.forScheme(scheme).provide(key, SecureRandom())
    }

    private fun p(vararg s: String) = s.filter { it.isNotEmpty() }.joinToString("/")

    private fun read(path: String) = remote.open(path).use { it.readBytes().decodeToString() }

    /**
     * Lists the folder with directory ID [dirId] ("" = vault root).
     * Entries that are not vault entries (e.g. the dirid.c9r backup) are skipped; I/O errors are thrown.
     */
    fun list(dirId: String): List<VEntry> {
        val h = cryptor.fileNameCryptor().hashDirectoryId(dirId)
        val dir = p(root, "d", h.take(2), h.drop(2))
        val futures = remote.list(dir).map { e -> pool.submit(Callable { resolve(dir, dirId, e) }) }
        try {
            return futures.mapNotNull { f -> try { f.get() } catch (x: ExecutionException) { throw x.cause ?: x } }
        } finally {
            futures.forEach { it.cancel(true) } // after an error, stop fetching the rest (no-op for finished ones)
        }
    }

    private fun resolve(dir: String, dirId: String, e: Entry): VEntry? {
        val c9s = e.name.endsWith(".c9s")
        if (!c9s && !e.name.endsWith(".c9r")) return null
        val base = p(dir, e.name)
        val inner = if (c9s || e.isDir) remote.list(base) else emptyList()
        val innerNames = inner.map { it.name }
        // shortened names keep the full encrypted name in name.c9s
        val enc = if (c9s) read(p(base, "name.c9s")) else e.name
        val name = try {
            cryptor.fileNameCryptor().decryptFilename(BaseEncoding.base64Url(), enc.removeSuffix(".c9r"), dirId.toByteArray())
        } catch (x: AuthenticationFailedException) {
            return null
        } catch (x: IllegalArgumentException) { // not base64
            return null
        }
        return when {
            "dir.c9r" in innerNames -> VEntry(name, true, read(p(base, "dir.c9r")))
            c9s && "contents.c9r" in innerNames -> VEntry(name, false, p(base, "contents.c9r"), plainSize(inner.first { it.name == "contents.c9r" }.size))
            !c9s && !e.isDir -> VEntry(name, false, base, plainSize(e.size))
            else -> null // symlink
        }
    }

    /** Cleartext size from the stored size: minus the file header and each chunk's overhead. -1 if unknown or invalid. */
    private fun plainSize(stored: Long): Long = try {
        cryptor.fileContentCryptor().cleartextSize(stored - cryptor.fileHeaderCryptor().headerSize())
    } catch (x: IllegalArgumentException) {
        -1
    }

    /**
     * Decrypts (and authenticates) the file at [ref] into [out], calling [progress] with the cleartext bytes written so far.
     * Stops with [InterruptedIOException] once [cancelled] is true.
     */
    fun decrypt(ref: String, out: File, progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }) {
        remote.open(ref).use { ins ->
            Channels.newInputStream(DecryptingReadableByteChannel(Channels.newChannel(ins), cryptor, true)).use { dec ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        if (cancelled()) throw InterruptedIOException("cancelled")
                        val n = dec.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        written += n
                        progress(written)
                    }
                }
            }
        }
    }

    fun close() { pool.shutdownNow(); cryptor.destroy(); remote.close() }
}
