package monster.mycontact.proxy

import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Opcode
import org.xbill.DNS.Rcode
import org.xbill.DNS.Section
import org.xbill.DNS.TSIG
import org.xbill.DNS.TXTRecord
import org.xbill.DNS.Type
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tiny DNS server for the tests (UDP, 127.0.0.1): takes RFC 2136 updates of TXT records signed with one TSIG key
 * (refuses others), answers TXT queries from them and A queries with 127.0.0.1 (so the ACME test server finds the
 * proxy). Never a real DNS server.
 */
class TestDns(port: Int, private val keyName: String, private val secret: String) : AutoCloseable {
    val txt = ConcurrentHashMap<Name, List<String>>()
    val updates = AtomicInteger()
    val refused = AtomicInteger()
    private val socket = DatagramSocket(InetSocketAddress("127.0.0.1", port))
    val port: Int = socket.localPort
    private val tcp = java.net.ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress("127.0.0.1", this@TestDns.port)) }
    private val thread = Thread({ loop() }, "test-dns").apply { isDaemon = true; start() }
    private val tcpThread = Thread({ tcpLoop() }, "test-dns-tcp").apply { isDaemon = true; start() }

    /** DNS over TCP: a two-byte length before each message. */
    private fun tcpLoop() {
        while (!tcp.isClosed) {
            val c = try {
                tcp.accept()
            } catch (_: Exception) {
                return
            }
            Thread {
                c.use {
                    runCatching {
                        val input = java.io.DataInputStream(c.getInputStream())
                        val out = java.io.DataOutputStream(c.getOutputStream())
                        while (true) {
                            val n = input.readUnsignedShort()
                            val data = ByteArray(n).also { input.readFully(it) }
                            val a = answer(data)
                            out.writeShort(a.size)
                            out.write(a)
                            out.flush()
                        }
                    }
                }
            }.apply { isDaemon = true }.start()
        }
    }

    private fun loop() {
        val buf = ByteArray(65535)
        while (!socket.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try {
                socket.receive(p)
            } catch (_: Exception) {
                return
            }
            val data = p.data.copyOf(p.length)
            val answer = runCatching { answer(data) }.getOrNull() ?: continue
            runCatching { socket.send(DatagramPacket(answer, answer.size, p.socketAddress)) }
        }
    }

    private fun answer(data: ByteArray): ByteArray {
        val q = Message(data)
        val r = Message(q.header.id)
        r.header.setFlag(Flags.QR.toInt())
        r.header.opcode = q.header.opcode
        if (q.header.opcode == Opcode.UPDATE) {
            val tsig = TSIG(TSIG.HMAC_SHA256, Name.fromString("$keyName."), secret)
            val zone = q.getSection(Section.ZONE).firstOrNull()
            if (zone != null) r.addRecord(zone, Section.ZONE)
            if (q.tsig == null || tsig.verify(q, data, null) != Rcode.NOERROR) {
                refused.incrementAndGet()
                r.header.rcode = Rcode.NOTAUTH
                return r.toWire()
            }
            for (u in q.getSection(Section.UPDATE)) {
                if (u.type != Type.TXT) continue
                when (u.dClass) {
                    DClass.ANY -> txt.remove(u.name)
                    DClass.IN -> txt.merge(u.name, (u as TXTRecord).strings) { a, b -> a + b }
                    DClass.NONE -> txt.computeIfPresent(u.name) { _, v -> (v - (u as TXTRecord).strings.toSet()).ifEmpty { null } }
                }
            }
            updates.incrementAndGet()
            r.header.rcode = Rcode.NOERROR
            tsig.apply(r, q.tsig)
            return r.toWire()
        }
        val question = q.question ?: return r.toWire()
        r.addRecord(question, Section.QUESTION)
        r.header.setFlag(Flags.AA.toInt())
        when (question.type) {
            Type.TXT -> txt[question.name]?.forEach { r.addRecord(TXTRecord(question.name, DClass.IN, 1, it), Section.ANSWER) }
            Type.A -> r.addRecord(ARecord(question.name, DClass.IN, 1, InetAddress.getByName("127.0.0.1")), Section.ANSWER)
        }
        return r.toWire()
    }

    override fun close() {
        socket.close()
        tcp.close()
    }
}
