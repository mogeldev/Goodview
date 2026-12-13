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
import java.io.OutputStream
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
    override fun create(path: String, write: (OutputStream) -> Unit) {
        val f = File(root, path)
        if (!f.createNewFile()) throw IOException("$path exists")
        f.outputStream().use(write)
    }
    override fun delete(path: String, isDir: Boolean) { check(File(root, path).deleteRecursively()) }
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
            openDoc = { id -> File(id).inputStream() },
            createDoc = { parent, name -> File(parent, name).outputStream() },
            deleteDoc = { id -> check(File(id).deleteRecursively()) })
        val v = Vault(tree, "", "pw")
        val top = v.list("").associateBy { it.name }
        assertEquals(setOf("photo.jpg", longName, "Sub"), top.keys)
        assertEquals("hello", read(v, top.getValue("photo.jpg")))
        assertEquals("video", read(v, v.list(top.getValue("Sub").ref).single()))
        val before = queries
        v.list("")
        assertTrue("known folders are not walked again", queries - before <= 4)
        assertThrows(java.io.FileNotFoundException::class.java) { tree.open("d/nope") }

        val added = v.add("", "new.jpg", "fresh".byteInputStream())
        assertEquals("fresh", read(v, v.list("").first { it.name == "new.jpg" }))
        v.delete(added)
        v.delete(top.getValue(longName))
        assertEquals(setOf("photo.jpg", "Sub"), v.list("").map { it.name }.toSet())
    }

    @Test fun addsAndDeletesFiles() {
        val root = makeVault(CryptorProvider.Scheme.SIV_GCM)
        val v = Vault(LocalRemote(root), "", "pw")
        val subId = v.list("").first { it.name == "Sub" }.ref
        val big = ByteArray(100_000) { it.toByte() } // more than one 32 KiB chunk
        val added = v.add(subId, "new.mp4", big.inputStream())
        assertEquals(big.size.toLong(), added.size)
        val listed = v.list(subId).first { it.name == "new.mp4" }
        assertEquals(big.size.toLong(), listed.size)
        assertTrue(big.contentEquals(tmp.newFile().also { v.decrypt(listed.ref, it) }.readBytes()))
        assertThrows(IOException::class.java) { v.add(subId, "new.mp4", "again".byteInputStream()) }
        assertThrows(IOException::class.java) { v.add("", "y".repeat(200), "long".byteInputStream()) }
        assertEquals("Caf\u00e9.jpg", v.add("", "Cafe\u0301.jpg", "mac".byteInputStream()).name) // stored as Cryptomator does
        assertThrows(IOException::class.java) { v.add("", "Caf\u00e9.jpg", "twin".byteInputStream()) }

        v.delete(listed)
        v.delete(v.list("").first { it.name == longName }) // its .c9s folder goes too
        assertEquals(setOf("clip.mp4"), v.list(subId).map { it.name }.toSet())
        assertEquals(setOf("photo.jpg", "Sub", "Caf\u00e9.jpg"), v.list("").map { it.name }.toSet())
    }

    @Test fun aFailedAddLeavesNoFileBehind() {
        val root = makeVault(CryptorProvider.Scheme.SIV_GCM)
        val v = Vault(LocalRemote(root), "", "pw")
        val before = root.walk().count()
        val broken = object : InputStream() {
            var n = 0
            override fun read() = if (n++ < 50_000) 1 else throw IOException("picked file went away")
        }
        assertThrows(IOException::class.java) { v.add("", "half.mp4", broken) }
        assertEquals(before, root.walk().count())
        assertEquals(setOf("photo.jpg", longName, "Sub"), v.list("").map { it.name }.toSet())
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
