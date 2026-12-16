package monster.mycontact.proxy

import monster.mycontact.android.e2e.InboxRules
import monster.mycontact.android.e2e.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The inbox rules against inbox-vectors.json (a copy of the API repository's dev/inbox-vectors.json, written by the
 * web's reference implementation; security review 2026-12-15, M1, M2, M3, M5): the same file passes on the web, in
 * the app, the company library (Kotlin and Python) and the proxy.
 */
class InboxVectorsTest {
    private val v = JSONObject(InboxVectorsTest::class.java.getResource("/inbox-vectors.json")!!.readText())
    private val now = v.getLong("now")

    /** JSON equality: objects by key, arrays in order, numbers by value, null is not missing. */
    private fun same(a: Any?, b: Any?): Boolean = when {
        a is JSONObject && b is JSONObject -> a.keys().asSequence().toSet().let { k -> k == b.keys().asSequence().toSet() && k.all { same(a.opt(it), b.opt(it)) } }
        a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { same(a.opt(it), b.opt(it)) }
        a is Number && b is Number -> a.toDouble() == b.toDouble()
        else -> a == b
    }

    private fun check(name: String, expected: Any?, got: Any?) {
        if (!same(expected ?: JSONObject.NULL, got ?: JSONObject.NULL)) fail("$name\nexpected: $expected\n     got: $got")
    }

    private fun cases(part: String): List<JSONObject> = v.getJSONArray(part).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

    @Test
    fun limitsAndNames() {
        val l = v.getJSONObject("limits")
        assertEquals(l.getInt("plaintextMax"), InboxRules.PLAINTEXT_MAX)
        assertEquals(l.getInt("depthMax"), InboxRules.DEPTH_MAX)
        assertEquals(l.getInt("nameMax"), InboxRules.NAME_MAX)
        assertEquals(l.getInt("mailMax"), InboxRules.MAIL_MAX)
        assertEquals(l.getInt("reqMax"), InboxRules.REQ_MAX)
        assertEquals(l.getInt("pbrMax"), InboxRules.PBR_MAX)
        assertEquals(l.getInt("pbrPerSender"), InboxRules.PBR_PER_SENDER)
        assertEquals(l.getInt("pbxMax"), InboxRules.PBX_MAX)
        assertEquals(l.getInt("pbxPerSender"), InboxRules.PBX_PER_SENDER)
        assertEquals(l.getInt("dliMax"), InboxRules.DLI_MAX)
        assertEquals(l.getInt("pbiMax"), InboxRules.PBI_MAX)
        assertEquals(l.getInt("inPerOwner"), InboxRules.IN_PER_OWNER)
        assertEquals(l.getInt("outPerRecipient"), InboxRules.OUT_PER_RECIPIENT)
        assertEquals(l.getInt("sbwMax"), InboxRules.SBW_MAX)
        assertEquals(l.getInt("ntsMax"), InboxRules.NTS_MAX)
        assertEquals(l.getLong("linkDays"), InboxRules.LINK_DAYS)
        assertEquals(l.getInt("listBudget"), InboxRules.LIST_BUDGET)
        assertEquals(Json.strings(v.getJSONArray("types")), InboxRules.TYPES)
        assertEquals(Json.strings(v.getJSONArray("permissions")), InboxRules.PERMISSIONS)
        assertEquals(Json.strings(v.getJSONArray("nameFields")), InboxRules.NAME_FIELDS)
    }

    @Test
    fun text() {
        for (c in cases("text")) assertEquals(c.toString(), c.getString("out"), InboxRules.text(c.opt("in"), c.getInt("max")))
    }

    @Test
    fun read() {
        for (c in cases("read")) {
            val name = c.getString("name")
            val bytes = when {
                c.has("hex") -> c.getString("hex").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                c.has("repeat") -> c.getJSONObject("repeat").let { r ->
                    (r.getString("prefix") + r.getString("fill").repeat(r.getInt("count")) + r.optString("then").repeat(if (r.has("then")) r.getInt("count") else 0) +
                        r.getString("suffix")).toByteArray(Charsets.UTF_8)
                }
                else -> c.getString("text").toByteArray(Charsets.UTF_8)
            }
            assertEquals(name, c.getInt("bytes"), bytes.size)
            check(name, c.opt("event"), InboxRules.read(bytes, now))
        }
    }

    @Test
    fun apply() {
        val all = cases("apply")
        assertTrue(all.size >= 70)
        for (c in all) {
            val name = c.getString("name")
            val cleaned = InboxRules.clean(c.opt("event"), now)
            check("$name (cleaned)", c.opt("cleaned"), cleaned)
            val list = Json.copy(c.getJSONObject("list"))
            val ctx = InboxRules.Context(now, v.getString("me"), c.opt("team") as? String, Json.strings(c.optJSONArray("requests")).toSet())
            val applied = cleaned != null && InboxRules.apply(list, cleaned, c.getString("sender"), ctx)
            assertEquals(name, c.getString("result"), if (applied) "applied" else "dropped")
            check("$name (after)", c.getJSONObject("after"), list)
        }
    }

    @Test
    fun tidy() {
        for (c in cases("tidy")) check(c.getString("name"), c.getJSONObject("after"), InboxRules.tidy(Json.copy(c.getJSONObject("list")), now))
    }

    @Test
    fun fit() {
        // a list over the budget drains: member notes, phonebook requests, share requests, oldest first; never my own parts
        val list = InboxRules.parts(JSONObject())
        fun entry(i: Int) = JSONObject().put("c", "2026-12-%02dT00:00:00Z".format(1 + i % 28)).put("x", "y".repeat(1000)).put("i", i)
        for (i in 0 until 30) for (part in listOf("pbx", "pbr", "req", "out")) list.getJSONArray(part).put(entry(i))
        val size = { l: JSONObject -> l.toString().toByteArray(Charsets.UTF_8).size }
        assertTrue(InboxRules.fit(list, size, 70_000))
        assertEquals(0, list.getJSONArray("pbx").length())
        assertTrue(list.getJSONArray("pbr").length() in 1..29)
        assertEquals(30, list.getJSONArray("req").length())
        assertEquals(30, list.getJSONArray("out").length())
        assertTrue(!InboxRules.fit(list, size, 20_000)) // my own data alone is too much: list_full
        assertEquals(0, list.getJSONArray("req").length())
        assertEquals(30, list.getJSONArray("out").length())
    }
}
