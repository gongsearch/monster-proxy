package monster.mycontact.proxy

import org.json.JSONArray
import org.json.JSONObject

/** Snapshots for the serving tests (no server needed). */
object Fixtures {
    const val PERSONAL = "1b0e5e8e-0000-4000-8000-000000000001"
    const val WORK = "1b0e5e8e-0000-4000-8000-000000000002"

    fun contact(given: String, family: String, phone: String? = null, mail: String? = null): JSONObject {
        val c = JSONObject().put("n", JSONObject().put("g", given).put("f", family))
        if (phone != null) c.put("p", JSONArray().put(JSONObject().put("t", "Mobile").put("n", phone)))
        if (mail != null) c.put("m", JSONArray().put(JSONObject().put("t", "Home").put("a", mail)))
        return c
    }

    fun snapshot(vararg cards: Card, at: Long = 1_000L): Snapshot = Snapshot(at, "user-1", "Mia Me",
        listOf(AddressBook(PERSONAL, "Personal", "book"), AddressBook(WORK, "Work", "book")), cards.toList(),
        mapOf("p1" to VCards.Photo(byteArrayOf(9, 8, 7), "image/jpeg")), emptyMap())

    fun card(name: String, c: JSONObject, vararg books: String, photo: String? = null) =
        Card(name, "mycontact-" + name.removeSuffix(".vcf"), c, photo, books.toList(), books.map { if (it == PERSONAL) "Personal" else "Work" })

    val anna = card("r-anna.vcf", contact("Anna", "Schmidt", "+49 170 5550123", "anna@example.org"), PERSONAL, WORK, photo = "p1")
    val bert = card("o-bert.vcf", contact("Bert", "Meier", "040 5550999"), WORK)
    val carl = card("o-carl.vcf", contact("Carl", "Nowak", mail = "carl@example.org"), PERSONAL)
}
