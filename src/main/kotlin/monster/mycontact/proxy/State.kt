package monster.mycontact.proxy

import monster.mycontact.business.FileMarks
import monster.mycontact.crypto.Aead
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.PosixFilePermission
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
 * The state folder (0700; files 0600): the proxy key, the local password and the admin password (through the
 * [SecretStore]), the settings (config.json: the chosen address books, the local password's write switch, the key's
 * scope as last seen), the rollback marks of the list
 * (list-marks.json, monster-business's FileMarks), the local copy (copy.sealed: the last snapshot and the sync tokens,
 * sealed with a key derived from the proxy key, so the proxy serves without the network) and the keys the proxy
 * learnt to trust (trust.sealed: pinned fingerprints and the mailboxes seen with a signed key; fails closed).
 *
 * An existing folder is checked first: it must belong to this user and must not be writable by others (someone else
 * could have put files there); it is made 0700 if it was more open. Where there are no POSIX permissions (Windows) the
 * folder and what is in it get an access list for this user only ([State.restrictAcl]).
 */
class State(val dir: File, val secrets: SecretStore = FileSecretStore(dir)) {
    init {
        FileMarks.privateDirectory(dir)
        checkDirectory(dir)
    }

    val marks = FileMarks(dir)

    /** Why the local copy did not open at the last load (damaged, another key), for the status page; null if it did. */
    @Volatile var copyProblem: String? = null

    // ------------------------------------------------------------------ the key and the local password

    fun proxyKey(): String? = secrets.load(KEY)
    fun saveProxyKey(key: String) = secrets.save(KEY, key)
    fun deleteProxyKey() = secrets.delete(KEY)

    /** The password programs use here (never the proxy key, never the account's); made at the first start. */
    fun localPassword(): String = secrets.load(PASSWORD) ?: newPassword().also { secrets.save(PASSWORD, it) }

    fun newLocalPassword(): String = newPassword().also { secrets.save(PASSWORD, it) }

    /** The status page's password (user [ADMIN_USER]); made at the first start, printed by `monster-proxy page`. */
    fun adminPassword(): String = secrets.load(ADMIN_PASSWORD) ?: newPassword().also { secrets.save(ADMIN_PASSWORD, it) }

    fun newAdminPassword(): String = newPassword().also { secrets.save(ADMIN_PASSWORD, it) }

    /**
     * What belongs to a forgotten account goes: the chosen address books, the local password (programs set up for
     * it stop working), and in private mode the list's rollback marks and the learnt keys. The admin password stays.
     * Company mode keeps the bridge's logs and marks (the company's records).
     */
    fun forgetAccount(privateMode: Boolean) {
        File(dir, CONFIG).delete()
        secrets.delete(PASSWORD)
        Devices(dir).clearWrite()
        if (privateMode) {
            File(dir, MARKS).delete()
            deleteTrust()
        }
    }

    /** Another account's key: the write switches go off (they were set for the other one's contacts). */
    fun resetWrite() {
        setLocalWrite(false)
        Devices(dir).clearWrite()
    }

    // ------------------------------------------------------------------ settings

    /** The address books chosen for this proxy (collection ids); null: all. */
    fun chosenBooks(): Set<String>? {
        val a = config().optJSONArray("books") ?: return null
        return (0 until a.length()).mapNotNull { a.optString(it).ifEmpty { null } }.toSet()
    }

    fun chooseBooks(books: Set<String>?) = changeConfig { c -> if (books == null) c.remove("books") else c.put("books", JSONArray(books.sorted())) }

    /**
     * The local password may change own contacts through CardDAV (local-proxy-draft.md §11.4): the switch on the status
     * page, off by default. Device passwords have their own ([Devices.Device.write]).
     */
    fun localWrite(): Boolean = config().optBoolean("localWrite", false)

    fun setLocalWrite(on: Boolean) = changeConfig { if (on) it.put("localWrite", true) else it.remove("localWrite") }

    /** The proxy key's scope as the last login answered it ("read" or "own"; null before one), for the status page. */
    fun scope(): String? = config().optString("scope").ifEmpty { null }

    fun saveScope(scope: String?) {
        if (scope == scope()) return
        changeConfig { if (scope == null) it.remove("scope") else it.put("scope", scope) }
    }

    @Synchronized
    private fun changeConfig(change: (JSONObject) -> Unit) {
        val c = config()
        change(c)
        writePrivate(File(dir, CONFIG), c.toString(2).toByteArray(Charsets.UTF_8))
    }

    private fun config(): JSONObject = readText(File(dir, CONFIG))?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    // ------------------------------------------------------------------ the local copy

    class Copy(val snapshot: Snapshot, val log: ChangeLog)

    fun saveCopy(key: ProxyKey, copy: Copy) {
        val plain = JSONObject().put("v", 1).put("snapshot", copy.snapshot.toJson()).put("log", copy.log.toJson()).toString().toByteArray(Charsets.UTF_8)
        writePrivate(File(dir, COPY), Aead.seal(key.localKey, plain, aad(key)))
    }

    /**
     * The copy, or null if there is none or it is not this key's (another key, damaged: made anew at the next sync;
     * [copyProblem] says so). The keys the proxy learnt are not in it ([loadTrust]), so a lost copy never makes the
     * next sync trust what the server hands out.
     */
    fun loadCopy(key: ProxyKey): Copy? {
        copyProblem = null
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
            copyProblem = "The local copy (${COPY}) was damaged or sealed with another key; it is made anew with the next sync."
            null
        }
    }

    fun deleteCopy() {
        File(dir, COPY).delete()
    }

    private fun aad(key: ProxyKey) = "monster-proxy-copy:${key.id}".toByteArray()

    // ------------------------------------------------------------------ what the proxy learnt to trust

    /**
     * The keys the proxy learnt (local-proxy-draft.md §4), kept apart from the copy: the account ([userId]), pinned
     * fingerprints the account's list does not have yet, and the mailboxes whose key came signed (an unsigned
     * "converted" key is refused for them from then on, whatever the list's mig says).
     */
    class Trust(val userId: String, val pins: Map<String, String>, val signed: Set<String>) {
        fun toJson(): JSONObject = JSONObject().put("v", 1).put("user", userId).put("pins", JSONObject(pins)).put("signed", JSONArray(signed.sorted()))

        companion object {
            fun fromJson(o: JSONObject): Trust {
                val pins = LinkedHashMap<String, String>()
                o.optJSONObject("pins")?.let { p -> for (k in p.keySet()) p.optString(k).takeIf { it.isNotEmpty() }?.let { pins[k] = it } }
                val signed = o.optJSONArray("signed")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
                return Trust(o.getString("user"), pins, signed)
            }
        }
    }

    /** The trust file cannot be opened: syncing stops (fails closed) until the user decides (forget and set the key). */
    class TrustDamaged(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    fun saveTrust(key: ProxyKey, t: Trust) {
        writePrivate(File(dir, TRUST), Aead.seal(key.localKey, t.toJson().toString().toByteArray(Charsets.UTF_8), trustAad(key)))
    }

    /**
     * What the proxy learnt; null only if the file does not exist yet. A file that does not open (damaged, or sealed
     * with another key) throws [TrustDamaged]: taking it as empty would let the next sync trust keys the server hands
     * out.
     */
    fun loadTrust(key: ProxyKey): Trust? {
        val sealed = try {
            Files.readAllBytes(File(dir, TRUST).toPath())
        } catch (_: NoSuchFileException) {
            return null
        } catch (e: java.io.IOException) {
            throw TrustDamaged("The proxy's learnt keys (${TRUST}) cannot be read: ${e.message}", e)
        }
        return try {
            Trust.fromJson(JSONObject(String(Aead.open(key.localKey, sealed, trustAad(key)), Charsets.UTF_8)))
        } catch (e: Exception) {
            throw TrustDamaged("The proxy's learnt keys (${TRUST}) are damaged or sealed with another key. Syncing stops: " +
                "a sync without them would trust whatever keys the server hands out. To start anew knowingly: forget the key and set it again.", e)
        }
    }

    fun hasTrust() = File(dir, TRUST).exists()

    fun deleteTrust() {
        File(dir, TRUST).delete()
    }

    private fun trustAad(key: ProxyKey) = "monster-proxy-trust:${key.id}".toByteArray()

    companion object {
        const val KEY = "proxy-key"
        const val PASSWORD = "local-password"
        const val CONFIG = "config.json"
        const val COPY = "copy.sealed"
        const val TRUST = "trust.sealed"
        const val MARKS = "list-marks.json"
        const val ADMIN_PASSWORD = "admin-password"
        const val USER = "monster"
        /** The status page's user (with [ADMIN_PASSWORD]); programs use [USER] and the local password. */
        const val ADMIN_USER = "admin"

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

        /**
         * At start: an existing state folder must belong to this user and must not be writable by group or others
         * (else refused: files there may have been put by someone else); made 0700 if it was readable by others
         * (with a warning). Without POSIX permissions (Windows): [restrictAcl].
         */
        fun checkDirectory(dir: File) {
            val path = dir.toPath()
            val perms = try {
                Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
            } catch (_: UnsupportedOperationException) {
                restrictAcl(dir)
                return
            }
            if (Files.isSymbolicLink(path)) throw IllegalStateException("The state folder $dir is a symbolic link; give its real path (--state).")
            // whose it is: compared with a file made there now (this process's user), no user name lookups
            val owner = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
            val probe = try {
                Files.createTempFile(path, ".owner", ".tmp")
            } catch (e: java.io.IOException) {
                throw IllegalStateException("The state folder $dir is not writable for this user (${e.message}).", e)
            }
            val me = try {
                Files.getAttribute(probe, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
            } finally {
                Files.deleteIfExists(probe)
            }
            if (owner != me) throw IllegalStateException("The state folder $dir belongs to another user (uid $owner); refused. Use a folder of your own (--state).")
            if (PosixFilePermission.GROUP_WRITE in perms || PosixFilePermission.OTHERS_WRITE in perms) {
                throw IllegalStateException("The state folder $dir is writable by other users; refused (someone else could have put files there). " +
                    "Check its contents, then: chmod 700 $dir")
            }
            if (perms != setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)) {
                if (PosixFilePermission.GROUP_READ in perms || PosixFilePermission.OTHERS_READ in perms) {
                    System.err.println("monster-proxy: warning: the state folder $dir was readable by other users (${PosixFilePermissions.toString(perms)}); now 700. " +
                        "Its secrets may have been read: consider a new proxy key and new passwords.")
                }
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }

        /**
         * Windows (no POSIX permissions; security review M13): the state folder gets an access list for this user
         * only, inherited by what is made in it, and the files already there get the same. A folder outside the
         * profile (--state C:\\monster-proxy) would otherwise keep its parent's list, readable by other local users.
         * If others had access before, a warning says so (the secrets may have been read). Nothing is refused here and
         * a failure only warns: this path has not been run on Windows yet (README).
         */
        fun restrictAcl(dir: File) {
            val path = dir.toPath()
            try {
                val view = Files.getFileAttributeView(path, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return
                if (Files.isSymbolicLink(path)) throw IllegalStateException("The state folder $dir is a symbolic link; give its real path (--state).")
                val me = currentUsers(path)
                if (me.isEmpty()) {
                    System.err.println("monster-proxy: warning: could not tell this user for the state folder $dir; its access list is unchanged.")
                    return
                }
                val had = strangers(view.acl, me)
                view.acl = ownerOnly(me, directory = true)
                // what was there before does not inherit the new list by itself
                var files = 0
                Files.walk(path, 3).use { all ->
                    for (f in all) {
                        if (f == path || Files.isSymbolicLink(f) || ++files > 10_000) continue
                        runCatching {
                            Files.getFileAttributeView(f, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)?.acl = ownerOnly(me, Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS))
                        }
                    }
                }
                if (had.isNotEmpty() && files > 0) {
                    System.err.println("monster-proxy: warning: the state folder $dir was open to ${had.joinToString(", ")}; now to this user only. " +
                        "If those are other people, its secrets may have been read: consider a new proxy key and new passwords.")
                }
            } catch (e: IllegalStateException) {
                throw e
            } catch (e: Exception) {
                System.err.println("monster-proxy: warning: could not restrict the state folder $dir to this user (${e.javaClass.simpleName}: ${e.message}). " +
                    "Make sure no other user can read it.")
            }
        }

        /** This process's user: the owner of a file made in [dir] now, and the user by name if the system knows it. */
        private fun currentUsers(dir: Path): Set<UserPrincipal> {
            val out = LinkedHashSet<UserPrincipal>()
            runCatching {
                System.getProperty("user.name")?.takeIf { it.isNotEmpty() }?.let { out.add(dir.fileSystem.userPrincipalLookupService.lookupPrincipalByName(it)) }
            }
            runCatching {
                val probe = Files.createTempFile(dir, ".owner", ".tmp")
                try {
                    out.add(Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS))
                } finally {
                    Files.deleteIfExists(probe)
                }
            }
            return out
        }

        /** An access list that allows everything to [users] and nothing to anyone else; a folder's is inherited. */
        fun ownerOnly(users: Collection<UserPrincipal>, directory: Boolean): List<AclEntry> = users.map { u ->
            val b = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(u).setPermissions(AclEntryPermission.values().toSet())
            if (directory) b.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
            b.build()
        }

        /** Who else [acl] lets in (names, for the warning): every allowed principal that is not one of [users]. */
        fun strangers(acl: List<AclEntry>, users: Collection<UserPrincipal>): List<String> =
            acl.filter { it.type() == AclEntryType.ALLOW && it.principal() !in users }.map { it.principal().name }.distinct()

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
                // Windows: this user only, whatever the folder's list says (the folder's is set at start, restrictAcl)
                runCatching {
                    val view = Files.getFileAttributeView(tmp.toPath(), AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (view != null) view.acl = ownerOnly(setOf(view.owner), directory = false)
                }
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
