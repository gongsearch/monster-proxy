package monster.mycontact.proxy

import java.io.File
import kotlin.system.exitProcess

/**
 * The command line:
 *
 * ```
 * java -jar monster-proxy-<v>-all.jar [serve] [--state DIR] [--port 8380] [--ldap-port 3890] [--server URL]
 * java -jar monster-proxy-<v>-all.jar set-key [--state DIR]        reads the key from stdin: a proxy key (mcp_…), or a
 *                                                                   company API key (mcm_…) for company mode (CompanyMode)
 * java -jar monster-proxy-<v>-all.jar password [--state DIR]       prints the local password for the programs
 * java -jar monster-proxy-<v>-all.jar sync [--state DIR]           syncs once and prints what it has
 * java -jar monster-proxy-<v>-all.jar version
 * ```
 *
 * Environment: MONSTER_STATE_DIR (the state folder), MONSTER_SERVER (default https://mycontact.monster),
 * MONSTER_PROXY_KEY (taken at start if set, for Docker), MONSTER_PROXY_LISTEN (default 127.0.0.1; inside a container
 * 0.0.0.0, published on 127.0.0.1 only). Company mode also: MONSTER_API_KEY (as the bridge image), MONSTER_URL (as
 * MONSTER_SERVER), MONSTER_BRIDGE_TOKEN, MONSTER_BRIDGE_PORT, MONSTER_WEBHOOK_SECRET, MONSTER_PULL_MINUTES.
 */
object Main {
    const val VERSION = "0.2.0"
    const val HTTP_PORT = 8380
    const val LDAP_PORT = 3890

    @JvmStatic
    fun main(args: Array<String>) {
        val rest = args.toMutableList()
        fun option(name: String): String? {
            val i = rest.indexOf(name)
            if (i < 0) return null
            if (i + 1 >= rest.size) fail("$name needs a value")
            val v = rest[i + 1]
            rest.removeAt(i + 1)
            rest.removeAt(i)
            return v
        }
        val stateDir = option("--state")?.let { File(it) } ?: State.defaultDirectory()
        val port = option("--port")?.toIntOrNull() ?: System.getenv("MONSTER_PROXY_PORT")?.toIntOrNull() ?: HTTP_PORT
        val ldapPort = option("--ldap-port")?.toIntOrNull() ?: System.getenv("MONSTER_PROXY_LDAP_PORT")?.toIntOrNull() ?: LDAP_PORT
        val server = option("--server") ?: System.getenv("MONSTER_SERVER")?.takeIf { it.isNotBlank() } ?: System.getenv("MONSTER_URL")?.takeIf { it.isNotBlank() } ?: Proxy.SERVER
        val listen = option("--listen") ?: System.getenv("MONSTER_PROXY_LISTEN")?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        // company mode (CompanyMode): the bridge's port and the pull interval
        companyOptions = CompanyMode.Options.fromEnvironment(option("--bridge-port")?.toIntOrNull(), listen, option("--pull-minutes")?.toIntOrNull())
        lanOptions = LanCli.options(rest, ::option)
        if (LanCli.command(rest, stateDir)) return
        val command = rest.firstOrNull() ?: "serve"
        if (rest.size > 1) fail("unknown arguments: ${rest.drop(1).joinToString(" ")}")
        when (command) {
            "version", "--version" -> println("monster-proxy $VERSION")
            "help", "--help", "-h" -> println(USAGE)
            "password" -> println(State(stateDir).localPassword())
            "set-key" -> {
                val key = startKey() ?: (System.console()?.readPassword("Proxy key (mcp_…) or company API key (mcm_…): ")?.let { String(it) }
                    ?: readlnOrNull()) ?: fail("no key given")
                val proxy = Proxy(State(stateDir), server, companyOptions = companyOptions)
                try {
                    proxy.setKey(key)
                } catch (e: IllegalArgumentException) {
                    fail(e.message ?: "not taken")
                }
                proxy.sync()
                println("The key works; ${proxy.view().snapshot?.cards?.size ?: 0} cards synced. Start the proxy with: serve")
            }
            "sync" -> {
                val proxy = Proxy(State(stateDir), server, companyOptions = companyOptions)
                if (!proxy.hasKey()) fail("no proxy key yet: set-key first")
                try {
                    proxy.sync()
                } catch (e: Exception) {
                    fail(proxy.status().error ?: e.toString())
                }
                proxy.company?.let { c ->
                    val st = c.status()
                    println("Pulled: ${st.name ?: "the company"}, ${st.customers} customers")
                }
                val s = proxy.view().snapshot ?: return
                println("Synced: ${s.cards.size} cards in ${s.collections.size} address books")
                for (c in s.collections) println("  ${c.id}  ${c.name} (${s.cardsIn(c.id).size})")
            }
            "serve" -> serve(State(stateDir), server, listen, port, ldapPort)
            else -> fail("unknown command $command\n$USAGE")
        }
    }

    private fun serve(state: State, server: String, listen: String, port: Int, ldapPort: Int) {
        if (!listen.startsWith("127.") && listen != "::1" && listen != "localhost" && System.getenv("MONSTER_PROXY_LISTEN") == null) {
            fail("phase 1 listens on this computer only (127.0.0.1)")
        }
        val proxy = Proxy(state, server, companyOptions = companyOptions)
        startKey()?.takeIf { it.trim() != state.proxyKey() }?.let {
            try {
                proxy.setKey(it)
            } catch (e: Exception) {
                System.err.println("monster-proxy: MONSTER_PROXY_KEY not taken: ${e.message}")
            }
        }
        // the listeners (Network): 127.0.0.1, and in LAN mode HTTPS/LDAPS on the LAN with device passwords
        LanCli.apply(lanOptions, state.dir)
        val net = Network(proxy, listen, port, ldapPort, containerTrust = !listen.startsWith("127.") && listen != "::1" && listen != "localhost")
        net.start()
        val httpBound = net.httpBound
        val ldapBound = net.ldapBound
        proxy.start()
        Runtime.getRuntime().addShutdownHook(Thread {
            net.stop()
            proxy.stop()
        })
        val shown = if (listen == "0.0.0.0") "127.0.0.1" else listen
        println("monster-proxy $VERSION")
        println("  status page  http://$shown:$httpBound/")
        println("  CardDAV      http://$shown:$httpBound/dav/")
        if (ldapBound != null) println("  LDAP         ldap://$shown:$ldapBound  base ${Ldap.CONTACTS}")
        if (net.lan.enabled) {
            println("  LAN          HTTPS ${net.httpsBound ?: "not listening"}, LDAPS ${net.ldapsBound ?: "off"}${if (net.lan.plainHttp) ", plain HTTP" else ""}${if (net.lan.plainLdap) ", plain LDAP" else ""} on ${net.lan.address}; device passwords")
            net.certificate()?.let { println("  certificate  ${it.source}, SHA-256 ${it.fingerprint}") }
            net.listenProblem?.let { println("  problem      $it") }
        }
        proxy.company?.let { company ->
            val c = company.status()
            println("  company mode ${c.name ?: ""} (key mcm_${c.keyId}…), pulls every ${company.minutes()} minutes")
            println("  bridge       ${c.bridge ?: c.bridgeError ?: "off"}  (Authorization: Bearer <token from the status page or MONSTER_BRIDGE_TOKEN>)")
        }
        println("  user         ${State.USER}")
        println("  password     java -jar monster-proxy.jar password  (or the file ${File(state.dir, State.PASSWORD)})")
        if (!proxy.hasKey()) println("  no proxy key yet: paste it on the status page")
        state.localPassword()
        Thread.currentThread().join()
    }

    private var companyOptions = CompanyMode.Options()
    private var lanOptions = LanCli.Options(false, false, null, null, null, null, null)

    /** The key from the environment: MONSTER_PROXY_KEY, else MONSTER_API_KEY (the bridge image's env file works as is). */
    private fun startKey(): String? = System.getenv("MONSTER_PROXY_KEY")?.takeIf { it.isNotBlank() } ?: System.getenv("MONSTER_API_KEY")?.takeIf { it.isNotBlank() }

    private fun fail(message: String): Nothing {
        System.err.println("monster-proxy: $message")
        exitProcess(2)
    }

    private const val USAGE = """usage: java -jar monster-proxy.jar [serve|set-key|password|sync|version] [--state DIR] [--port N] [--ldap-port N (0: off)] [--server URL]
       LAN: [--lan] [--lan-plain] [--https-port N] [--ldaps-port N] [--lan-address A] [--tls-chain PEM --tls-key PEM]; devices | device-add NAME | device-revoke ID
       company mode (key mcm_…): [--bridge-port N (default 8080, 0: off)] [--pull-minutes N (5 to 10080, default 15)]"""
}
