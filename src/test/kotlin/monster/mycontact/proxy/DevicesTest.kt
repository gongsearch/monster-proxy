package monster.mycontact.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class DevicesTest {
    private val dir = Files.createTempDirectory("monster-proxy-devices").toFile()

    @Test
    fun addCheckRevoke() {
        val devices = Devices(dir)
        val (phone, pw) = devices.add("Desk phone (reception)")
        val (laptop, pw2) = devices.add("Laptop")
        assertEquals(20, pw.length)
        assertTrue(pw != pw2)
        assertEquals(phone.id, devices.check(pw)!!.id)
        assertEquals(laptop.id, devices.check(pw2)!!.id)
        assertNull(devices.check("wrong"))
        assertNull(devices.check(""))
        // stored as hashes only, readable by the user only
        val file = File(dir, Devices.FILE)
        val text = file.readText()
        assertFalse(text.contains(pw) || text.contains(pw2))
        assertTrue(text.contains(Devices.hash(pw)))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        // another instance (the device-revoke command) and the running one see the same
        val other = Devices(dir)
        assertEquals(phone.id, other.check(pw)!!.id)
        assertTrue(other.revoke(phone.id))
        assertFalse(other.revoke(phone.id))
        Thread.sleep(20)
        File(dir, Devices.FILE).setLastModified(System.currentTimeMillis() + 2000)
        assertNull(devices.check(pw))
        assertNotNull(devices.check(pw2))
        assertEquals(listOf("Laptop"), devices.list().map { it.label })
        assertNotNull(devices.list()[0].lastUsed)
    }

    @Test
    fun labels() {
        val devices = Devices(dir)
        for (bad in listOf("", "   ", "<script>", "a".repeat(41), "x\ny")) {
            try {
                devices.add(bad)
                throw AssertionError("took $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals("Telefon Büro 2", devices.add("  Telefon Büro 2 ").first.label)
    }
}
