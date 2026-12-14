package monster.mycontact.proxy

import org.json.JSONObject

/**
 * Desk phone directories (local-proxy-draft.md §2), ported from the server's CardDav.java (`phonebook`): names and
 * phone numbers only, read-only, behind the same passwords as CardDAV.
 *
 * ```
 * /dav/phonebook/yealink.xml                    Yealink remote phonebook (up to three numbers per entry)
 * /dav/phonebook/snom.xml                       Snom directory (one entry per number, the type in the name)
 * /dav/phonebook/grandstream.xml                Grandstream phonebook; Grandstream asks for {path}/phonebook.xml,
 * /dav/phonebook/grandstream/phonebook.xml        so this too
 * /dav/phonebook/{book}/yealink.xml …           the same for one address book (its id, as in the CardDAV path)
 * ```
 *
 * Without a book: every contact of the chosen address books once (as LDAP's ou=contacts). Fritz!Box uses CardDAV.
 */
object Phones {
    const val PREFIX = "/dav/phonebook/"
    const val CONTENT_TYPE = "text/xml; charset=utf-8"
    val KINDS = listOf("yealink", "snom", "grandstream")

    /** One entry: the contact's name and its numbers as (type, dialable number, label). */
    class Entry(val given: String, val family: String, val display: String, val numbers: List<Triple<String, String, String>>)

    /** The answer for a path under /dav/phonebook/ (GET or HEAD). */
    fun handle(r: CardDav.Request, v: CardDav.View): CardDav.Response {
        if (r.method != "GET" && r.method != "HEAD") return CardDav.Response(405, headers = mapOf("Allow" to "GET, HEAD"))
        val parts = r.path.removePrefix(PREFIX).split('/').filter { it.isNotEmpty() }
        var book: AddressBook? = null
        var rest = parts
        if (parts.size >= 2 && parts[0] !in KINDS) {
            book = v.book(parts[0]) ?: return CardDav.Response(404, "No such address book", CardDav.TEXT)
            rest = parts.drop(1)
        }
        val kind = when {
            rest.size == 1 -> rest[0].removeSuffix(".xml")
            rest.size == 2 && rest[1] == "phonebook.xml" -> rest[0]
            else -> ""
        }
        val cards = cards(v, book)
        val body = render(kind, cards) ?: return CardDav.Response(404, "Not found", CardDav.TEXT)
        return CardDav.Response(200, if (r.method == "HEAD") "" else body, CONTENT_TYPE)
    }

    /** The contacts of one book, or of every chosen book once. */
    fun cards(v: CardDav.View, book: AddressBook?): List<Card> {
        val s = v.snapshot ?: return emptyList()
        if (book != null) return s.cardsIn(book.id)
        val seen = HashSet<String>()
        return v.books.flatMap { s.cardsIn(it.id) }.filter { seen.add(it.name) }
    }

    /** The directory in [kind]'s format (yealink, snom, grandstream), or null for an unknown kind. */
    fun render(kind: String, cards: List<Card>): String? {
        val out = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        when (kind) {
            "yealink" -> {
                out.append("<YealinkIPPhoneBook>\n<Title>mycontact.monster</Title>\n<Menu Name=\"mycontact.monster\">\n")
                for (e in entries(cards)) {
                    out.append("<Unit Name=\"").append(x(e.display)).append('"')
                    for (i in 0 until 3) out.append(" Phone").append(i + 1).append("=\"").append(if (i < e.numbers.size) x(e.numbers[i].second) else "").append('"')
                    out.append(" default_photo=\"Resource:\"/>\n")
                }
                out.append("</Menu>\n</YealinkIPPhoneBook>\n")
            }
            "snom" -> {
                out.append("<SnomIPPhoneDirectory>\n<Title>mycontact.monster</Title>\n<Prompt>Prompt</Prompt>\n")
                for (e in entries(cards)) {
                    for (n in e.numbers) {
                        val name = if (e.numbers.size > 1) e.display + " (" + typeLabel(n) + ")" else e.display
                        out.append("<DirectoryEntry><Name>").append(x(name)).append("</Name><Telephone>").append(x(n.second)).append("</Telephone></DirectoryEntry>\n")
                    }
                }
                out.append("</SnomIPPhoneDirectory>\n")
            }
            "grandstream" -> {
                out.append("<AddressBook>\n")
                for (e in entries(cards)) {
                    out.append("<Contact><LastName>").append(x(e.family.ifEmpty { e.display })).append("</LastName><FirstName>").append(x(e.given)).append("</FirstName>")
                    for (n in e.numbers) {
                        val type = when (typeLabel(n)) {
                            "Mobile" -> "Cell"
                            "Home" -> "Home"
                            else -> "Work"
                        }
                        out.append("<Phone type=\"").append(type).append("\"><phonenumber>").append(x(n.second)).append("</phonenumber><accountindex>1</accountindex></Phone>")
                    }
                    out.append("</Contact>\n")
                }
                out.append("</AddressBook>\n")
            }
            else -> return null
        }
        return out.toString()
    }

    private fun dialable(number: String) = number.replace(Regex("[^0-9+*#]"), "")

    /** A string value as Jackson's asText(default): missing or null gives the default, anything else its text. */
    private fun text(o: JSONObject?, k: String, default: String = ""): String {
        val v = o?.opt(k) ?: return default
        return if (v == JSONObject.NULL) default else v.toString()
    }

    /** As the server's entries(): contacts with a name and at least one number, sorted by name (case ignored). */
    fun entries(cards: List<Card>): List<Entry> {
        val result = ArrayList<Entry>()
        for (card in cards) {
            val c = card.contact
            val n = c.optJSONObject("n")
            val company = text(n, "c")
            val given = if (company.isEmpty()) text(n, "g") else ""
            val family = if (company.isEmpty()) text(n, "f") else company
            val display = "$given $family".trim().ifEmpty { text(c, "nk") }
            val numbers = ArrayList<Triple<String, String, String>>()
            c.optJSONArray("p")?.let { a ->
                for (i in 0 until a.length()) {
                    val p = a.optJSONObject(i) ?: continue
                    val number = dialable(text(p, "n"))
                    if (number.isNotEmpty()) numbers.add(Triple(text(p, "t"), number, text(p, "l")))
                }
            }
            c.optJSONArray("cp")?.let { a ->
                for (i in 0 until a.length()) {
                    val cp = a.optJSONObject(i) ?: continue
                    val number = dialable(text(cp, "p"))
                    val label = text(cp, "nm", text(cp, "l", text(cp, "t")))
                    if (number.isNotEmpty()) numbers.add(Triple("Work", number, label))
                }
            }
            if (numbers.isEmpty() || display.isEmpty()) continue
            result.add(Entry(given, family, display, numbers))
        }
        return result.sortedWith { a, b -> a.display.compareTo(b.display, ignoreCase = true) }
    }

    private fun typeLabel(n: Triple<String, String, String>): String {
        if (n.third.isNotEmpty()) return n.third
        return when (n.first) {
            "Mobile", "Mobile work" -> "Mobile"
            "Home" -> "Home"
            "Fax", "Fax work" -> "Fax"
            else -> "Work"
        }
    }

    /**
     * XML text and attribute values: & < > " escaped as the server does, and characters XML 1.0 does not allow at all
     * (control characters, lone surrogates, U+FFFE/U+FFFF) left out, so a stray one in a name cannot break the file.
     */
    fun x(s: String): String {
        val out = StringBuilder(s.length + 16)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (Character.isHighSurrogate(ch) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) {
                out.append(ch).append(s[i + 1])
                i += 2
                continue
            }
            when {
                ch == '&' -> out.append("&amp;")
                ch == '<' -> out.append("&lt;")
                ch == '>' -> out.append("&gt;")
                ch == '"' -> out.append("&quot;")
                ch == '\t' || ch == '\n' || ch == '\r' -> out.append(ch)
                ch < ' ' || Character.isSurrogate(ch) || ch == '￾' || ch == '￿' -> {}
                else -> out.append(ch)
            }
            i++
        }
        return out.toString()
    }
}
