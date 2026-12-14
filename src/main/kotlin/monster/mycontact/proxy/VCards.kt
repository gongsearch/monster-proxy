package monster.mycontact.proxy

import monster.mycontact.android.e2e.Geo
import monster.mycontact.android.e2e.Json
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

    /** Without control characters other than the line break (escaped by esc): none can end a line or a card early. */
    private fun controlFree(v: String): String {
        val out = StringBuilder(v.length)
        for (ch in v) if (ch == '\n' || (ch.code >= 0x20 && ch.code != 0x7f && ch.code != 0x85 && ch != ' ' && ch != ' ')) out.append(ch)
        return out.toString()
    }

    fun esc(v: String?): String = controlFree((v ?: "").replace("\r\n", "\n").replace('\r', '\n'))
        .replace("\\", "\\\\").replace("\n", "\\n").replace(",", "\\,").replace(";", "\\;")

    /** A kept line of an imported card: one line, and not one that ends or starts a card (security review 2026-12-09). */
    private fun safeRawLine(line: String): Boolean {
        val upper = line.uppercase(Locale.ROOT)
        return line.isNotEmpty() && controlFree(line) == line && line.indexOf('\n') < 0 &&
            !upper.startsWith("BEGIN:") && !upper.startsWith("END:") && !upper.startsWith("VERSION:") && !upper.startsWith("PRODID:")
    }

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
        val fn = company.ifEmpty { person }.ifEmpty { s(c, "nk") }
        if (fn.isNotEmpty()) return fn
        return s(first(c, "p"), "n").ifEmpty { s(first(c, "m"), "a") }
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
        if (s(c, "nk").isNotEmpty()) lines.add("NICKNAME:" + esc(s(c, "nk")))
        val org = first(c, "o")
        val orgName = company.ifEmpty { s(org, "c") }
        if (orgName.isNotEmpty()) lines.add("ORG:" + esc(orgName) + (if (s(org, "d").isEmpty()) "" else ";" + esc(s(org, "d"))))
        if (s(org, "ti").isNotEmpty()) lines.add("TITLE:" + esc(s(org, "ti")))
        if (company.isNotEmpty()) lines.add("X-ABShowAs:COMPANY")
        var item = 0
        fun custom(prop: String, label: String) {
            item++
            lines.add("item$item.$prop")
            lines.add("item$item.X-ABLabel:" + esc(label))
        }
        fun types(t: String) = if (v4) t.lowercase(Locale.ROOT) else t
        for (p in Json.objects(c.optJSONArray("p"))) {
            if (s(p, "t") == "Custom") custom("TEL:" + esc(s(p, "n")), s(p, "l"))
            else lines.add("TEL;TYPE=" + types(PHONE_TYPES[s(p, "t")] ?: "VOICE") + ":" + esc(s(p, "n")))
        }
        for (m in Json.objects(c.optJSONArray("m"))) {
            if (s(m, "a").isEmpty()) continue // an individual address not given to this account
            if (s(m, "t") == "Custom") custom("EMAIL:" + esc(s(m, "a")), s(m, "l"))
            else lines.add("EMAIL;TYPE=" + (if (v4) "" else "INTERNET,") + types(if (s(m, "t") == "Work") "WORK" else "HOME") + ":" + esc(s(m, "a")))
        }
        for (a in Json.objects(c.optJSONArray("a"))) {
            val value = listOf(esc(s(a, "po")), "", esc(s(a, "s")), esc(s(a, "c")), esc(s(a, "r")), esc(s(a, "pc")), esc(s(a, "co"))).joinToString(";")
            if (s(a, "t") == "Custom") custom("ADR:$value", s(a, "l"))
            else lines.add("ADR;TYPE=" + types(if (s(a, "t") == "Home") "HOME" else "WORK") + ":" + value)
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
        for (cp in Json.objects(c.optJSONArray("cp"))) {
            val label = join(" – ", s(cp, "l").ifEmpty { s(cp, "t") }, s(cp, "nm"))
            if (s(cp, "p").isNotEmpty()) custom("TEL:" + esc(s(cp, "p")), label)
            if (s(cp, "m").isNotEmpty()) custom("EMAIL:" + esc(s(cp, "m")), label)
        }
        for (e in Json.objects(c.optJSONArray("e"))) {
            if (s(e, "t") != "Birthday") continue
            val d = s(e, "d")
            if (!BDAY.matches(d)) continue // a date, nothing else, goes into the line
            lines.add(when {
                v4 && d.startsWith("--") -> "BDAY:--" + d.substring(2).replace("-", "")
                v4 -> "BDAY:" + d.replace("-", "")
                d.startsWith("--") -> "BDAY;X-APPLE-OMIT-YEAR=1604:1604-" + d.substring(2)
                else -> "BDAY;VALUE=date:$d"
            })
            break
        }
        if (s(c, "nt").isNotEmpty()) lines.add("NOTE:" + esc(s(c, "nt")))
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
