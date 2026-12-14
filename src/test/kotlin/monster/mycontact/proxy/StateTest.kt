package monster.mycontact.proxy

import monster.mycontact.android.e2e.B64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class StateTest {
    private fun dir(): File = Files.createTempDirectory("monster-proxy-test").toFile().also { it.deleteOnExit() }
    private fun key() = ProxyKey.parse("mcp_abcdefgh12." + B64.url(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }))
    private fun perms(f: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath()))

    @Test
    fun keyFormat() {
        val k = key()
        assertEquals("abcdefgh12", k.id)
        assertTrue(k.loginKey.startsWith("abcdefgh12."))
        assertEquals(32, B64.dec(k.loginKey.substringAfter('.')).size)
        assertFalse("labels of its own", k.localKey.contentEquals(k.auth))
        for (bad in listOf("mcm_abcdefgh12." + "A".repeat(43), "mcp_short." + "A".repeat(43), "mcp_abcdefgh12." + "A".repeat(42), "")) {
            assertFalse(bad, ProxyKey.valid(bad))
        }
    }

    @Test
    fun localCopyIsSealed() {
        val d = dir()
        val state = State(d)
        val k = key()
        val snapshot = Fixtures.snapshot(Fixtures.anna, Fixtures.bert)
        val log = ChangeLog.fresh().also { it.advance(snapshot) }
        state.saveCopy(k, State.Copy(snapshot, log))
        val file = File(d, State.COPY)
        assertEquals("rw-------", perms(file))
        assertEquals("rwx------", perms(d))
        // nothing readable in the file
        val raw = String(Files.readAllBytes(file.toPath()), Charsets.ISO_8859_1)
        assertFalse(raw.contains("Anna") || raw.contains("5550123"))
        val back = state.loadCopy(k)!!
        assertEquals(snapshot.cards.map { it.etag }, back.snapshot.cards.map { it.etag })
        assertArrayEquals(byteArrayOf(9, 8, 7), back.snapshot.photos["p1"]!!.data)
        assertEquals(log.token(), back.log.token())
        // another key does not open it
        assertNull(state.loadCopy(key()))
        // a changed byte: refused, not served
        val bytes = Files.readAllBytes(file.toPath())
        bytes[bytes.size - 3] = (bytes[bytes.size - 3].toInt() xor 1).toByte()
        Files.write(file.toPath(), bytes)
        assertNull(state.loadCopy(k))
    }

    @Test
    fun secrets() {
        val d = dir()
        val state = State(d)
        val pw = state.localPassword()
        assertEquals(20, pw.length)
        assertEquals(pw, State(d).localPassword())
        assertEquals("rw-------", perms(File(d, State.PASSWORD)))
        assertNotEquals(pw, state.newLocalPassword())
        state.saveProxyKey("mcp_x")
        assertEquals("rw-------", perms(File(d, State.KEY)))
        state.deleteProxyKey()
        assertNull(state.proxyKey())
        state.chooseBooks(setOf("b"))
        assertEquals(setOf("b"), State(d).chosenBooks())
        state.chooseBooks(null)
        assertNull(state.chosenBooks())
    }

    @Test
    fun tokensSurviveARestart() {
        val log = ChangeLog.fresh()
        log.advance(Fixtures.snapshot(Fixtures.anna))
        val again = ChangeLog.fromJson(log.toJson())
        val t = again.token()
        assertEquals(log.token(), t)
        again.advance(Fixtures.snapshot(Fixtures.anna, Fixtures.carl))
        assertEquals(listOf("o-carl.vcf") to emptyList<String>(), again.changes(Fixtures.PERSONAL, again.since(t)!!))
        if (again.since("data:,mcp1-zzz-1") != null) fail("another epoch")
    }
}
