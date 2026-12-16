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
    fun trustFailsClosed() {
        val d = dir()
        val state = State(d)
        val k = key()
        assertNull(state.loadTrust(k))
        state.saveTrust(k, State.Trust("u1", mapOf("bob" to "fp1"), setOf("mb1")))
        val t = state.loadTrust(k)!!
        assertEquals(mapOf("bob" to "fp1"), t.pins)
        assertEquals(setOf("mb1"), t.signed)
        assertEquals("rw-------", perms(File(d, State.TRUST)))
        // damaged or another key: refused (thrown), never taken as empty
        try {
            state.loadTrust(key())
            fail("must fail closed")
        } catch (_: State.TrustDamaged) {
        }
        // a damaged copy is noted for the status page
        File(d, State.COPY).writeBytes(ByteArray(64))
        assertNull(state.loadCopy(k))
        assertTrue(state.copyProblem!!.contains("damaged"))
    }

    @Test
    fun stateFolderChecked() {
        val d = dir()
        Files.setPosixFilePermissions(d.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        State(d)
        assertEquals("rwx------", perms(d))
        Files.setPosixFilePermissions(d.toPath(), PosixFilePermissions.fromString("rwxrwx---"))
        try {
            State(d)
            fail("a group-writable folder is refused")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("writable by other users"))
        }
    }

    @Test
    fun forgetRemovesTheAccountsFiles() {
        val d = dir()
        val state = State(d)
        state.localPassword()
        val admin = state.adminPassword()
        state.chooseBooks(setOf("b"))
        File(d, State.MARKS).writeText("{}")
        state.saveTrust(key(), State.Trust("u", emptyMap(), emptySet()))
        state.forgetAccount(privateMode = true)
        for (f in listOf(State.PASSWORD, State.CONFIG, State.MARKS, State.TRUST)) assertFalse(f, File(d, f).exists())
        assertEquals(admin, state.adminPassword())
    }

    @Test
    fun tombstonesExpire() {
        val log = ChangeLog.fresh()
        val t0 = 1_000_000L
        log.advance(Fixtures.snapshot(Fixtures.anna, Fixtures.bert), t0)
        val t = log.token()
        log.advance(Fixtures.snapshot(Fixtures.anna), t0 + 1000)
        assertEquals(emptyList<String>() to listOf("o-bert.vcf"), log.changes(Fixtures.WORK, log.since(t)!!))
        log.expire(t0 + 1000 + ChangeLog.GONE_DAYS * 86_400_000L + 1)
        assertNull("older tokens are refused once the tombstone is gone", log.since(t))
        assertFalse(log.toJson().toString().contains("bert"))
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

    /** Security review M13 (Windows): the access list made for the state folder names this user only. Not run on Windows. */
    @Test
    fun ownerOnlyAccessList() {
        val d = dir()
        val lookup = d.toPath().fileSystem.userPrincipalLookupService
        val me = Files.getOwner(d.toPath())
        val dirList = State.ownerOnly(setOf(me), directory = true)
        assertEquals(1, dirList.size)
        assertEquals(me, dirList[0].principal())
        assertEquals(java.nio.file.attribute.AclEntryType.ALLOW, dirList[0].type())
        assertEquals(setOf(java.nio.file.attribute.AclEntryFlag.FILE_INHERIT, java.nio.file.attribute.AclEntryFlag.DIRECTORY_INHERIT), dirList[0].flags())
        assertTrue(State.ownerOnly(setOf(me), directory = false)[0].flags().isEmpty())
        // who else a list lets in
        val other = runCatching { lookup.lookupPrincipalByName("root") }.getOrNull()?.takeIf { it != me } ?: return
        val open = dirList + java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.ALLOW).setPrincipal(other)
            .setPermissions(java.nio.file.attribute.AclEntryPermission.READ_DATA).build()
        assertEquals(listOf(other.name), State.strangers(open, setOf(me)))
        assertTrue(State.strangers(dirList, setOf(me)).isEmpty())
        // where there is no such list (this system), nothing happens
        State.restrictAcl(d)
    }
}
