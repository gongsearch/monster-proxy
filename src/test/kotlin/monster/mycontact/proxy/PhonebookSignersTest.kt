package monster.mycontact.proxy

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Who may have signed my key of a phonebook: the proxy's PhonebookReader.signerCandidates, as the app's Phonebooks. */
class PhonebookSignersTest {
    private val me = "me"
    private fun m(u: String, mg: Boolean) = JSONObject().put("s", u.take(1)).put("u", u).put("mg", mg)
    private val members = listOf(m(me, true), m("anna", true), m("stranger", true), m("ben", false))
    private fun ids(entry: JSONObject, list: List<JSONObject> = members) = PhonebookReader.signerCandidates(entry, list, me).map { it.getString("u") }

    @Test
    fun onlyManagersIKnowCount() {
        assertEquals(listOf(me, "anna"), ids(JSONObject().put("mk", JSONArray().put("anna"))))
        assertEquals(listOf(me, "anna"), ids(JSONObject().put("mk", JSONArray()).put("by", "anna")))
        assertEquals(listOf(me), ids(JSONObject().put("mk", JSONArray().put("ben")))) // known, but no manager
    }

    @Test
    fun withoutKnownManagersAStrangerIsRefused() {
        assertEquals(listOf(me), ids(JSONObject().put("mk", JSONArray())))
        assertEquals(listOf(me), ids(JSONObject()))
        assertEquals(emptyList<String>(), ids(JSONObject().put("mk", JSONArray()), listOf(m("stranger", true))))
    }
}
