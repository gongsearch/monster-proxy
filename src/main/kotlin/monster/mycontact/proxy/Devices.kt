package monster.mycontact.proxy

import monster.mycontact.android.e2e.B64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Read passwords for the devices in the LAN (local-proxy-draft.md §5): each desk phone or computer gets its own,
 * shown once when it is added, revocable on its own. Kept in `devices.json` (0600) in the state folder, as
 * `HMAC-SHA256("monster-proxy:device", password)` only.
 *
 * Why a fast hash and not PBKDF2/scrypt: the passwords are made here (20 characters from 56, about 115 bits), never
 * chosen by a person, so there is nothing to guess offline even with the hash in hand; a slow hash would only cost
 * time on every request (CardDAV sends the password with each one, phones bind often) and give a LAN client a cheap
 * way to load the CPU. The fixed HMAC key only separates these hashes from any other use of SHA-256.
 *
 * The file is read again when it changed (the `device-add` / `device-revoke` commands work on a running proxy).
 */
class Devices(private val dir: File) {

    class Device(val id: String, val label: String, val created: Long, val hash: String, @Volatile var lastUsed: Long?) {
        fun toJson(): JSONObject = JSONObject().put("id", id).put("label", label).put("created", created).put("hash", hash)
            .put("lastUsed", lastUsed ?: JSONObject.NULL)
    }

    private val file = File(dir, FILE)
    private var devices: List<Device> = emptyList()
    private var loadedStamp = -1L

    @Synchronized
    fun list(): List<Device> {
        reload()
        return devices
    }

    /** A new device; returns it and its password (shown once, never stored). */
    @Synchronized
    fun add(label: String): Pair<Device, String> {
        val clean = label.trim()
        require(LABEL.matches(clean)) { "A name for the device: 1 to 40 letters, digits, spaces or . _ - ( )" }
        reload(force = true)
        require(devices.size < MAX) { "At most $MAX devices; revoke one first" }
        val password = State.newPassword()
        val id = ByteArray(6).also { RANDOM.nextBytes(it) }.let { B64.url(it) }
        val d = Device(id, clean, System.currentTimeMillis(), hash(password), null)
        devices = devices + d
        save()
        return d to password
    }

    @Synchronized
    fun revoke(id: String): Boolean {
        reload(force = true)
        val left = devices.filter { it.id != id }
        if (left.size == devices.size) return false
        devices = left
        save()
        return true
    }

    /** The device with this password, or null. Constant time per device; every device is compared. */
    fun check(password: String): Device? {
        if (password.isEmpty()) return null
        val h = hash(password).toByteArray()
        val all = list()
        var found: Device? = null
        for (d in all) if (MessageDigest.isEqual(h, d.hash.toByteArray())) found = d
        found?.let { used(it) }
        return found
    }

    /**
     * Marks a device used; written to the file at most hourly per device (the page shows "last used"). The file is
     * read again first, inside the lock: a device revoked meanwhile (device-revoke on the command line) stays revoked.
     */
    private fun used(d: Device) {
        val now = System.currentTimeMillis()
        val before = d.lastUsed
        d.lastUsed = now
        if (before == null || now - before > 3_600_000L) synchronized(this) {
            reload(force = true)
            val current = devices.firstOrNull { it.id == d.id && it.hash == d.hash } ?: return
            current.lastUsed = now
            save()
        }
    }

    private fun reload(force: Boolean = false) {
        val stamp = if (file.exists()) file.lastModified() xor file.length() else 0L
        if (stamp == loadedStamp && !force) return
        loadedStamp = stamp
        val text = State.readText(file) ?: run { devices = emptyList(); return }
        devices = try {
            val a = JSONObject(text).optJSONArray("devices") ?: JSONArray()
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
                Device(it.getString("id"), it.getString("label"), it.optLong("created"), it.getString("hash"),
                    if (it.isNull("lastUsed")) null else it.optLong("lastUsed"))
            }
        } catch (e: Exception) {
            monster.mycontact.android.e2e.Log.w("proxy.Devices", "devices.json is damaged; no device passwords work until it is fixed or a device is added", e)
            emptyList()
        }
    }

    private fun save() {
        val o = JSONObject().put("v", 1).put("devices", JSONArray(devices.map { it.toJson() }))
        State.writePrivate(file, o.toString(2).toByteArray(Charsets.UTF_8))
        loadedStamp = file.lastModified() xor file.length()
    }

    companion object {
        const val FILE = "devices.json"
        const val MAX = 50
        private val LABEL = Regex("^[\\p{L}\\p{N} ._()-]{1,40}$")
        private val RANDOM = SecureRandom()

        fun hash(password: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec("monster-proxy:device".toByteArray(), "HmacSHA256"))
            return B64.url(mac.doFinal(password.toByteArray(Charsets.UTF_8)))
        }
    }
}
