package monster.mycontact.android.e2e

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * vCard import and export as the web's src/composables/vcard.js: parseVcards reads vCard 2.1, 3.0 and 4.0 into the
 * contact format of the API, toVcard writes a contact as vCard 3.0 (for the readable export, §11.4). Both must give
 * the same as the web, so the JavaScript semantics (UTF-16 slicing, JS trim and \s, TextDecoder labels) are kept.
 */
object Vcard {
    private fun esc(v: Any?): String = (if (v == null || v == JSONObject.NULL) "" else v.toString())
        .replace("\\", "\\\\").replace("\n", "\\n").replace(Regex("([,;])"), "\\\\$1")

    /** Folds at 75 characters. */
    private fun fold(line: String): String {
        val out = ArrayList<String>()
        var rest = line
        while (rest.length > 75) {
            out.add(rest.substring(0, 75))
            rest = " " + rest.substring(75)
        }
        out.add(rest)
        return out.joinToString("\r\n")
    }

    private val PHONE_TYPES = mapOf("Mobile" to "CELL", "Mobile work" to "CELL,WORK", "Fax" to "FAX", "Fax work" to "FAX,WORK", "Work" to "WORK,VOICE",
        "Home" to "HOME,VOICE", "Company main" to "MAIN", "Assistant" to "X-ASSISTANT")

    /** A coordinate as JavaScript prints it ("52", not "52.0"; never an exponent: at most 6 decimals, Geo). */
    private fun jsNumber(d: Double): String = java.math.BigDecimal(d.toString()).stripTrailingZeros().toPlainString()

    private fun str(o: JSONObject?, k: String): String = o?.optString(k, "")?.takeIf { it != "null" } ?: ""

    /** A date property's parameters and value as BDAY is written: VALUE=date, or Apple's year 1604 for "no year". */
    private fun dateValue(d: String): String = if (d.startsWith("--")) ";X-APPLE-OMIT-YEAR=1604:1604-${d.substring(2)}" else ";VALUE=date:$d"

    /** A parameter value: in double quotes when it holds ; : or , (double quotes cannot be in it). */
    private fun param(value: String): String {
        val v = value.replace("\"", "")
        return if (v.any { it == ';' || it == ':' || it == ',' }) "\"$v\"" else v
    }

    /** Social media, messengers, bank accounts and payment handles (docs/profile-fields-draft.md §3). */
    private fun writeNewer(c: JSONObject, lines: MutableList<String>) {
        for (s in Json.objects(c.optJSONArray("sm"))) {
            if (str(s, "u").isEmpty()) continue
            lines.add("X-SOCIALPROFILE;TYPE=${param(if (str(s, "t") == "Custom") str(s, "l") else str(s, "t").lowercase())}:${esc(str(s, "u"))}")
        }
        for (m in Json.objects(c.optJSONArray("im"))) {
            if (str(m, "h").isEmpty()) continue
            val scheme = when (str(m, "t")) {
                "XMPP" -> "xmpp"
                "Matrix" -> "matrix"
                else -> "x-apple"
            }
            lines.add("IMPP;X-SERVICE-TYPE=${param(if (str(m, "t") == "Custom") str(m, "l") else str(m, "t"))}:$scheme:${esc(str(m, "h"))}")
        }
        var bank = 0
        for (b in Json.objects(c.optJSONArray("ba"))) {
            if (listOf("ib", "bi", "ho", "bn").all { str(b, it).isEmpty() }) continue
            bank++
            for ((key, prop) in listOf("ib" to "X-IBAN", "bi" to "X-BIC", "ho" to "X-ACCOUNT-HOLDER", "bn" to "X-BANK-NAME")) {
                if (str(b, key).isNotEmpty()) lines.add("bank$bank.$prop:${esc(str(b, key))}")
            }
            lines.add("bank$bank.X-ABLabel:" + esc(if (str(b, "t") == "Custom") str(b, "l") else str(b, "t").lowercase()))
        }
        var pay = 0
        for (x in Json.objects(c.optJSONArray("pa"))) {
            if (str(x, "v").isEmpty()) continue
            pay++
            when (str(x, "t")) {
                "PayPal" -> lines.addAll(listOf("pay$pay.URL:https://paypal.me/${esc(str(x, "v"))}", "pay$pay.X-ABLabel:PayPal"))
                "Lightning" -> lines.addAll(listOf("pay$pay.URL:lightning:${esc(str(x, "v"))}", "pay$pay.X-ABLabel:Lightning"))
                else -> lines.addAll(listOf("pay$pay.X-PAYMENT:${esc(str(x, "v"))}", "pay$pay.X-ABLabel:${esc(str(x, "l"))}"))
            }
        }
    }

    fun toVcard(c: JSONObject): String {
        val lines = mutableListOf("BEGIN:VCARD", "VERSION:3.0")
        val n = c.optJSONObject("n") ?: JSONObject()
        val company = if (str(n, "c").isNotEmpty()) listOf(str(n, "c"), str(n, "lf")).filter { it.isNotEmpty() }.joinToString(" ") else ""
        // the nickname: own contacts keep it in nk, a profile (and what others share) in n.nn
        val nickname = str(c, "nk").ifEmpty { str(n, "nn") }
        val fn = company.ifEmpty { listOf("p", "g", "m", "f", "s").map { str(n, it) }.filter { it.isNotEmpty() }.joinToString(" ") }.ifEmpty { nickname }
        lines.add("FN:" + esc(fn))
        lines.add("N:" + listOf("f", "g", "m", "p", "s").joinToString(";") { esc(str(n, it)) })
        if (nickname.isNotEmpty()) lines.add("NICKNAME:" + esc(nickname))
        if (str(n, "pg").isNotEmpty()) lines.add("X-PHONETIC-FIRST-NAME:" + esc(str(n, "pg")))
        if (str(n, "pf").isNotEmpty()) lines.add("X-PHONETIC-LAST-NAME:" + esc(str(n, "pf")))
        val org = Json.objects(c.optJSONArray("o")).firstOrNull()
        if (company.isNotEmpty() || str(org, "c").isNotEmpty()) {
            lines.add("ORG:" + esc(company.ifEmpty { str(org, "c") }) + if (str(org, "d").isNotEmpty()) ";" + esc(str(org, "d")) else "")
        }
        if (str(org, "ti").isNotEmpty()) lines.add("TITLE:" + esc(str(org, "ti")))
        var item = 0
        fun custom(prop: String, value: String, label: String) {
            item++
            lines.add("item$item.$prop:$value")
            lines.add("item$item.X-ABLabel:" + esc(label))
        }
        for (p in Json.objects(c.optJSONArray("p"))) {
            if (str(p, "t") == "Custom") custom("TEL", esc(str(p, "n")), str(p, "l"))
            else lines.add("TEL;TYPE=${PHONE_TYPES[str(p, "t")] ?: "VOICE"}:${esc(str(p, "n"))}")
        }
        for (m in Json.objects(c.optJSONArray("m"))) {
            if (str(m, "t") == "Custom") custom("EMAIL", esc(str(m, "a")), str(m, "l"))
            else lines.add("EMAIL;TYPE=INTERNET,${if (str(m, "t") == "Work") "WORK" else "HOME"}:${esc(str(m, "a"))}")
        }
        for (a in Json.objects(c.optJSONArray("a"))) {
            val value = listOf(str(a, "po"), "", str(a, "s"), str(a, "c"), str(a, "r"), str(a, "pc"), str(a, "co")).joinToString(";") { esc(it) }
            if (str(a, "t") == "Custom") custom("ADR", value, str(a, "l"))
            else lines.add("ADR;TYPE=${if (str(a, "t") == "Home") "HOME" else "WORK"}:$value")
        }
        // vCard 3.0 has one position per card: the first address that has one (after the addresses, as the web writes it)
        Json.objects(c.optJSONArray("a")).firstNotNullOfOrNull { Geo.parse(it.optString("ge")) }?.let { lines.add("GEO:${jsNumber(it.first)};${jsNumber(it.second)}") }
        for (w in Json.objects(c.optJSONArray("w"))) {
            if (str(w, "t") == "Custom") custom("URL", esc(str(w, "u")), str(w, "l"))
            else lines.add("URL${if (str(w, "t") == "Work") ";TYPE=WORK" else ""}:${esc(str(w, "u"))}")
        }
        writeNewer(c, lines)
        for (cp in Json.objects(c.optJSONArray("cp"))) {
            val label = listOf(str(cp, "l").ifEmpty { str(cp, "t") }, str(cp, "nm")).filter { it.isNotEmpty() }.joinToString(" – ")
            if (str(cp, "p").isNotEmpty()) custom("TEL", esc(str(cp, "p")), label)
            if (str(cp, "m").isNotEmpty()) custom("EMAIL", esc(str(cp, "m")), label)
        }
        Json.objects(c.optJSONArray("e")).firstOrNull { str(it, "t") == "Birthday" }?.let { b -> lines.add("BDAY" + dateValue(str(b, "d"))) }
        var date = 0
        for (e in Json.objects(c.optJSONArray("e"))) {
            val d = str(e, "d")
            if (d.isEmpty()) continue
            if (str(e, "t") == "Anniversary") lines.add("X-ANNIVERSARY" + dateValue(d))
            else if (str(e, "t") == "Custom") {
                date++
                lines.add("date$date.X-ABDATE" + dateValue(d))
                lines.add("date$date.X-ABLabel:" + esc(str(e, "l")))
            }
        }
        if (str(c, "nt").isNotEmpty()) lines.add("NOTE:" + esc(str(c, "nt")))
        for (raw in Json.strings(c.optJSONArray("raw"))) lines.add(raw)
        lines.add("END:VCARD")
        return lines.joinToString("\r\n") { fold(it) } + "\r\n"
    }

    // ------------------------------------------------------------------ import

    /** A .vcf file read: its contacts and the number of cards skipped (no name, phone or mail). */
    data class Parsed(val contacts: List<JSONObject>, val skipped: Int)

    // the server's limits (OwnContacts.java): longer values are cut, so a contact is not rejected for one long field
    private const val MAX_NAME = 100
    private const val MAX_PREFIX = 50
    private const val MAX_LABEL = 64
    private const val MAX_PHONE = 40
    private const val MAX_MAIL = 254
    private const val MAX_STREET = 200
    private const val MAX_PC = 20
    private const val MAX_PLACE = 100
    private const val MAX_URL = 512
    private const val MAX_NOTE = 4000
    private const val MAX_RAW_LINE = 2000
    private const val MAX_ENTRIES = 50
    private const val MAX_RAW = 200
    private const val MAX_DATES = 10

    // properties that are read into fields (or not worth keeping as lines: a photo is read separately, the rest is regenerated)
    private val KNOWN = setOf("BEGIN", "END", "VERSION", "N", "FN", "NICKNAME", "ORG", "TITLE", "TEL", "EMAIL", "ADR", "URL", "BDAY", "NOTE",
        "PHOTO", "LOGO", "PRODID", "REV", "X-ABLABEL", "LABEL")

    /** JavaScript's white space (String.trim, \s): Kotlin's trim() differs (no U+FEFF, but U+001C..U+001F). */
    private fun jsSpace(c: Char): Boolean = c == ' ' || c in '\t'..'\r' || c == ' ' || c == ' ' || c in ' '..' ' ||
        c == ' ' || c == ' ' || c == ' ' || c == ' ' || c == '　' || c == '﻿'

    private const val JS_SPACE = "[\\t-\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]"

    // JavaScript's "." (no line terminators; Java's also stops at U+0085), and \z as JavaScript's "$" without the m flag
    private const val JS_DOT = "[^\\n\\r\\u2028\\u2029]"

    private fun jsTrim(s: String): String = s.trim { jsSpace(it) }

    /** Lower case of A-Z only: the web's /…/i regexes fold ASCII only, Kotlin's ignoreCase folds more (e.g. U+017F). */
    private fun asciiLower(s: String): String = String(CharArray(s.length) { s[it].let { c -> if (c in 'A'..'Z') c + 32 else c } })

    private fun startsWithAscii(s: String, prefix: String): Boolean = s.length >= prefix.length && asciiLower(s.substring(0, prefix.length)) == prefix

    /** JS `(s || "").trim().slice(0, max)`: slices UTF-16 units, so a surrogate pair at the end can be cut as on the web. */
    private fun cut(s: String?, max: Int): String = jsTrim(s ?: "").let { if (it.length > max) it.substring(0, max) else it }

    /** Joins folded lines (a line starting with a space or tab continues the previous one; quoted-printable uses "=" at the end). */
    private fun unfold(text: String): List<String> {
        val lines = ArrayList<String>()
        for (line in text.replace(Regex("\r\n?"), "\n").split("\n")) {
            val last = lines.size - 1
            if ((line.startsWith(" ") || line.startsWith("\t")) && last >= 0) lines[last] += line.substring(1)
            else if (last >= 0 && asciiLower(lines[last].substringBefore(':')).contains("encoding=quoted-printable") && lines[last].endsWith("=")) {
                lines[last] = lines[last].substring(0, lines[last].length - 1) + line
            } else lines.add(line)
        }
        return lines.filter { jsTrim(it).isNotEmpty() }
    }

    private fun hex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun decodeQuotedPrintable(value: String, charset: String?): String {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            if (value[i] == '=' && i + 2 < value.length && hex(value[i + 1]) && hex(value[i + 2])) {
                bytes.write(value.substring(i + 1, i + 3).toInt(16))
                i += 2
            } else bytes.write(value[i].code and 0xff)
            i++
        }
        return decode(bytes.toByteArray(), charset)
    }

    // TextDecoder's labels (WHATWG Encoding) of the charsets a vCard may name, as Java charsets; others decode as UTF-8, as on the web
    private val ENCODINGS: Map<String, String> = HashMap<String, String>().apply {
        fun add(java: String, vararg labels: String) = labels.forEach { put(it, java) }
        add("UTF-8", "unicode-1-1-utf-8", "unicode11utf8", "unicode20utf8", "utf-8", "utf8", "x-unicode20utf8")
        // ISO-8859-1 and ASCII mean windows-1252 to a browser
        add("windows-1252", "ansi_x3.4-1968", "ascii", "cp1252", "cp819", "csisolatin1", "ibm819", "iso-8859-1", "iso-ir-100", "iso8859-1",
            "iso88591", "iso_8859-1", "iso_8859-1:1987", "l1", "latin1", "us-ascii", "windows-1252", "x-cp1252")
        add("ISO-8859-2", "csisolatin2", "iso-8859-2", "iso-ir-101", "iso8859-2", "iso88592", "iso_8859-2", "iso_8859-2:1987", "l2", "latin2")
        add("ISO-8859-5", "csisolatincyrillic", "cyrillic", "iso-8859-5", "iso-ir-144", "iso8859-5", "iso88595", "iso_8859-5", "iso_8859-5:1988")
        add("ISO-8859-7", "csisolatingreek", "ecma-118", "elot_928", "greek", "greek8", "iso-8859-7", "iso-ir-126", "iso8859-7", "iso88597",
            "iso_8859-7", "iso_8859-7:1987", "sun_eu_greek")
        add("ISO-8859-15", "csisolatin9", "iso-8859-15", "iso8859-15", "iso885915", "iso_8859-15", "l9")
        add("windows-1250", "cp1250", "windows-1250", "x-cp1250")
        add("windows-1251", "cp1251", "windows-1251", "x-cp1251")
        add("windows-1253", "cp1253", "windows-1253", "x-cp1253")
        add("windows-1254", "cp1254", "csisolatin5", "iso-8859-9", "iso-ir-148", "iso8859-9", "iso88599", "iso_8859-9", "iso_8859-9:1989", "l5",
            "latin5", "windows-1254", "x-cp1254")
        add("windows-1257", "cp1257", "windows-1257", "x-cp1257")
        add("KOI8-R", "cskoi8r", "koi", "koi8", "koi8-r", "koi8_r")
        add("KOI8-U", "koi8-ru", "koi8-u")
        add("UTF-16LE", "csunicode", "iso-10646-ucs-2", "ucs-2", "unicode", "unicodefeff", "utf-16", "utf-16le")
        add("UTF-16BE", "unicodefffe", "utf-16be")
        add("windows-31j", "csshiftjis", "ms932", "ms_kanji", "shift-jis", "shift_jis", "sjis", "windows-31j", "x-sjis")
        add("EUC-JP", "cseucpkdfmtjapanese", "euc-jp", "x-euc-jp")
        add("GB18030", "chinese", "csgb2312", "csiso58gb231280", "gb2312", "gb_2312", "gb_2312-80", "gbk", "iso-ir-58", "x-gbk", "gb18030")
        add("Big5-HKSCS", "big5", "big5-hkscs", "cn-big5", "csbig5", "x-x-big5")
        add("x-windows-949", "cseuckr", "csksc56011987", "euc-kr", "iso-ir-149", "korean", "ks_c_5601-1987", "ks_c_5601-1989", "ksc5601", "ksc_5601",
            "windows-949")
    }

    /** As `new TextDecoder(charset || "utf-8").decode(bytes)`, falling back to UTF-8 for a label it does not know. */
    private fun decode(bytes: ByteArray, charset: String?): String {
        val label = if (charset.isNullOrEmpty()) "utf-8" else asciiLower(charset.trim { it == ' ' || it == '\t' || it == '\n' || it == '\u000C' || it == '\r' })
        val name = ENCODINGS[label] ?: "UTF-8"
        val text = if (name == "UTF-8") utf8(bytes) else Charset.forName(name).newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes)).toString()
        if (name.startsWith("windows-125")) {
            // a browser's windows-125x has the C1 controls where Java's has holes (single bytes: text[i] is bytes[i])
            return String(CharArray(text.length) { i -> val b = bytes[i].toInt() and 0xff; if (text[i] == '�' && b in 0x80..0x9f) b.toChar() else text[i] })
        }
        // TextDecoder drops a byte order mark of its encoding
        return if ((name == "UTF-8" || name == "UTF-16LE" || name == "UTF-16BE") && text.startsWith("﻿")) text.substring(1) else text
    }

    /**
     * UTF-8 as the WHATWG Encoding decoder (TextDecoder) reads it: each maximal invalid subpart becomes one U+FFFD.
     * Java's decoder differs there (e.g. an encoded surrogate ED A0 80 is one U+FFFD in Java, three in a browser).
     */
    private fun utf8(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size)
        var needed = 0
        var seen = 0
        var cp = 0
        var lower = 0x80
        var upper = 0xBF
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xff
            if (needed == 0) {
                when (b) {
                    in 0x00..0x7F -> out.append(b.toChar())
                    in 0xC2..0xDF -> {
                        needed = 1
                        cp = b and 0x1F
                    }
                    in 0xE0..0xEF -> {
                        if (b == 0xE0) lower = 0xA0
                        if (b == 0xED) upper = 0x9F
                        needed = 2
                        cp = b and 0xF
                    }
                    in 0xF0..0xF4 -> {
                        if (b == 0xF0) lower = 0x90
                        if (b == 0xF4) upper = 0x8F
                        needed = 3
                        cp = b and 0x7
                    }
                    else -> out.append('\uFFFD')
                }
                i++
                continue
            }
            if (b !in lower..upper) {
                // the byte is read again as the start of the next sequence
                needed = 0
                seen = 0
                cp = 0
                lower = 0x80
                upper = 0xBF
                out.append('\uFFFD')
                continue
            }
            lower = 0x80
            upper = 0xBF
            cp = (cp shl 6) or (b and 0x3F)
            seen++
            i++
            if (seen == needed) {
                out.appendCodePoint(cp)
                needed = 0
                seen = 0
                cp = 0
            }
        }
        if (needed != 0) out.append('\uFFFD')
        return out.toString()
    }

    /** Splits at unescaped separators and unescapes (\n, \, \; \:). */
    private fun split(value: String, separator: Char): List<String> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                val n = value[++i]
                current.append(if (n == 'n' || n == 'N') '\n' else n)
            } else if (c == separator) {
                parts.add(current.toString())
                current.setLength(0)
            } else current.append(c)
            i++
        }
        parts.add(current.toString())
        return parts
    }

    private fun unescape(value: String): String = split(value, '\u0000')[0]

    /** One content line; types are upper case, the original line is kept for unknown properties. */
    private class Line(val group: String, val name: String, val params: Map<String, List<String>>, val types: List<String>, val value: String, val line: String)

    /** Splits at separators outside double quotes (a quoted parameter value may hold ; : ,). */
    private fun splitQuoted(text: String, separator: Char): List<String> {
        val parts = mutableListOf(StringBuilder())
        var inQuotes = false
        for (c in text) {
            if (c == '"') inQuotes = !inQuotes
            if (c == separator && !inQuotes) parts.add(StringBuilder()) else parts.last().append(c)
        }
        return parts.map { it.toString() }
    }

    private fun parseLine(line: String): Line? {
        var inQuotes = false
        var colon = -1
        for (i in line.indices) {
            if (line[i] == '"') inQuotes = !inQuotes
            else if (line[i] == ':' && !inQuotes) {
                colon = i
                break
            }
        }
        if (colon < 0) return null
        val head = splitQuoted(line.substring(0, colon), ';').toMutableList()
        var name = head.removeAt(0)
        var group = ""
        if (name.contains('.')) {
            val dot = name.lastIndexOf('.')
            group = name.substring(0, dot)
            name = name.substring(dot + 1)
        }
        val params = HashMap<String, List<String>>()
        val types = ArrayList<String>()
        for (p in head) {
            val eq = p.indexOf('=')
            val key = (if (eq < 0) "TYPE" else p.substring(0, eq)).uppercase()
            // a quoted TYPE list ("cell,work", vCard 4.0) is a list too; elsewhere (X-SERVICE-TYPE, the TYPE of
            // X-SOCIALPROFILE, which holds a label) a comma inside quotes belongs to the value
            val raw = if (eq < 0) p else p.substring(eq + 1)
            val list = key == "TYPE" && name.uppercase() != "X-SOCIALPROFILE"
            val values = (if (list) raw.split(',') else splitQuoted(raw, ',')).map { it.replace("\"", "") }
            params[key] = (params[key] ?: emptyList()) + values
            if (key == "TYPE") values.mapTo(types) { it.uppercase() }
        }
        var value = line.substring(colon + 1)
        if (params["ENCODING"].orEmpty().any { asciiLower(it).contains("quoted-printable") }) value = decodeQuotedPrintable(value, params["CHARSET"]?.get(0))
        return Line(group.uppercase(), name.uppercase(), params, types, value, line)
    }

    private fun type(t: String, label: String? = null): JSONObject = JSONObject().put("t", t).also { if (label != null) it.put("l", label) }

    private fun phoneType(types: List<String>, label: String?): JSONObject {
        if (label != null) return type("Custom", cut(label, MAX_LABEL))
        if ("CELL" in types && "WORK" in types) return type("Mobile work")
        if ("CELL" in types) return type("Mobile")
        if ("FAX" in types) return type(if ("WORK" in types) "Fax work" else "Fax")
        if ("MAIN" in types) return type("Company main")
        if ("WORK" in types) return type("Work")
        if ("HOME" in types) return type("Home")
        if ("PAGER" in types) return type("Custom", "Pager")
        return type("Mobile")
    }

    private fun placeType(types: List<String>, label: String?): JSONObject = when {
        label != null -> type("Custom", cut(label, MAX_LABEL))
        "WORK" in types -> type("Work")
        else -> type("Home")
    }

    private val TIME = Regex("T$JS_DOT*\\z")
    private val FULL_DATE = Regex("(\\d{4})-?(\\d{2})-?(\\d{2})")
    private val NO_YEAR = Regex("--(\\d{2})-?(\\d{2})")

    /** YYYY-MM-DD, YYYYMMDD, --MMDD, --MM-DD or with a time; Apple's year 1604 means "no year". */
    private fun birthday(value: String, params: Map<String, List<String>>): String? {
        val v = TIME.replaceFirst(jsTrim(value), "")
        val full = FULL_DATE.matchEntire(v)
        val noYear = if (full == null) NO_YEAR.matchEntire(v) else null
        val (y, month, day) = when {
            full != null -> {
                val (yy, mm, dd) = full.destructured
                Triple(if (yy == "1604" || yy in params["X-APPLE-OMIT-YEAR"].orEmpty()) "" else yy, mm, dd)
            }
            noYear != null -> Triple("", noYear.groupValues[1], noYear.groupValues[2])
            else -> return null
        }
        return if (validDate(y, month.toInt(), day.toInt())) (if (y.isEmpty()) "--$month-$day" else "$y-$month-$day") else null
    }

    /** The web's isValidDate (dates.js): a real date (29 February only in leap years or without a year), from 1900, not in the future. */
    private fun validDate(year: String, month: Int, day: Int): Boolean {
        if (day == 0 || month == 0) return false
        val y = if (year.isEmpty()) 2000 else year.toInt()
        if (year.isNotEmpty() && y < 1900) return false
        val date = try {
            LocalDate.of(y, month, day)
        } catch (e: java.time.DateTimeException) {
            return false
        }
        return year.isEmpty() || date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() <= System.currentTimeMillis()
    }

    private val VCARD_GEO = Regex("^(?:[gG][eE][oO]:)?$JS_SPACE*(-?[\\d.]+)$JS_SPACE*[;,]$JS_SPACE*(-?[\\d.]+)")

    /** A vCard GEO value (3.0 "lat;lon", 4.0 "geo:lat,lon") as a position text, or null (the web's fromVcardGeo). */
    private fun fromVcardGeo(value: String): String? {
        val m = VCARD_GEO.find(jsTrim(value)) ?: return null
        // JavaScript's Number(): "1." is 1, ".", "1.2.3" are NaN
        val lat = m.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val lon = m.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val text = Geo.format(lat, lon)
        return if (Math.abs(lat) <= 90 && Math.abs(lon) <= 180 && Geo.valid(text)) text else null
    }

    // an embedded photo is read up to this size (base64 characters: about 2 MiB of image, Photos.MAX_BYTES)
    private const val MAX_PHOTO = (2 * 1024 * 1024 + 2) / 3 * 4
    private val IMAGE_TYPES = mapOf("JPEG" to "image/jpeg", "JPG" to "image/jpeg", "PNG" to "image/png", "GIF" to "image/gif", "WEBP" to "image/webp",
        "BMP" to "image/bmp", "HEIC" to "image/heic", "HEIF" to "image/heif")
    private val DATA_URI = Regex("^data:([a-z]+/[a-z0-9.+-]+)?(?:;[^,;]*)*;base64,", RegexOption.IGNORE_CASE)
    private val IMAGE_TYPE_PARAM = Regex("IMAGE/[A-Z0-9.+-]+")
    private val IMAGE_MEDIATYPE = Regex("image/[a-z0-9.+-]+")
    private val BASE64 = Regex("[A-Za-z0-9+/]+={0,2}")
    private val SPACES = Regex("$JS_SPACE+")

    /**
     * An embedded photo: {t: MIME type, data: base64}, or null (the web's photoOf). vCard 2.1/3.0: ENCODING=b or
     * BASE64 with TYPE=JPEG; 4.0: a data: URI. Links are not followed: reading a file must not reach other servers.
     */
    private fun photoOf(l: Line): JSONObject? {
        var value = jsTrim(l.value)
        var type: String? = null
        val data = DATA_URI.find(value)
        if (data != null) {
            type = data.groupValues[1].lowercase().ifEmpty { null }
            value = value.substring(data.value.length)
        } else if ((l.params["ENCODING"] ?: emptyList()).none { asciiLower(it) == "b" || asciiLower(it) == "base64" }) return null
        val mediatype = ((l.params["MEDIATYPE"] ?: emptyList()).firstOrNull() ?: "").lowercase()
        if (type == null && IMAGE_MEDIATYPE.matches(mediatype)) type = mediatype
        if (type == null) type = l.types.firstNotNullOfOrNull { t -> IMAGE_TYPES[t] ?: if (IMAGE_TYPE_PARAM.matches(t)) t.lowercase() else null } ?: "image/jpeg"
        value = value.replace(SPACES, "")
        if (value.isEmpty() || value.length > MAX_PHOTO || !BASE64.matches(value)) return null
        return JSONObject().put("t", type).put("data", value)
    }

    // network and messenger names as vCards write them (lower case; Apple's older names too)
    private val SOCIAL_NAMES: Map<String, String> = Contact.SOCIAL_TYPES.filter { it != "Custom" }.associateBy { it.lowercase() } + ("twitter" to "X")
    private val MESSENGER_NAMES: Map<String, String> = Contact.MESSENGER_TYPES.filter { it != "Custom" }.associateBy { it.lowercase() } + ("jabber" to "XMPP")

    /** A known type from a name, else Custom with the name as label (none when there is no name). */
    private fun namedType(names: Map<String, String>, name: String?): JSONObject {
        val v = cut(name, MAX_LABEL)
        names[v.lowercase()]?.let { return type(it) }
        return if (v.isNotEmpty()) type("Custom", v) else type("Custom")
    }

    private val SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):($JS_DOT*)\\z")

    /** IMPP (docs/profile-fields-draft.md §3): the service type, else the scheme says which messenger. */
    private fun messengerOf(l: Line): JSONObject? {
        val value = jsTrim(unescape(l.value))
        val m = SCHEME.find(value)
        val handle = cut(if (m != null) m.groupValues[2].removePrefix("//") else value, 100)
        if (handle.isEmpty()) return null
        val service = l.params["X-SERVICE-TYPE"]?.firstOrNull()
        return namedType(MESSENGER_NAMES, service?.ifEmpty { null } ?: m?.groupValues?.get(1) ?: "").put("h", handle)
    }

    private val PAYPAL_URL = Regex("^(https?://)?(www\\.)?paypal\\.me/", RegexOption.IGNORE_CASE)

    /** A URL that is a payment handle (a PayPal or Lightning label, a paypal.me or lightning: link), or null. */
    private fun paymentOf(url: String, label: String?): JSONObject? {
        val lower = (label ?: "").lowercase()
        if (startsWithAscii(url, "lightning:") || lower == "lightning") {
            return type("Lightning").put("v", cut(if (startsWithAscii(url, "lightning:")) url.substring(10) else url, 200).lowercase())
        }
        if (PAYPAL_URL.containsMatchIn(url) || lower == "paypal") {
            val name = Contact.paypalName(if (startsWithAscii(url, "http:")) "https:" + url.substring(5) else url)
            return type("PayPal").put("v", name ?: cut(url, 200))
        }
        return null
    }

    /** A bank account's or a date's type from its label (one of [known], else Custom); null without a label. */
    private fun labelType(label: String, known: List<String>): JSONObject? {
        val v = cut(label, MAX_LABEL)
        known.firstOrNull { it.lowercase() == v.lowercase() }?.let { return type(it) }
        return if (v.isNotEmpty()) type("Custom", v) else null
    }

    private val APPLE_LABEL = Regex("_\\\$!<($JS_DOT*)>!\\\$_")

    /** One vCard (its unfolded lines) as a contact; null if it has nothing to show it by. */
    private fun toContact(lines: List<String>): JSONObject? {
        var n = JSONObject()
        val p = ArrayList<JSONObject>()
        val m = ArrayList<JSONObject>()
        val a = ArrayList<JSONObject>()
        val w = ArrayList<JSONObject>()
        val o = ArrayList<JSONObject>()
        val e = ArrayList<JSONObject>()
        val sm = ArrayList<JSONObject>()
        val im = ArrayList<JSONObject>()
        val pa = ArrayList<JSONObject>()
        val banks = LinkedHashMap<String, Pair<String, JSONObject>>() // item group → (group, bank account)
        fun bank(group: String): JSONObject {
            val key = group.ifEmpty { "#" + banks.size } // without a group, each line is its own account
            return banks.getOrPut(key) { group to JSONObject() }.second
        }
        val raw = ArrayList<String>()
        var nk: String? = null
        var nt: String? = null
        val labels = HashMap<String, String>()
        val parsed = lines.mapNotNull { parseLine(it) }
        for (l in parsed) {
            if (l.name == "X-ABLABEL" && l.group.isNotEmpty()) unescape(l.value).let { labels[l.group] = APPLE_LABEL.matchEntire(it)?.groupValues?.get(1) ?: it }
        }
        var fn = ""
        var geo: String? = null
        var photo: JSONObject? = null
        for (l in parsed) {
            // an empty label counts as none, as on the web
            val label = (if (l.group.isNotEmpty()) labels[l.group] else null)?.takeIf { it.isNotEmpty() }
            when (l.name) {
                "N" -> {
                    val parts = split(l.value, ';')
                    n.put("f", cut(parts.getOrNull(0), MAX_NAME)).put("g", cut(parts.getOrNull(1), MAX_NAME)).put("m", cut(parts.getOrNull(2), MAX_NAME))
                        .put("p", cut(parts.getOrNull(3), MAX_PREFIX)).put("s", cut(parts.getOrNull(4), MAX_PREFIX))
                }
                "FN" -> fn = cut(unescape(l.value), MAX_NAME)
                "NICKNAME" -> nk = cut(split(l.value, ',')[0], MAX_NAME)
                "X-PHONETIC-FIRST-NAME" -> n.put("pg", cut(unescape(l.value), MAX_NAME))
                "X-PHONETIC-LAST-NAME" -> n.put("pf", cut(unescape(l.value), MAX_NAME))
                "X-SOCIALPROFILE" -> {
                    val u = cut(unescape(l.value), 200)
                    if (u.isNotEmpty()) sm.add(namedType(SOCIAL_NAMES, l.params["TYPE"]?.firstOrNull() ?: "").put("u", u))
                }
                "IMPP" -> messengerOf(l)?.let { im.add(it) }
                "X-IBAN" -> bank(l.group).put("ib", cut(Contact.normalizeIban(unescape(l.value)), 34))
                "X-BIC" -> bank(l.group).put("bi", cut(Contact.normalizeBic(unescape(l.value)), 11))
                "X-ACCOUNT-HOLDER" -> bank(l.group).put("ho", cut(unescape(l.value), 100))
                "X-BANK-NAME" -> bank(l.group).put("bn", cut(unescape(l.value), 100))
                "X-PAYMENT" -> {
                    val v = cut(unescape(l.value), 200)
                    if (v.isNotEmpty()) pa.add((if (label != null) type("Custom", cut(label, MAX_LABEL)) else type("Custom")).put("v", v))
                }
                "ANNIVERSARY", "X-ANNIVERSARY", "X-ABDATE" -> {
                    val d = birthday(l.value, l.params)
                    val t = if (l.name == "X-ABDATE") labelType(label ?: "", listOf("Anniversary")) ?: type("Custom") else type("Anniversary")
                    if (d != null && e.size < MAX_DATES) e.add(t.put("d", d))
                    else if (l.line.length <= MAX_RAW_LINE && raw.size < MAX_RAW) raw.add(l.line)
                }
                "ORG" -> {
                    val parts = split(l.value, ';')
                    if (o.isEmpty()) o.add(JSONObject())
                    o[0].put("c", cut(parts.getOrNull(0), MAX_PLACE)).put("d", cut(parts.getOrNull(1), MAX_PLACE))
                }
                "TITLE" -> {
                    if (o.isEmpty()) o.add(JSONObject())
                    o[0].put("ti", cut(unescape(l.value), MAX_PLACE))
                }
                "TEL" -> {
                    val v = unescape(l.value)
                    val number = cut(if (startsWithAscii(v, "tel:")) v.substring(4) else v, MAX_PHONE)
                    if (number.isNotEmpty()) p.add(phoneType(l.types, label).put("n", number))
                }
                "EMAIL" -> {
                    val v = unescape(l.value)
                    val address = cut(if (startsWithAscii(v, "mailto:")) v.substring(7) else v, MAX_MAIL)
                    if (address.isNotEmpty()) m.add(placeType(l.types, label).put("a", address))
                }
                "ADR" -> {
                    val parts = split(l.value, ';')
                    val street = listOfNotNull(parts.getOrNull(2), parts.getOrNull(1)).filter { jsTrim(it).isNotEmpty() }.joinToString(", ")
                    val adr = placeType(l.types, label).put("po", cut(parts.getOrNull(0), MAX_PLACE)).put("s", cut(street, MAX_STREET))
                        .put("c", cut(parts.getOrNull(3), MAX_PLACE)).put("r", cut(parts.getOrNull(4), MAX_PLACE)).put("pc", cut(parts.getOrNull(5), MAX_PC))
                        .put("co", cut(parts.getOrNull(6), MAX_PLACE))
                    if (listOf("po", "s", "c", "pc", "co").any { adr.getString(it).isNotEmpty() }) a.add(adr)
                }
                "URL" -> {
                    val u = cut(unescape(l.value), MAX_URL)
                    val pay = if (u.isNotEmpty()) paymentOf(u, label) else null
                    if (pay != null) pa.add(pay)
                    else if (u.isNotEmpty()) w.add((if (label != null) type("Custom", cut(label, MAX_LABEL)) else type(if ("WORK" in l.types) "Work" else "Homepage")).put("u", u))
                }
                "BDAY" -> {
                    val d = birthday(l.value, l.params)
                    if (d != null && e.none { it.optString("t") == "Birthday" } && e.size < MAX_DATES) e.add(0, type("Birthday").put("d", d))
                    else if (l.line.length <= MAX_RAW_LINE) raw.add(l.line)
                }
                "NOTE" -> nt = cut(unescape(l.value), MAX_NOTE)
                // the first embedded one (the import stores it as the contact's photo); links and others are dropped
                "PHOTO" -> if (photo == null) photo = photoOf(l)
                "GEO" -> {
                    // one position per card: it goes to the first address (kept as it was when there is none)
                    val ge = fromVcardGeo(unescape(l.value))
                    if (ge != null && geo == null) geo = ge
                    else if (l.line.length <= MAX_RAW_LINE && raw.size < MAX_RAW) raw.add(l.line)
                }
                else -> if (l.name !in KNOWN && l.line.length <= MAX_RAW_LINE && raw.size < MAX_RAW) raw.add(l.line)
            }
        }
        val ba = ArrayList<JSONObject>()
        for ((group, account) in banks.values) {
            if (listOf("ib", "bi", "ho", "bn").none { account.optString(it).isNotEmpty() }) continue
            val t = labelType(if (group.isNotEmpty()) labels[group] ?: "" else "", listOf("Home", "Work")) ?: type("Home")
            for (k in account.keys()) t.put(k, account.get(k))
            ba.add(t)
        }
        geo?.let { if (a.isNotEmpty()) a[0].put("ge", it) else raw.add("GEO:" + it.replaceFirst(",", ";")) }
        val named = n.optString("g").isNotEmpty() || n.optString("f").isNotEmpty()
        if (!named && o.isNotEmpty() && o[0].optString("c").isNotEmpty()) {
            // a company without a person's name: the company is the contact's name
            n = JSONObject().put("c", o[0].getString("c"))
        } else if (!named && fn.isNotEmpty()) n.put("g", fn)
        for (key in n.keys().asSequence().toList()) if (n.getString(key).isEmpty()) n.remove(key)
        val c = JSONObject().put("n", n)
        for ((key, list) in listOf("p" to p, "m" to m, "a" to a, "w" to w, "o" to o, "sm" to sm, "im" to im, "ba" to ba, "pa" to pa)) if (list.isNotEmpty()) c.put(key, JSONArray(list.take(MAX_ENTRIES)))
        if (e.isNotEmpty()) c.put("e", JSONArray(e))
        if (raw.isNotEmpty()) c.put("raw", JSONArray(raw))
        nk?.let { c.put("nk", it) }
        nt?.let { c.put("nt", it) }
        photo?.let { c.put("photo", it) }
        val showable = listOf("g", "f", "c").any { n.optString(it).isNotEmpty() } || !nk.isNullOrEmpty() || o.isNotEmpty() || p.isNotEmpty() || m.isNotEmpty()
        return if (showable) c else null
    }

    /** A vCard (toVcard) with a photo inline (PHOTO;ENCODING=b as vCard 3.0 has it), added before END (the web's withPhoto). */
    fun withPhoto(card: String, image: ByteArray?, type: String?): String {
        if (image == null || image.isEmpty()) return card
        val line = "PHOTO;ENCODING=b;TYPE=${if (type == "image/png") "PNG" else "JPEG"}:" + java.util.Base64.getEncoder().encodeToString(image)
        val folded = mutableListOf(line.take(75))
        var i = 75
        while (i < line.length) {
            folded.add(" " + line.substring(i, minOf(line.length, i + 74)))
            i += 74
        }
        return card.removeSuffix("END:VCARD\r\n") + folded.joinToString("\r\n") + "\r\nEND:VCARD\r\n"
    }

    /** Contacts from the text of a .vcf file (skipped = cards without a name, phone or mail). */
    fun parseVcards(text: String): Parsed {
        val contacts = ArrayList<JSONObject>()
        var skipped = 0
        var card: MutableList<String>? = null
        for (line in unfold(text)) {
            val trimmed = asciiLower(jsTrim(line))
            if (trimmed == "begin:vcard") card = ArrayList()
            else if (trimmed == "end:vcard") {
                card?.let {
                    val c = toContact(it)
                    if (c != null) contacts.add(c) else skipped++
                }
                card = null
            } else card?.add(line)
        }
        return Parsed(contacts, skipped)
    }
}
