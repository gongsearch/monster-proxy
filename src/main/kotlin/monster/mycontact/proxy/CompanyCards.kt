package monster.mycontact.proxy

import monster.mycontact.android.e2e.Json
import monster.mycontact.business.Customer
import monster.mycontact.business.Field
import monster.mycontact.business.Pull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Company mode (local-proxy-draft.md §7a): a pull's customers as address books for CardDAV and LDAP.
 *
 * - "Customers" (id `customers`): every current customer once (`c-<userId>.vcf`), with the fields they gave for any
 *   of their data requests;
 * - optionally one address book per data request (`dr-<request id>`), each card with that request's fields only.
 *
 * Only what the customer gave: the entries the request's fields point to (declined fields and entries no longer in
 * the card are left out), the name parts of the asked name type (name: p g m f s, company: c lf), without
 * attestations. A customer who stops sharing is not in the pull, so their card is gone; a withdrawn value is missing
 * from the card, so it is gone from the vCard. A customer whose data cannot be read right now (contact null: a key
 * being renewed) keeps the last state, as in private mode, but only the fields the requests still ask for (a field
 * declined or no longer asked goes at once) and for at most [Snapshot.KEEP_UNREADABLE] (30 days).
 */
object CompanyCards {
    const val CUSTOMERS = "customers"
    const val CUSTOMERS_NAME = "Customers"

    private val LISTS = mapOf("mail" to "m", "phone" to "p", "address" to "a", "birthday" to "e")
    private val PARTS = mapOf("name" to listOf("p", "g", "m", "f", "s"), "company" to listOf("c", "lf"))
    private val SAFE_ID = Regex("^[A-Za-z0-9-]{1,60}$")

    fun cardName(userId: String) = "c-$userId.vcf"

    /** The address book of a data request: its id if that fits a path and a DN, else a hash of it. */
    fun requestBook(request: String): AddressBook {
        val id = if (SAFE_ID.matches(request)) "dr-$request"
        else "dr-" + MessageDigest.getInstance("SHA-256").digest(request.toByteArray(Charsets.UTF_8)).copyOf(12).joinToString("") { "%02x".format(it) }
        return AddressBook(id, "Data request $request", "request")
    }

    /**
     * The snapshot of a pull. [previous]: the last one (cards of customers who cannot be read now stay as they were);
     * [title]: the company's name; [perRequest]: one address book per data request besides "Customers".
     */
    fun snapshot(pull: Pull, previous: Snapshot?, userId: String, title: String, perRequest: Boolean, now: Long = System.currentTimeMillis()): Snapshot {
        val collections = LinkedHashMap<String, AddressBook>()
        collections[CUSTOMERS] = AddressBook(CUSTOMERS, CUSTOMERS_NAME, "customers")
        val byUser = LinkedHashMap<String, MutableList<Customer>>()
        for (c in pull.customers) byUser.getOrPut(c.userId) { ArrayList() }.add(c)
        val cards = ArrayList<Card>()
        val problems = ArrayList<String>()
        val kept = LinkedHashMap<String, Long>()
        val previousCards = previous?.cards?.groupBy { it.name } ?: emptyMap()

        for ((user, entries) in byUser) {
            if (!SAFE_ID.matches(user)) continue // a customer id is a UUID: it goes into paths and DNs
            val books = if (perRequest) entries.mapNotNull { it.request }.distinct().map { requestBook(it) } else emptyList()
            for (b in books) collections.putIfAbsent(b.id, b)
            val contact = entries.firstNotNullOfOrNull { it.contact }
            if (contact == null) {
                // not readable right now: the last state stays (unavailable is not withdrawn, PROTOCOL.md §8.1), with
                // the fields asked now only, for at most KEEP_UNREADABLE
                val name = cardName(user)
                val since = previous?.kept?.get(name) ?: now
                val last = previousCards[name].orEmpty()
                if (last.isEmpty() || now - since >= Snapshot.KEEP_UNREADABLE) {
                    problems.add("A customer's data cannot be read right now ($user)" + if (last.isNotEmpty()) "; the last state is no longer kept (30 days)" else "")
                    continue
                }
                for (card in last) {
                    val book = card.collections.firstOrNull() ?: continue
                    val fields = when {
                        book == CUSTOMERS -> entries.flatMap { it.fields }
                        perRequest -> entries.filter { it.request != null && requestBook(it.request!!).id == book }.flatMap { it.fields }
                        else -> continue
                    }
                    val c = given(card.contact, fields)
                    if (c.length() > 0) cards.add(Card(card.name, card.uid, c, null, card.collections, card.categories))
                }
                kept[name] = since
                problems.add("A customer's data cannot be read right now ($user); the last state is kept since ${java.time.Instant.ofEpochMilli(since).toString().substring(0, 10)}, at most 30 days")
                continue
            }
            val all = given(contact, entries.flatMap { it.fields })
            if (all.length() > 0) cards.add(Card(cardName(user), uid(user), all, null, listOf(CUSTOMERS), listOf(CUSTOMERS_NAME)))
            if (perRequest) {
                for ((request, answers) in entries.filter { it.request != null }.groupBy { it.request!! }) {
                    val b = requestBook(request)
                    val c = given(contact, answers.flatMap { it.fields })
                    if (c.length() > 0) cards.add(Card(cardName(user), uid(user), c, null, listOf(b.id), listOf(b.name)))
                }
            }
        }
        return Snapshot(now, userId, title, collections.values.toList(), cards, emptyMap(), emptyMap(), problems, kept)
    }

    private fun uid(user: String) = "mycontact-c-$user"

    /**
     * The part of [contact] the [fields] point to: the entries of mail, phone, address and birthday fields (by id, in
     * the card's order), and the asked parts of the name. Declined fields (entry null or status "declined") give
     * nothing; attestations (vf) are left out.
     */
    fun given(contact: JSONObject, fields: List<Field>): JSONObject {
        val ids = HashMap<String, MutableSet<String>>()
        val parts = LinkedHashSet<String>()
        for (f in fields) {
            val e = f.entry ?: continue
            if (f.status == "declined") continue
            if (e == "n") {
                PARTS[f.type]?.let { parts.addAll(it) }
                continue
            }
            val list = LISTS[f.type] ?: continue
            ids.getOrPut(list) { HashSet() }.add(e)
        }
        val out = JSONObject()
        val n = contact.optJSONObject("n")
        if (n != null && parts.isNotEmpty()) {
            val name = JSONObject()
            for (p in parts) Json.str(n, p)?.takeIf { it.isNotBlank() }?.let { name.put(p, it) }
            if (name.length() > 0) out.put("n", name)
        }
        for (list in listOf("m", "p", "a", "e")) {
            val wanted = ids[list] ?: continue
            val picked = JSONArray()
            for (entry in Json.objects(contact.optJSONArray(list))) {
                val id = entry.opt("id")?.takeIf { it != JSONObject.NULL }?.toString() ?: continue
                if (id !in wanted) continue
                val copy = Json.copy(entry)
                copy.remove("vf")
                picked.put(copy)
            }
            if (picked.length() > 0) out.put(list, picked)
        }
        return out
    }
}
