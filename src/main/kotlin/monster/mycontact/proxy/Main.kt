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
 * java -jar monster-proxy-<v>-all.jar page [--state DIR]           prints the status page's address, user and admin password
 * java -jar monster-proxy-<v>-all.jar sync [--state DIR]           syncs once and prints what it has
 * java -jar monster-proxy-<v>-all.jar version
 * ```
 *
 * Environment: MONSTER_STATE_DIR (the state folder), MONSTER_SERVER (default https://mycontact.monster),
 * MONSTER_PROXY_KEY (taken at start if set, for Docker), MONSTER_PROXY_LISTEN (default 127.0.0.1), MONSTER_PROXY_CONTAINER
 * (1 in the Docker image: inside a container without host networking the proxy listens on 0.0.0.0, published on
 * 127.0.0.1 only, and trusts the container's default gateway as this computer). Company mode also: MONSTER_API_KEY (as
 * the bridge image), MONSTER_URL (as MONSTER_SERVER), MONSTER_BRIDGE_TOKEN, MONSTER_BRIDGE_PORT, MONSTER_BRIDGE_LISTEN
 * (default 127.0.0.1 whatever MONSTER_PROXY_LISTEN says; in a container it follows that one), MONSTER_WEBHOOK_SECRET,
 * MONSTER_PULL_MINUTES.
 *
 * Listening elsewhere than on this computer (a non-loopback --listen / MONSTER_PROXY_LISTEN) only with LAN mode on
 * (then device passwords are needed from elsewhere) or in a container (MONSTER_PROXY_CONTAINER=1). --listen and
 * MONSTER_PROXY_LISTEN must agree when both are given.
 */
object Main {
    const val VERSION = "0.8.0"
    const val HTTP_PORT = 8380
    const val LDAP_PORT = 3890

    @JvmStatic
    fun main(args: Array<String>) {
        Http.tune()
        try {
            run(args)
        } catch (e: IllegalStateException) {
            // the state folder refused (State.checkDirectory) and the like
            fail(e.message ?: e.toString())
        }
    }

    private fun run(args: Array<String>) {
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
        val envListen = System.getenv("MONSTER_PROXY_LISTEN")?.trim()?.takeIf { it.isNotEmpty() }
        val cliListen = option("--listen")
        if (cliListen != null && envListen != null && cliListen != envListen) fail("--listen $cliListen differs from MONSTER_PROXY_LISTEN=$envListen; give one of them")
        val listen = cliListen ?: envListen ?: "127.0.0.1"
        val pagePort = port
        // company mode (CompanyMode): the bridge's port and the pull interval
        // the bridge (plain HTTP, a bearer token): 127.0.0.1 whatever --listen says, unless asked for; in a container
        // it follows --listen as before (the ports are published on the host's 127.0.0.1)
        val envBridgeListen = System.getenv("MONSTER_BRIDGE_LISTEN")?.trim()?.takeIf { it.isNotEmpty() }
        val cliBridgeListen = option("--bridge-listen")
        if (cliBridgeListen != null && envBridgeListen != null && cliBridgeListen != envBridgeListen) fail("--bridge-listen $cliBridgeListen differs from MONSTER_BRIDGE_LISTEN=$envBridgeListen; give one of them")
        val bridgeListen = cliBridgeListen ?: envBridgeListen ?: listen.takeIf { container() }
        if (bridgeListen != null && !loopback(bridgeListen) && !container()) {
            System.err.println("monster-proxy: warning: the bridge listens on $bridgeListen over plain HTTP: its token and the customers' data " +
                "cross the network unencrypted. Keep it on 127.0.0.1 behind a reverse proxy with TLS where you can.")
        }
        companyOptions = CompanyMode.Options.fromEnvironment(option("--bridge-port")?.toIntOrNull(), bridgeListen, option("--pull-minutes")?.toIntOrNull())
        lanOptions = LanCli.options(rest, ::option)
        if (LanCli.command(rest, stateDir)) return
        val command = rest.firstOrNull() ?: "serve"
        if (rest.size > 1) fail("unknown arguments: ${rest.drop(1).joinToString(" ")}")
        when (command) {
            "version", "--version" -> println("monster-proxy $VERSION")
            "help", "--help", "-h" -> println(USAGE)
            "password" -> println(State(stateDir).localPassword())
            "page" -> {
                val st = State(stateDir)
                println("Status page  http://127.0.0.1:$pagePort/")
                println("User         ${State.ADMIN_USER}")
                println("Password     ${st.adminPassword()}")
                println("(the programs use the user ${State.USER} and the local password: java -jar monster-proxy.jar password)")
            }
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

    /** 127.x, ::1, localhost. */
    fun loopback(address: String): Boolean = address == "localhost" || address == "::1" || address == "[::1]" ||
        (address.startsWith("127.") && Access.literal(address)?.isLoopbackAddress == true)

    private fun serve(state: State, server: String, listen: String, port: Int, ldapPort: Int) {
        // the listeners: 127.0.0.1; elsewhere only in a container (its gateway is the host) or with LAN mode on
        LanCli.apply(lanOptions, state.dir)
        var gateways = emptySet<java.net.InetAddress>()
        if (!loopback(listen)) {
            when {
                container() -> {
                    gateways = Access.defaultGateways()
                    System.err.println("monster-proxy: container mode (MONSTER_PROXY_CONTAINER=1): listening on $listen; clients from the container's gateway " +
                        "${gateways.joinToString(", ") { it.hostAddress }.ifEmpty { "(none found: only this container itself)" }} count as this computer " +
                        "while LAN mode is off. Publish the ports on 127.0.0.1 only (-p 127.0.0.1:8380:8380).")
                }
                LanSettings.load(state.dir).enabled -> System.err.println("monster-proxy: listening on $listen with LAN mode: clients there need a device password.")
                else -> fail("listening on $listen needs LAN mode (--lan; then clients there need a device password) or, in a container, MONSTER_PROXY_CONTAINER=1. " +
                    "Without them it listens on this computer only (127.0.0.1).")
            }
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
        val net = Network(proxy, listen, port, ldapPort, gateways)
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
        println("  status page  user ${State.ADMIN_USER}, password: java -jar monster-proxy.jar page  (or the file ${File(state.dir, State.ADMIN_PASSWORD)})")
        println("  programs     user ${State.USER}, password: java -jar monster-proxy.jar password  (or the file ${File(state.dir, State.PASSWORD)}); reads, writes own contacts only if switched on")
        if (gateways.isNotEmpty()) println("  container    trusting the gateway ${gateways.joinToString(", ") { it.hostAddress }} as this computer (MONSTER_PROXY_CONTAINER=1)")
        if (!proxy.hasKey()) println("  no proxy key yet: paste it on the status page")
        state.localPassword()
        state.adminPassword()
        Thread.currentThread().join()
    }

    private var companyOptions = CompanyMode.Options()
    private var lanOptions = LanCli.Options(false, false, null, null, null, null, null)

    /** The key from the environment: MONSTER_PROXY_KEY, else MONSTER_API_KEY (the bridge image's env file works as is). */
    private fun container() = System.getenv("MONSTER_PROXY_CONTAINER")?.trim()?.lowercase() in setOf("1", "true", "yes", "on")

    private fun startKey(): String? = System.getenv("MONSTER_PROXY_KEY")?.takeIf { it.isNotBlank() } ?: System.getenv("MONSTER_API_KEY")?.takeIf { it.isNotBlank() }

    private fun fail(message: String): Nothing {
        System.err.println("monster-proxy: $message")
        exitProcess(2)
    }

    private const val USAGE = """usage: java -jar monster-proxy.jar [serve|set-key|password|page|sync|version] [--state DIR] [--port N] [--ldap-port N (0: off)] [--server URL] [--listen ADDRESS]
       LAN: [--lan] [--lan-plain] [--https-port N] [--ldaps-port N] [--lan-address A] [--tls-chain PEM --tls-key PEM]; devices | device-add NAME | device-revoke ID
       company mode (key mcm_…): [--bridge-port N (default 8080, 0: off)] [--bridge-listen ADDRESS (default 127.0.0.1; plain HTTP)] [--pull-minutes N (5 to 10080, default 15)]"""
}
