package app.cryptoapp

import com.google.common.io.BaseEncoding
import org.cryptomator.cryptolib.api.CryptorProvider
import org.cryptomator.cryptolib.api.InvalidPassphraseException
import org.cryptomator.cryptolib.api.Masterkey
import org.cryptomator.cryptolib.common.EncryptingWritableByteChannel
import org.cryptomator.cryptolib.common.MasterkeyFileAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class LocalRemote(private val root: File) : Remote {
    override fun list(path: String) = File(root, path).listFiles()!!.map { Entry(it.name, it.isDirectory, it.length()) }
    override fun open(path: String): InputStream = File(root, path).inputStream()
    override fun close() {}
}

class VaultTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rng = SecureRandom()
    private val b64 = BaseEncoding.base64Url()
    private val longName = "x".repeat(200) + ".gif"

    /** Writes a vault the way Cryptomator does: photo.jpg, a long-named file (.c9s) and folder Sub containing clip.mp4. */
    private fun makeVault(scheme: CryptorProvider.Scheme, kid: String = "masterkeyfile:masterkey.cryptomator"): File {
        val root = tmp.newFolder()
        val key = Masterkey.generate(rng)
        MasterkeyFileAccess(ByteArray(0), rng).persist(key, File(root, "masterkey.cryptomator").toPath(), "pw")
        val b = Base64.getUrlEncoder().withoutPadding()
        val header = """{"kid":"$kid","typ":"JWT","alg":"HS256"}"""
        val payload = """{"format":8,"cipherCombo":"$scheme","shorteningThreshold":220}"""
        val signed = b.encodeToString(header.toByteArray()) + "." + b.encodeToString(payload.toByteArray())
        val sig = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key.encoded, "HmacSHA256")) }.doFinal(signed.toByteArray())
        File(root, "vault.cryptomator").writeText(signed + "." + b.encodeToString(sig))

        val c = CryptorProvider.forScheme(scheme).provide(key, rng)
        fun dirOf(id: String) = c.fileNameCryptor().hashDirectoryId(id).let { File(root, "d/${it.take(2)}/${it.drop(2)}") }.apply { mkdirs() }
        fun enc(name: String, parentId: String) = c.fileNameCryptor().encryptFilename(b64, name, parentId.toByteArray()) + ".c9r"
        fun write(f: File, text: String) = EncryptingWritableByteChannel(FileOutputStream(f).channel, c).use { it.write(ByteBuffer.wrap(text.toByteArray())) }

        val top = dirOf("")
        write(File(top, enc("photo.jpg", "")), "hello")

        val longEnc = enc(longName, "")
        check(longEnc.length > 220)
        val c9s = File(top, b64.encode(MessageDigest.getInstance("SHA-1").digest(longEnc.toByteArray())) + ".c9s").apply { mkdirs() }
        File(c9s, "name.c9s").writeText(longEnc)
        write(File(c9s, "contents.c9r"), "long")

        val subId = UUID.randomUUID().toString()
        File(top, enc("Sub", "")).apply { mkdirs() }.resolve("dir.c9r").writeText(subId)
        write(File(dirOf(subId), enc("clip.mp4", subId)), "video")

        File(top, "dirid.c9r").writeText("backup") // real vaults have this; it is not an entry
        return root
    }

    private fun read(v: Vault, e: VEntry) = tmp.newFile().also { v.decrypt(e.ref, it) }.readText()

    @Test fun readsBothCipherCombos() {
        for (scheme in CryptorProvider.Scheme.values()) {
            val v = Vault(LocalRemote(makeVault(scheme)), "", "pw")
            val top = v.list("").associateBy { it.name }
            assertEquals(setOf("photo.jpg", longName, "Sub"), top.keys)
            assertEquals("hello", read(v, top.getValue("photo.jpg")))
            assertEquals(5L, top.getValue("photo.jpg").size) // cleartext size, from the stored size alone
            assertEquals(4L, top.getValue(longName).size)
            assertEquals("long", read(v, top.getValue(longName)))
            assertTrue(top.getValue("Sub").isDir)
            val sub = v.list(top.getValue("Sub").ref).single()
            assertEquals("clip.mp4", sub.name)
            assertEquals("video", read(v, sub))
        }
    }

    @Test fun rejectsWrongPassword() {
        val root = makeVault(CryptorProvider.Scheme.SIV_GCM)
        assertThrows(InvalidPassphraseException::class.java) { Vault(LocalRemote(root), "", "nope") }
    }

    @Test fun rejectsTamperedVaultFile() {
        val root = makeVault(CryptorProvider.Scheme.SIV_GCM)
        val f = File(root, "vault.cryptomator")
        val (h, p, s) = f.readText().split('.')
        val evil = Base64.getUrlEncoder().withoutPadding().encodeToString(
            String(Base64.getUrlDecoder().decode(p)).replace("SIV_GCM", "SIV_CTRMAC").toByteArray())
        f.writeText("$h.$evil.$s")
        val e = assertThrows(IllegalArgumentException::class.java) { Vault(LocalRemote(root), "", "pw") }
        assertTrue(e.message!!.contains("signature"))
    }

    @Test fun rejectsHubVaultWithClearMessage() {
        val root = makeVault(CryptorProvider.Scheme.SIV_GCM, kid = "hub+https://hub.example.com/api/vaults/1")
        val e = assertThrows(IllegalArgumentException::class.java) { Vault(LocalRemote(root), "", "pw") }
        assertTrue(e.message!!.contains("Hub"))
    }

    @Test fun stopsDecryptWhenCancelled() {
        val v = Vault(LocalRemote(makeVault(CryptorProvider.Scheme.SIV_GCM)), "", "pw")
        val photo = v.list("").first { it.name == "photo.jpg" }
        assertThrows(InterruptedIOException::class.java) { v.decrypt(photo.ref, tmp.newFile()) { true } }
    }

    @Test fun reportsDecryptProgressUpToTheCleartextSize() {
        val v = Vault(LocalRemote(makeVault(CryptorProvider.Scheme.SIV_GCM)), "", "pw")
        val photo = v.list("").first { it.name == "photo.jpg" }
        var last = 0L
        v.decrypt(photo.ref, tmp.newFile(), progress = { last = it })
        assertEquals(photo.size, last) // the percentage the viewer shows ends at 100
    }

    @Test fun readsAVaultInAPickedPhoneFolder() {
        // stand-in for Android's document ids: a file's absolute path; counts folder queries
        val root = makeVault(CryptorProvider.Scheme.SIV_GCM)
        var queries = 0
        val tree = DocTree(root.absolutePath,
            children = { id -> queries++; File(id).listFiles()!!.map { DocTree.Doc(it.absolutePath, it.name, it.isDirectory, it.length()) } },
            openDoc = { id -> File(id).inputStream() })
        val v = Vault(tree, "", "pw")
        val top = v.list("").associateBy { it.name }
        assertEquals(setOf("photo.jpg", longName, "Sub"), top.keys)
        assertEquals("hello", read(v, top.getValue("photo.jpg")))
        assertEquals("video", read(v, v.list(top.getValue("Sub").ref).single()))
        val before = queries
        v.list("")
        assertTrue("known folders are not walked again", queries - before <= 4)
        assertThrows(java.io.FileNotFoundException::class.java) { tree.open("d/nope") }
    }

    @Test fun reportsIoErrorsInsteadOfHidingEntries() {
        val local = LocalRemote(makeVault(CryptorProvider.Scheme.SIV_GCM))
        val flaky = object : Remote by local {
            override fun open(path: String): InputStream =
                if (path.endsWith("dir.c9r")) throw IOException("timeout") else local.open(path)
        }
        val v = Vault(flaky, "", "pw")
        assertThrows(IOException::class.java) { v.list("") }
    }
}
