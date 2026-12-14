package monster.mycontact.proxy

import monster.mycontact.business.FileMarks
import monster.mycontact.crypto.Aead
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/**
 * Where a secret is kept. Phase 1: a file readable by its user only (0600) in the state folder; later the OS keychain
 * (Secret Service, macOS Keychain, Windows Credential Manager) behind the same interface (local-proxy-draft.md §3).
 */
interface SecretStore {
    fun load(name: String): String?
    fun save(name: String, value: String)
    fun delete(name: String)
}

class FileSecretStore(private val dir: File) : SecretStore {
    override fun load(name: String): String? = State.readText(File(dir, name))?.trim()?.ifEmpty { null }
    override fun save(name: String, value: String) = State.writePrivate(File(dir, name), value.toByteArray(Charsets.UTF_8))
    override fun delete(name: String) {
        File(dir, name).delete()
    }
}

/**
 * The state folder (0700; files 0600): the proxy key and the local password (through the [SecretStore]), the settings
 * (config.json: the chosen address books), the rollback marks of the list (list-marks.json, monster-business's
 * FileMarks) and the local copy (copy.sealed: the last snapshot and the sync tokens, sealed with a key derived from
 * the proxy key, so the proxy serves without the network).
 */
class State(val dir: File, val secrets: SecretStore = FileSecretStore(dir)) {
    init {
        FileMarks.privateDirectory(dir)
    }

    val marks = FileMarks(dir)

    // ------------------------------------------------------------------ the key and the local password

    fun proxyKey(): String? = secrets.load(KEY)
    fun saveProxyKey(key: String) = secrets.save(KEY, key)
    fun deleteProxyKey() = secrets.delete(KEY)

    /** The password programs use here (never the proxy key, never the account's); made at the first start. */
    fun localPassword(): String = secrets.load(PASSWORD) ?: newPassword().also { secrets.save(PASSWORD, it) }

    fun newLocalPassword(): String = newPassword().also { secrets.save(PASSWORD, it) }

    // ------------------------------------------------------------------ settings

    /** The address books chosen for this proxy (collection ids); null: all. */
    fun chosenBooks(): Set<String>? {
        val a = config().optJSONArray("books") ?: return null
        return (0 until a.length()).mapNotNull { a.optString(it).ifEmpty { null } }.toSet()
    }

    fun chooseBooks(books: Set<String>?) {
        val c = config()
        if (books == null) c.remove("books") else c.put("books", JSONArray(books.sorted()))
        writePrivate(File(dir, CONFIG), c.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun config(): JSONObject = readText(File(dir, CONFIG))?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    // ------------------------------------------------------------------ the local copy

    class Copy(val snapshot: Snapshot, val log: ChangeLog)

    fun saveCopy(key: ProxyKey, copy: Copy) {
        val plain = JSONObject().put("v", 1).put("snapshot", copy.snapshot.toJson()).put("log", copy.log.toJson()).toString().toByteArray(Charsets.UTF_8)
        writePrivate(File(dir, COPY), Aead.seal(key.localKey, plain, aad(key)))
    }

    /** The copy, or null if there is none or it is not this key's (another key, damaged: started anew). */
    fun loadCopy(key: ProxyKey): Copy? {
        val sealed = try {
            Files.readAllBytes(File(dir, COPY).toPath())
        } catch (_: NoSuchFileException) {
            return null
        }
        return try {
            val o = JSONObject(String(Aead.open(key.localKey, sealed, aad(key)), Charsets.UTF_8))
            Copy(Snapshot.fromJson(o.getJSONObject("snapshot")), ChangeLog.fromJson(o.getJSONObject("log")))
        } catch (e: Exception) {
            monster.mycontact.android.e2e.Log.w("proxy.State", "The local copy does not open with this key; it is made anew", e)
            null
        }
    }

    fun deleteCopy() {
        File(dir, COPY).delete()
    }

    private fun aad(key: ProxyKey) = "monster-proxy-copy:${key.id}".toByteArray()

    companion object {
        const val KEY = "proxy-key"
        const val PASSWORD = "local-password"
        const val CONFIG = "config.json"
        const val COPY = "copy.sealed"
        const val USER = "monster"

        private val RANDOM = SecureRandom()

        /** 20 characters from an alphabet without look-alikes (about 115 bits). */
        fun newPassword(): String {
            val abc = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            return (1..20).map { abc[RANDOM.nextInt(abc.length)] }.joinToString("")
        }

        /** $MONSTER_STATE_DIR, else $XDG_STATE_HOME/monster-proxy, else ~/.local/state/monster-proxy. */
        fun defaultDirectory(): File {
            System.getenv("MONSTER_STATE_DIR")?.takeIf { it.isNotBlank() }?.let { return File(it) }
            val base = System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() } ?: (System.getProperty("user.home") + "/.local/state")
            return File(base, "monster-proxy")
        }

        fun readText(file: File): String? = try {
            Files.readString(file.toPath())
        } catch (_: NoSuchFileException) {
            null
        }

        /** Written to a new file (0600) and moved over the old one at once. */
        fun writePrivate(file: File, data: ByteArray) {
            val tmp = File(file.parentFile, "." + file.name + "." + System.nanoTime())
            try {
                Files.createFile(tmp.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            } catch (_: UnsupportedOperationException) {
                tmp.createNewFile()
            }
            try {
                Files.write(tmp.toPath(), data)
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                tmp.delete()
            }
        }
    }
}
