package monster.mycontact.proxy

import monster.mycontact.android.e2e.Contact
import monster.mycontact.android.e2e.Geo
import monster.mycontact.android.e2e.Json
import monster.mycontact.android.e2e.PublicKeys
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.Locale

/**
 * Contacts in the API's format (short field names) as vCard 3.0 or 4.0, ported from the server's VCards.toVcard (the
 * same output for 3.0, plus GEO as the app's export writes it): control characters dropped, raw lines kept only when
 * they are one safe line, folded at 75 octets without splitting a character, photos inline.
 */
object VCards {
    private fun s(o: JSONObject?, k: String): String {
        val v = o?.opt(k) ?: return ""
        return if (v == JSONObject.NULL) "" else v.toString()
    }

    private fun first(c: JSONObject, list: String): JSONObject? = c.optJSONArray(list)?.optJSONObject(0)

    private fun join(separator: String, vararg values: String) = values.filter { it.isNotEmpty() }.joinToString(separator)

    /** Without control characters other than the line break (escaped by esc), separators and bidi controls (the app's Vcard, K6). */
    private fun controlFree(v: String): String = monster.mycontact.android.e2e.Vcard.controlFree(v)

    fun esc(v: String?): String = controlFree((v ?: "").replace("\r\n", "\n").replace('\r', '\n'))
        .replace("\\", "\\\\").replace("\n", "\\n").replace(",", "\\,").replace(";", "\\;")

    /** A kept line of an imported card: one well-formed property line that neither ends nor starts a card (the app's Vcard, K6). */
    fun safeRawLine(line: String): Boolean = monster.mycontact.android.e2e.Vcard.safeRawLine(line)

    private val BDAY = Regex("^(\\d{4}|-)-\\d{2}-\\d{2}$")

    /** Folds at 75 octets without splitting a UTF-8 character. */
    fun fold(line: String): String {
        val out = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            val size = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            if (bytes + size > 75) {
                out.append("\r\n ")
                bytes = 1
            }
            out.appendCodePoint(cp)
            bytes += size
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private val PHONE_TYPES = mapOf("Mobile" to "CELL", "Mobile work" to "CELL,WORK", "Fax" to "FAX", "Fax work" to "FAX,WORK", "Work" to "WORK,VOICE",
        "Home" to "HOME,VOICE", "Company main" to "MAIN", "Assistant" to "X-ASSISTANT")

    /** The name a contact is shown by: company, else the person's name parts (the server's Publics.displayName). */
    fun displayName(c: JSONObject): String {
        val n = c.optJSONObject("n")
        val company = s(n, "c").trim()
        if (company.isNotEmpty()) return company
        return listOf("p", "g", "m", "f", "s").map { s(n, it).trim() }.filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** The formatted name: company, person, nickname, else the first number or mail address. */
    fun formattedName(c: JSONObject): String {
        val n = c.optJSONObject("n")
        val company = if (s(n, "c").isEmpty()) "" else join(" ", s(n, "c"), s(n, "lf"))
        val person = join(" ", s(n, "p"), s(n, "g"), s(n, "m"), s(n, "f"), s(n, "s"))
        val fn = company.ifEmpty { person }.ifEmpty { nickname(c) }
        if (fn.isNotEmpty()) return fn
        return s(first(c, "p"), "n").ifEmpty { s(first(c, "m"), "a") }
    }

    /** The nickname: own contacts keep it in nk, a profile (what others share) in n.nn. */
    private fun nickname(c: JSONObject): String = s(c, "nk").ifEmpty { s(c.optJSONObject("n"), "nn") }.ifEmpty { firstValue(c, "nn") }

    /** A parameter value: in double quotes when it holds ; : or , (double quotes cannot be in it). */
    private fun param(value: String): String {
        val v = controlFree(value).replace("\n", " ").replace("\"", "")
        return if (v.any { it == ';' || it == ':' || it == ',' }) "\"$v\"" else v
    }

    /** The type of an entry as written: the label for Custom. */
    private fun typeName(e: JSONObject): String = if (s(e, "t") == "Custom") s(e, "l") else s(e, "t")

    /**
     * Social media, messengers, bank accounts and payment handles (API docs/profile-fields-draft.md §3), as the app's and
     * the web's export write them.
     */
    private fun writeNewer(c: JSONObject, lines: MutableList<String>, v4: Boolean = false) {
        for (x in Json.objects(c.optJSONArray("sm"))) {
            if (s(x, "u").isEmpty()) continue
            lines.add("X-SOCIALPROFILE;TYPE=" + param(if (s(x, "t") == "Custom") s(x, "l") else s(x, "t").lowercase(Locale.ROOT)) + ":" + esc(s(x, "u")))
        }
        for (x in Json.objects(c.optJSONArray("im"))) {
            if (s(x, "h").isEmpty()) continue
            val scheme = when (s(x, "t")) {
                "XMPP" -> "xmpp"
                "Matrix" -> "matrix"
                else -> "x-apple"
            }
            lines.add("IMPP;X-SERVICE-TYPE=" + param(typeName(x)) + pref(x, v4) + ":" + scheme + ":" + esc(s(x, "h")))
        }
        var bank = 0
        for (b in Json.objects(c.optJSONArray("ba"))) {
            if (listOf("ib", "bi", "ho", "bn").all { s(b, it).isEmpty() }) continue
            bank++
            for ((key, prop) in listOf("ib" to "X-IBAN", "bi" to "X-BIC", "ho" to "X-ACCOUNT-HOLDER", "bn" to "X-BANK-NAME")) {
                if (s(b, key).isNotEmpty()) lines.add("bank$bank.$prop:" + esc(s(b, key)))
            }
            lines.add("bank$bank.X-ABLabel:" + esc(if (s(b, "t") == "Custom") s(b, "l") else s(b, "t").lowercase(Locale.ROOT)))
        }
        var pay = 0
        for (x in Json.objects(c.optJSONArray("pa"))) {
            if (s(x, "v").isEmpty()) continue
            pay++
            when (s(x, "t")) {
                "PayPal" -> lines.addAll(listOf("pay$pay.URL:https://paypal.me/" + esc(s(x, "v")), "pay$pay.X-ABLabel:PayPal"))
                "Lightning" -> lines.addAll(listOf("pay$pay.URL:lightning:" + esc(s(x, "v")), "pay$pay.X-ABLabel:Lightning"))
                else -> lines.addAll(listOf("pay$pay.X-PAYMENT:" + esc(s(x, "v")), "pay$pay.X-ABLabel:" + esc(s(x, "l"))))
            }
        }
    }

    /** The preferred entry (docs/profile-more-draft.md §3): 4.0 PREF=1, 3.0 TYPE=pref. */
    private fun pref(e: JSONObject, v4: Boolean): String = if (e.optBoolean("pf")) (if (v4) ";PREF=1" else ";TYPE=pref") else ""

    /** The value of a per-group list (nn, ad) for the whole profile: its first entry's. */
    private fun firstValue(c: JSONObject, list: String): String = s(c.optJSONArray(list)?.optJSONObject(0), "v")

    private val RELATION_LABELS = mapOf("Partner" to "_\$!<Partner>!\$_", "Child" to "_\$!<Child>!\$_", "Parent" to "_\$!<Parent>!\$_",
        "Sibling" to "_\$!<Sibling>!\$_", "Friend" to "_\$!<Friend>!\$_", "Relative" to "Relative")
    private val RELATED_TYPES = mapOf("Partner" to "spouse", "Child" to "child", "Parent" to "parent", "Sibling" to "sibling", "Relative" to "kin", "Friend" to "friend")
    private val TAX_PROPS = mapOf("VAT" to "X-VAT-ID", "TaxNumber" to "X-TAX-NUMBER", "Register" to "X-REGISTER", "Custom" to "X-BUSINESS-ID")

    /**
     * Reachability, languages, booking links, business identifiers, relations, wishlist links, sizes (API
     * docs/profile-more-draft.md §3, §7), as the app's and the web's export write them; 4.0 with its own properties
     * (TZ, LANG;PREF=n, CALURI, RELATED). The away notice is not written (it is temporary).
     */
    private fun writeMore(c: JSONObject, lines: MutableList<String>, v4: Boolean) {
        val rh = c.optJSONObject("rh")
        if (s(rh, "tz").isNotEmpty()) lines.add((if (v4) "TZ:" else "TZ;VALUE=text:") + esc(s(rh, "tz")))
        val hours = Contact.hoursText(rh?.optJSONArray("d"))
        if (hours.isNotEmpty()) lines.add("X-REACHABLE:" + esc(hours))
        var lang = 0
        for (x in Json.objects(c.optJSONArray("lg"))) {
            if (s(x, "c").isEmpty()) continue
            lang++
            val level = if (s(x, "lv") in Contact.LANGUAGE_LEVELS) ";X-LEVEL=" + s(x, "lv") else ""
            lines.add(if (v4) "LANG;PREF=$lang$level:" + esc(s(x, "c")) else "X-LANG$level:" + esc(s(x, "c")))
        }
        var book = 0
        for (b in Json.objects(c.optJSONArray("bk"))) {
            if (s(b, "u").isEmpty()) continue
            book++
            lines.add("book$book." + (if (v4) "CALURI:" else "X-CALURI:") + esc(s(b, "u")))
            if (s(b, "l").isNotEmpty()) lines.add("book$book.X-ABLabel:" + esc(s(b, "l")))
        }
        var tax = 0
        for (x in Json.objects(c.optJSONArray("tx"))) {
            val prop = TAX_PROPS[s(x, "t")]
            if (s(x, "v").isEmpty() || prop == null) continue
            tax++
            lines.add("tax$tax.$prop" + (if (s(x, "t") == "TaxNumber" && Regex("^[A-Z]{2}$").matches(s(x, "co"))) ";X-COUNTRY=" + s(x, "co") else "") + ":" + esc(s(x, "v")))
            if (s(x, "l").isNotEmpty() && (s(x, "t") == "Register" || s(x, "t") == "Custom")) lines.add("tax$tax.X-ABLabel:" + esc(s(x, "l")))
        }
        var rel = 0
        for (r in Json.objects(c.optJSONArray("rl"))) {
            if (s(r, "nm").isEmpty()) continue
            if (v4) {
                // a custom relation keeps its label as an Apple label of its item
                val type = RELATED_TYPES[s(r, "t")]
                if (type != null) lines.add("RELATED;TYPE=$type;VALUE=text:" + esc(s(r, "nm")))
                else {
                    rel++
                    lines.add("rel$rel.RELATED;VALUE=text:" + esc(s(r, "nm")))
                    lines.add("rel$rel.X-ABLabel:" + esc(s(r, "l")))
                }
                continue
            }
            rel++
            lines.add("rel$rel.X-ABRELATEDNAMES:" + esc(s(r, "nm")))
            lines.add("rel$rel.X-ABLabel:" + esc(if (s(r, "t") == "Custom") s(r, "l") else RELATION_LABELS[s(r, "t")] ?: s(r, "t")))
        }
        var wish = 0
        for (w in Json.objects(c.optJSONArray("wl"))) {
            if (s(w, "u").isEmpty()) continue
            wish++
            lines.add("wish$wish.URL:" + esc(s(w, "u")))
            lines.add("wish$wish.X-ABLabel:" + esc(if (s(w, "l").isNotEmpty()) "Wishlist: " + s(w, "l") else "Wishlist"))
        }
        for (x in Json.objects(c.optJSONArray("sz"))) {
            if (s(x, "v").isEmpty()) continue
            lines.add("X-SIZE;TYPE=" + param(if (s(x, "t") == "Custom") s(x, "l") else s(x, "t").lowercase(Locale.ROOT)) +
                (if (s(x, "sy").isNotEmpty()) ";X-SYSTEM=" + param(s(x, "sy")) else "") + ":" + esc(s(x, "v")))
        }
    }

    /**
     * Public keys and certificates (API docs/pgp-keys-draft.md §4) in the item group keyN (N from 1, every entry): KEY
     * with the key (3.0 ENCODING=b, 4.0 a data: URI), else with its link, and X-PGP-FINGERPRINT.
     */
    private fun writeKeys(c: JSONObject, lines: MutableList<String>, v4: Boolean) {
        // the app's Vcard.keyLines (as the web's): only the key shown, under its computed fingerprint (K1, K10)
        lines.addAll(monster.mycontact.android.e2e.Vcard.keyLines(Json.objects(c.optJSONArray(PublicKeys.LIST)), v4))
    }

    /** A date's parameters and value as BDAY is written for the version: 4.0 basic format, 3.0 VALUE=date or Apple's year 1604. */
    private fun dateValue(d: String, v4: Boolean): String = when {
        v4 && d.startsWith("--") -> ":--" + d.substring(2).replace("-", "")
        v4 -> ":" + d.replace("-", "")
        d.startsWith("--") -> ";X-APPLE-OMIT-YEAR=1604:1604-" + d.substring(2)
        else -> ";VALUE=date:$d"
    }

    /** A photo for a card: its bytes and media type (image/jpeg or image/png). */
    class Photo(val data: ByteArray, val type: String)

    /**
     * One contact as vCard [version] "3.0" (default) or "4.0".
     * @param uid used unless the contact's raw lines have a UID of their own
     * @param categories the contact's address books
     */
    fun toVcard(c: JSONObject, uid: String, categories: Collection<String>, photo: Photo?, version: String = "3.0"): String {
        val v4 = version == "4.0"
        val lines = ArrayList<String>()
        lines.add("BEGIN:VCARD")
        lines.add("VERSION:" + if (v4) "4.0" else "3.0")
        lines.add("PRODID:-//mycontact.monster//monster-proxy//EN")
        val n = c.optJSONObject("n")
        val company = if (s(n, "c").isEmpty()) "" else join(" ", s(n, "c"), s(n, "lf"))
        lines.add("FN:" + esc(formattedName(c)))
        lines.add("N:" + listOf("f", "g", "m", "p", "s").joinToString(";") { esc(s(n, it)) })
        if (v4 && company.isNotEmpty()) lines.add("KIND:org")
        if (nickname(c).isNotEmpty()) lines.add("NICKNAME:" + esc(nickname(c)))
        // how to address the person (docs/profile-more-draft.md §3)
        if (s(n, "pr").isNotEmpty()) lines.add((if (v4) "PRONOUNS:" else "X-PRONOUNS:") + esc(s(n, "pr")))
        val form = s(n, "ad").ifEmpty { firstValue(c, "ad") }
        if (form in Contact.ADDRESS_FORMS) lines.add("X-FORM-OF-ADDRESS:$form")
        if (s(n, "pg").isNotEmpty()) lines.add("X-PHONETIC-FIRST-NAME:" + esc(s(n, "pg")))
        if (s(n, "pf").isNotEmpty()) lines.add("X-PHONETIC-LAST-NAME:" + esc(s(n, "pf")))
        val org = first(c, "o")
        val orgName = company.ifEmpty { s(org, "c") }
        if (orgName.isNotEmpty()) lines.add("ORG:" + esc(orgName) + (if (s(org, "d").isEmpty()) "" else ";" + esc(s(org, "d"))))
        if (s(org, "ti").isNotEmpty()) lines.add("TITLE:" + esc(s(org, "ti")))
        if (company.isNotEmpty()) lines.add("X-ABShowAs:COMPANY")
        var item = 0
        // a custom entry: TYPE=pref / PREF=1 goes before the value
        fun custom(prop: String, label: String, e: JSONObject? = null) {
            item++
            val p = if (e == null) prop else prop.substringBefore(':') + pref(e, v4) + ":" + prop.substringAfter(':')
            lines.add("item$item.$p")
            lines.add("item$item.X-ABLabel:" + esc(label))
        }
        fun types(t: String) = if (v4) t.lowercase(Locale.ROOT) else t
        // the preferred entry: 3.0 ",pref" in TYPE, 4.0 PREF=1 (docs/profile-more-draft.md §3)
        fun typePref(e: JSONObject) = if (!e.optBoolean("pf")) "" else if (v4) ";PREF=1" else ",pref"
        // Invoice: TYPE=x-invoice
        fun place(t: String, other: String) = when (t) {
            "Invoice" -> "x-invoice"
            else -> types(other)
        }
        for (p in Json.objects(c.optJSONArray("p"))) {
            if (s(p, "t") == "Custom") custom("TEL:" + esc(s(p, "n")), s(p, "l"), p)
            else lines.add("TEL;TYPE=" + types(PHONE_TYPES[s(p, "t")] ?: "VOICE") + typePref(p) + ":" + esc(s(p, "n")))
        }
        for (m in Json.objects(c.optJSONArray("m"))) {
            if (s(m, "a").isEmpty()) continue // an individual address not given to this account
            if (s(m, "t") == "Custom") custom("EMAIL:" + esc(s(m, "a")), s(m, "l"), m)
            else lines.add("EMAIL;TYPE=" + (if (v4) "" else "INTERNET,") + place(s(m, "t"), if (s(m, "t") == "Work") "WORK" else "HOME") + typePref(m) + ":" + esc(s(m, "a")))
        }
        for (a in Json.objects(c.optJSONArray("a"))) {
            val value = listOf(esc(s(a, "po")), "", esc(s(a, "s")), esc(s(a, "c")), esc(s(a, "r")), esc(s(a, "pc")), esc(s(a, "co"))).joinToString(";")
            if (s(a, "t") == "Custom") custom("ADR:$value", s(a, "l"))
            else lines.add("ADR;TYPE=" + place(s(a, "t"), if (s(a, "t") == "Home") "HOME" else "WORK") + ":" + value)
        }
        // one position per card: the first address that has one (as the app's and the web's export)
        Json.objects(c.optJSONArray("a")).firstNotNullOfOrNull { Geo.parse(it.optString("ge")) }?.let { (lat, lon) ->
            val ll = num(lat) + (if (v4) "," else ";") + num(lon)
            lines.add(if (v4) "GEO:geo:$ll" else "GEO:$ll")
        }
        for (w in Json.objects(c.optJSONArray("w"))) {
            if (s(w, "t") == "Custom") custom("URL:" + esc(s(w, "u")), s(w, "l"))
            else lines.add("URL" + (if (s(w, "t") == "Work") ";TYPE=" + types("WORK") else "") + ":" + esc(s(w, "u")))
        }
        writeNewer(c, lines, v4)
        writeMore(c, lines, v4)
        writeKeys(c, lines, v4)
        for (cp in Json.objects(c.optJSONArray("cp"))) {
            val label = join(" – ", s(cp, "l").ifEmpty { s(cp, "t") }, s(cp, "nm"))
            if (s(cp, "p").isNotEmpty()) custom("TEL:" + esc(s(cp, "p")), label)
            if (s(cp, "m").isNotEmpty()) custom("EMAIL:" + esc(s(cp, "m")), label)
        }
        for (e in Json.objects(c.optJSONArray("e"))) {
            if (s(e, "t") != "Birthday") continue
            val d = s(e, "d")
            if (!BDAY.matches(d)) continue // a date, nothing else, goes into the line
            lines.add("BDAY" + dateValue(d, v4))
            break
        }
        // more dates: an anniversary as X-ANNIVERSARY, one with a label as an Apple date with its label
        var date = 0
        for (e in Json.objects(c.optJSONArray("e"))) {
            val d = s(e, "d")
            if (!BDAY.matches(d)) continue
            when (s(e, "t")) {
                "Anniversary" -> lines.add("X-ANNIVERSARY" + dateValue(d, v4))
                "Custom" -> {
                    date++
                    lines.add("date$date.X-ABDATE" + dateValue(d, v4))
                    lines.add("date$date.X-ABLabel:" + esc(s(e, "l")))
                }
            }
        }
        // about me (n.ab), then an own contact's note after an empty line
        val note = listOf(s(n, "ab"), s(c, "nt")).filter { it.isNotEmpty() }.joinToString("\n\n")
        if (note.isNotEmpty()) lines.add("NOTE:" + esc(note))
        if (categories.isNotEmpty()) lines.add("CATEGORIES:" + categories.joinToString(",") { esc(it) })
        var hasUid = false
        for (line in Json.strings(c.optJSONArray("raw") ?: JSONArray())) {
            if (!safeRawLine(line)) continue
            val upper = line.uppercase(Locale.ROOT)
            if (upper.startsWith("UID:") || upper.startsWith("UID;")) hasUid = true
            lines.add(line)
        }
        if (!hasUid) lines.add("UID:" + esc(uid))
        if (photo != null) {
            val b64 = Base64.getEncoder().encodeToString(photo.data)
            val png = photo.type == "image/png"
            lines.add(if (v4) "PHOTO:data:${if (png) "image/png" else "image/jpeg"};base64,$b64" else "PHOTO;ENCODING=b;TYPE=${if (png) "PNG" else "JPEG"}:$b64")
        }
        lines.add("END:VCARD")
        val out = StringBuilder()
        for (line in lines) out.append(fold(line)).append("\r\n")
        return out.toString()
    }

    private fun num(d: Double): String = java.math.BigDecimal(d.toString()).stripTrailingZeros().toPlainString()
}
