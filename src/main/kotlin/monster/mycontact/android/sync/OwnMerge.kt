package monster.mycontact.android.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * Own contacts (docs/sharing-model.md §7.7): matching, merging and conflict handling. The same rules are in the web
 * client (src/composables/ownContacts.js) and the server's CardDAV (ContactMerge.java); keep them in step: all run the
 * cases of the API repository's dev/own-override-vectors.json.
 *
 * An own contact linked to a received one (lk) holds the user's additions to it. It can also replace what is shared:
 * hd [{l, v}] = shared entries not shown, by list and value ([hideKey]: changed by its owner, an entry shows again and
 * the user's own one stays beside it); n {g?, f?} = the user's own name for the person; a birthday with the year where
 * the shared one has only day and month adds the year.
 */
object OwnMerge {

    private val LISTS = listOf("p", "m", "a", "w", "o", "e", "sm", "im", "ba", "pa", monster.mycontact.android.e2e.PublicKeys.LIST, "lg", "bk", "tx", "rl", "wl", "sz")
    private val FIELDS = listOf("n", "nk", "nt", "lk", "raw", "ph", "rh", "hd") + LISTS

    /** Digits without "00" or a leading trunk "0": "+49 40 5550" -> "49405550", "040 5550" -> "405550". */
    fun phoneKey(number: String?): String? {
        val digits = (number ?: "").filter { it.isDigit() }.removePrefix("00").removePrefix("0")
        return digits.takeIf { it.length >= 6 }
    }

    /** Same number: the shorter one (at least 6 digits) ends the longer one, so the country code may be missing. */
    fun samePhone(a: String?, b: String?): Boolean {
        val x = phoneKey(a) ?: return false
        val y = phoneKey(b) ?: return false
        return if (x.length >= y.length) x.endsWith(y) else y.endsWith(x)
    }

    fun mailKey(address: String?): String? = address?.trim()?.lowercase()?.takeIf { it.contains('@') }

    private fun JSONArray?.objs(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private class Reach(val phones: List<String>, val mails: List<String>)

    private fun reach(c: JSONObject): Reach {
        val cp = c.optJSONArray("cp").objs()
        val phones = (c.optJSONArray("p").objs().map { it.optString("n") } + cp.map { it.optString("p") }).filter { phoneKey(it) != null }
        val mails = (c.optJSONArray("m").objs().map { it.optString("a") } + cp.map { it.optString("m") }).mapNotNull { mailKey(it) }
        return Reach(phones, mails)
    }

    /** True if the two contacts share a phone number or mail address. */
    fun matches(a: JSONObject, b: JSONObject): Boolean {
        val x = reach(a)
        val y = reach(b)
        return x.mails.any { it in y.mails } || x.phones.any { p -> y.phones.any { samePhone(p, it) } }
    }

    private fun norm(v: String?) = (v ?: "").trim().lowercase()

    private fun entryKey(list: String, e: JSONObject): String = when (list) {
        "m" -> mailKey(e.optString("a")) ?: e.optString("a")
        "a" -> listOf("s", "pc", "c").joinToString("|") { norm(e.optString(it)) }
        "w" -> norm(e.optString("u")).removePrefix("https://").removePrefix("http://").removeSuffix("/")
        "o" -> norm(e.optString("c"))
        // one birthday; other dates are the same with the same type, label and day
        "e" -> if (e.optString("t") == "Birthday") "Birthday" else listOf("t", "l", "d").joinToString("|") { e.optString(it) }
        "sm" -> norm(e.optString("u"))
        "im" -> e.optString("t") + "|" + norm(e.optString("h"))
        "ba" -> monster.mycontact.android.e2e.Contact.normalizeIban(e.optString("ib")).ifEmpty { e.toString() }
        "pa" -> e.optString("t") + "|" + norm(e.optString("v"))
        // a key is the same key by its fingerprint
        monster.mycontact.android.e2e.PublicKeys.LIST -> monster.mycontact.android.e2e.PublicKeys.normalizeFp(e.optString("fp")).ifEmpty { e.toString() }
        // docs/profile-more-draft.md: languages by code, links by address, identifiers by type and value, relations by
        // type, label and name, sizes by type and label
        "lg" -> e.optString("c").lowercase()
        "bk", "wl" -> norm(e.optString("u"))
        "tx" -> e.optString("t") + "|" + monster.mycontact.android.e2e.Contact.normalizeVat(e.optString("v"))
        "rl" -> listOf(e.optString("t"), e.optString("l"), norm(e.optString("nm"))).joinToString("|")
        "sz" -> e.optString("t") + "|" + e.optString("l")
        else -> e.toString()
    }

    private fun contains(list: String, entries: List<JSONObject>, e: JSONObject): Boolean =
        if (list == "p") entries.any { samePhone(it.optString("n"), e.optString("n")) || it.optString("n") == e.optString("n") }
        else entries.any { entryKey(list, it) == entryKey(list, e) }

    private fun copy(o: JSONObject) = JSONObject(o.toString())

    /** Adds to target what only extra has: missing name parts, nickname, entries; notes are joined. */
    fun mergeInto(target: JSONObject, extra: JSONObject): JSONObject {
        val out = copy(target)
        val n = out.optJSONObject("n") ?: JSONObject()
        extra.optJSONObject("n")?.let { en -> en.keys().forEach { k -> if (n.optString(k).isEmpty()) n.put(k, en.optString(k)) } }
        if (n.length() > 0) out.put("n", n)
        if (out.optString("nk").isEmpty() && extra.optString("nk").isNotEmpty()) out.put("nk", extra.optString("nk"))
        if (!out.has("rh") && extra.has("rh")) out.put("rh", extra.get("rh"))
        if (!out.has("ph") && extra.has("ph") && !out.has("lk")) out.put("ph", extra.get("ph"))
        // the image of a vCard being imported (Vcard.parseVcards): stored by the save if the contact has no photo
        if (!out.has("ph") && !out.has("photo") && extra.has("photo") && !out.has("lk")) out.put("photo", extra.get("photo"))
        val note = extra.optString("nt")
        if (note.isNotEmpty() && !out.optString("nt").contains(note)) out.put("nt", listOf(out.optString("nt"), note).filter { it.isNotEmpty() }.joinToString("\n\n").take(4000))
        for (list in LISTS) {
            val entries = out.optJSONArray(list).objs().toMutableList()
            for (e in extra.optJSONArray(list).objs()) if (!contains(list, entries, e)) entries += e
            if (entries.isNotEmpty()) out.put(list, JSONArray(entries))
        }
        val raw = LinkedHashSet<String>()
        out.optJSONArray("raw")?.let { r -> for (i in 0 until r.length()) raw += r.optString(i) }
        extra.optJSONArray("raw")?.let { r -> for (i in 0 until r.length()) raw += r.optString(i) }
        if (raw.isNotEmpty()) out.put("raw", JSONArray(raw.toList()))
        return out
    }

    // ------------------------------------------------------------------ replacing shared entries for oneself

    /** What makes an entry this entry: changed by its owner in one of these, it is another one. */
    private val HIDE_FIELDS: Map<String, List<String>> = linkedMapOf(
        "p" to listOf("n"), "m" to listOf("a"), "a" to listOf("s", "po", "pc", "c", "r", "co"), "w" to listOf("u"),
        "o" to listOf("c", "d", "j", "ti"), "e" to listOf("t", "l", "d"), "sm" to listOf("u"), "im" to listOf("t", "h"),
        "ba" to listOf("ib", "bi", "ho", "bn"), "pa" to listOf("t", "v"), monster.mycontact.android.e2e.PublicKeys.LIST to listOf("fp"),
        "lg" to listOf("c", "lv"), "bk" to listOf("u"), "tx" to listOf("t", "v"), "rl" to listOf("t", "l", "nm"),
        "wl" to listOf("u"), "sz" to listOf("t", "l", "v", "sy"), "cp" to listOf("nm", "p", "m"),
    )

    /** The lists whose entries can be hidden (cp: a business's contact persons). */
    val HIDEABLE: Set<String> = HIDE_FIELDS.keys

    /** The parts of a shared name that the user's own name replaces, with the check mark and legal form that belong to it. */
    private val NAME_PARTS = listOf("g", "f", "m", "p", "s", "c", "lf", "pg", "pf", "vf")
    private val FULL_DATE = Regex("^\\d{4}-\\d\\d-\\d\\d$")
    private val DAY_ONLY = Regex("^--\\d\\d-\\d\\d$")

    /** The value a hidden entry is known by. */
    fun hideKey(list: String, e: JSONObject): String = HIDE_FIELDS.getValue(list).joinToString("|") { norm(e.optString(it)) }

    private fun hides(h: JSONObject, list: String, e: JSONObject): Boolean = h.optString("l") == list &&
        (h.optString("v") == hideKey(list, e) || (list == "p" && samePhone(h.optString("v"), e.optString("n"))))

    /** True if the additions hide this shared entry. */
    fun isHidden(additions: JSONObject?, list: String, e: JSONObject): Boolean =
        list in HIDE_FIELDS && additions?.optJSONArray("hd").objs().any { hides(it, list, e) }

    private fun birthdayOf(c: JSONObject?): JSONObject? = c?.optJSONArray("e").objs().firstOrNull { it.optString("t") == "Birthday" }

    /** True if the own birthday is the shared one with its year added. */
    fun completesBirthday(own: JSONObject?, shared: JSONObject?): Boolean {
        val mine = own?.optString("d") ?: return false
        val theirs = shared?.optString("d") ?: return false
        return FULL_DATE.matches(mine) && DAY_ONLY.matches(theirs) && mine.substring(4) == theirs.substring(1)
    }

    /** The user's own name for a received contact ({g?, f?}), or null. */
    fun ownNameOf(additions: JSONObject?): JSONObject? {
        val n = additions?.optJSONObject("n") ?: return null
        val out = JSONObject()
        for (k in listOf("g", "f")) if (n.optString(k).isNotBlank()) out.put(k, n.optString(k))
        return out.takeIf { it.length() > 0 }
    }

    /** A received contact as this user wants to see it: without what they hid or completed, under their name for it. */
    fun shown(shared: JSONObject, additions: JSONObject?): JSONObject {
        val out = copy(shared)
        if (additions == null) return out
        val mine = birthdayOf(additions)
        for (list in HIDEABLE) {
            if (out.opt(list) !is JSONArray) continue
            val rest = out.optJSONArray(list).objs().filterNot { isHidden(additions, list, it) ||
                (list == "e" && it.optString("t") == "Birthday" && completesBirthday(mine, it)) }
            if (rest.isEmpty()) out.remove(list) else out.put(list, JSONArray(rest))
        }
        ownNameOf(additions)?.let { name ->
            val n = out.optJSONObject("n") ?: JSONObject()
            val company = n.optString("c")
            if (company.isNotEmpty()) {
                // a company stays readable under the user's own name for it
                val org = JSONObject().put("c", company)
                val orgs = out.optJSONArray("o").objs()
                if (!contains("o", orgs, org)) out.put("o", JSONArray(listOf(org) + orgs))
            }
            for (k in NAME_PARTS) n.remove(k)
            for (k in name.keys()) n.put(k, name.get(k))
            out.put("n", n)
        }
        return out
    }

    /** A received contact with the user's additions, as one card: for exports, address books and programs. */
    fun withAdditions(shared: JSONObject, additions: JSONObject?): JSONObject =
        if (additions == null) copy(shared) else mergeInto(shown(shared, additions), additions)

    /**
     * What a shared phonebook gets of a received contact: others read it, so of the additions only the phone numbers go
     * along, never the user's own name for the person, what they hid, a birthday, nickname or note.
     */
    fun forPhonebook(shared: JSONObject, additions: JSONObject?): JSONObject {
        val numbers = additions?.optJSONArray("p") ?: return copy(shared)
        return mergeInto(shared, JSONObject().put("p", numbers))
    }

    /** What of the additions changes how the received contact itself is written to the phone (a stable text), or null. */
    fun overrides(additions: JSONObject?): String? {
        val out = JSONObject()
        additions?.optJSONArray("hd")?.takeIf { it.length() > 0 }?.let { out.put("hd", it) }
        ownNameOf(additions)?.let { out.put("n", it) }
        birthdayOf(additions)?.takeIf { FULL_DATE.matches(it.optString("d")) }?.let { out.put("e", JSONArray(listOf(it))) }
        return if (out.length() == 0) null else canonical(out)
    }

    /** The additions with this shared entry hidden. */
    fun hide(additions: JSONObject, list: String, e: JSONObject): JSONObject {
        val out = copy(additions)
        if (!isHidden(out, list, e)) out.put("hd", JSONArray(out.optJSONArray("hd").objs() + JSONObject().put("l", list).put("v", hideKey(list, e))))
        return out
    }

    /** The additions with this shared entry shown again. There is one birthday: an own one instead of it goes. */
    fun unhide(additions: JSONObject, list: String, e: JSONObject): JSONObject {
        val out = copy(additions)
        val rest = out.optJSONArray("hd").objs().filterNot { hides(it, list, e) }
        if (rest.isEmpty()) out.remove("hd") else out.put("hd", JSONArray(rest))
        if (list == "e" && e.optString("t") == "Birthday" && out.has("e")) {
            val dates = out.optJSONArray("e").objs().filter { it.optString("t") != "Birthday" || completesBirthday(it, e) }
            if (dates.isEmpty()) out.remove("e") else out.put("e", JSONArray(dates))
        }
        return out
    }

    /** The additions without what they hide that is no longer shared, and with an own birthday in place of another shared one. */
    fun tidyHidden(additions: JSONObject, shared: JSONObject): JSONObject {
        val out = copy(additions)
        val rest = out.optJSONArray("hd").objs().filter { h -> HIDEABLE.any { l -> shared.optJSONArray(l).objs().any { hides(h, l, it) } } }
        if (rest.isEmpty()) out.remove("hd") else out.put("hd", JSONArray(rest))
        val mine = birthdayOf(out)
        val theirs = birthdayOf(shared)
        if (mine == null || theirs == null || mine.optString("d") == theirs.optString("d")) return out
        return if (completesBirthday(mine, theirs)) unhide(out, "e", theirs) else hide(out, "e", theirs)
    }

    /** The shared entries of a received contact, in the order of the editor. */
    fun entries(shared: JSONObject): List<Pair<String, JSONObject>> = HIDEABLE.flatMap { l -> shared.optJSONArray(l).objs().map { l to it } }

    /** What an own contact adds to a received one: entries the shared data does not have, nickname and note. */
    fun withoutShared(own: JSONObject, shared: JSONObject): JSONObject {
        val out = copy(own)
        out.remove("n")
        out.remove("hd")
        if (shared.has("rh")) out.remove("rh")
        val cp = shared.optJSONArray("cp").objs()
        for (list in LISTS) {
            val have = shared.optJSONArray(list).objs().toMutableList()
            if (list == "p") cp.filter { it.optString("p").isNotEmpty() }.forEach { have += JSONObject().put("n", it.optString("p")) }
            if (list == "m") cp.filter { it.optString("m").isNotEmpty() }.forEach { have += JSONObject().put("a", it.optString("m")) }
            val rest = out.optJSONArray(list).objs().filterNot { contains(list, have, it) && !(list == "e" && completesBirthday(it, birthdayOf(shared))) }
            if (rest.isEmpty()) out.remove(list) else out.put(list, JSONArray(rest))
        }
        return out
    }

    fun hasOwnData(c: JSONObject): Boolean =
        ownNameOf(c) != null || (c.optJSONArray("hd")?.length() ?: 0) > 0 || c.optString("nk").isNotEmpty() || c.optString("nt").isNotEmpty() || c.has("rh") || LISTS.any { (c.optJSONArray(it)?.length() ?: 0) > 0 } ||
            (c.optJSONArray("raw")?.length() ?: 0) > 0

    private fun same(a: Any?, b: Any?): Boolean = canonical(a) == canonical(b)

    /** JSON with sorted keys, so field order does not count as a change. */
    private fun canonical(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") { "\"$it\":" + canonical(v.opt(it)) }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonical(v.opt(it)) }
        is String -> JSONObject.quote(v)
        else -> v.toString()
    }

    private fun describe(field: String, value: Any?): String = when {
        value == null || value == JSONObject.NULL -> "–"
        field == "n" && value is JSONObject -> listOf("p", "g", "m", "f", "s", "c").mapNotNull { value.optString(it).ifEmpty { null } }.joinToString(" ")
        value is JSONArray -> (0 until value.length()).joinToString("; ") { i ->
            when (val e = value.opt(i)) {
                is JSONObject -> e.keys().asSequence().mapNotNull { k -> (e.opt(k) as? String)?.ifEmpty { null } }.joinToString(" ")
                else -> e.toString()
            }
        }
        else -> value.toString()
    }

    /**
     * Three-way merge after a lost compare-and-set: base = what this side started from, mine = its result, theirs =
     * what is stored now. Changed on one side only: that side; on both: mine wins (the later write) and theirs is kept
     * in the note, so nothing is lost silently.
     */
    fun threeWay(base: JSONObject, mine: JSONObject, theirs: JSONObject, label: String): JSONObject {
        val out = JSONObject()
        val kept = ArrayList<String>()
        for (f in FIELDS) {
            val b = base.opt(f)
            val m = mine.opt(f)
            val t = theirs.opt(f)
            val value = when {
                same(m, b) -> t
                same(t, b) || same(t, m) -> m
                f == "hd" -> { // both hid something: both stay hidden
                    val ours = (m as? JSONArray).objs()
                    JSONArray(ours + (t as? JSONArray).objs().filter { x -> ours.none { same(it, x) } })
                }
                else -> {
                    // a photo: mine (the one replaced is deleted by the save)
                    if (f == "ph") Unit
                    else if (f != "nt") kept += describe(f, t)
                    else if (t is String && t.isNotEmpty() && !(m as? String ?: "").contains(t)) kept += t
                    m
                }
            }
            if (value != null && value != JSONObject.NULL) out.put(f, value)
        }
        if (kept.isNotEmpty()) out.put("nt", listOf(out.optString("nt"), "$label: ${kept.joinToString("; ")}").filter { it.isNotEmpty() }.joinToString("\n\n").take(4000))
        return out
    }
}
