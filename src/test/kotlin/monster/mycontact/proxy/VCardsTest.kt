package monster.mycontact.proxy

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VCardsTest {
    private val anna = JSONObject()
        .put("n", JSONObject().put("g", "Anna").put("f", "Müller; Smith").put("p", "Dr."))
        .put("nk", "Annie")
        .put("o", JSONArray().put(JSONObject().put("c", "ACME, Inc.").put("d", "R&D").put("ti", "Chief")))
        .put("p", JSONArray().put(JSONObject().put("t", "Mobile").put("n", "+49 170 1234567")).put(JSONObject().put("t", "Custom").put("l", "Boat").put("n", "+1 555")))
        .put("m", JSONArray().put(JSONObject().put("t", "Work").put("a", "anna@acme.example")).put(JSONObject().put("id", "e9").put("t", "Home").put("al", 1)))
        .put("a", JSONArray().put(JSONObject().put("t", "Home").put("s", "Hauptstraße 1").put("c", "Hamburg").put("pc", "20095").put("co", "DE").put("ge", "53.55,10")))
        .put("e", JSONArray().put(JSONObject().put("t", "Birthday").put("d", "--04-30")))
        .put("nt", "line one\nline two")
        .put("raw", JSONArray().put("X-SOCIAL:anna").put("END:VCARD").put("BEGIN:VCARD").put("X-EVIL:a\u0000b"))

    private fun unfolded(card: String) = card.replace("\r\n ", "")

    @Test
    fun version3() {
        val card = VCards.toVcard(anna, "mycontact-r-1", listOf("Personal", "Work, private"), VCards.Photo(byteArrayOf(1, 2, 3), "image/jpeg"))
        val text = unfolded(card)
        assertTrue(card.startsWith("BEGIN:VCARD\r\nVERSION:3.0\r\n"))
        assertTrue(card.endsWith("END:VCARD\r\n"))
        assertTrue(text.contains("\r\nFN:Dr. Anna Müller\\; Smith\r\n"))
        assertTrue(text.contains("\r\nN:Müller\\; Smith;Anna;;Dr.;\r\n"))
        assertTrue(text.contains("\r\nORG:ACME\\, Inc.;R&D\r\n"))
        assertTrue(text.contains("\r\nTEL;TYPE=CELL:+49 170 1234567\r\n"))
        assertTrue(text.contains("\r\nitem1.TEL:+1 555\r\nitem1.X-ABLabel:Boat\r\n"))
        assertTrue(text.contains("\r\nEMAIL;TYPE=INTERNET,WORK:anna@acme.example\r\n"))
        assertTrue("an individual address not given to me is left out", text.split("EMAIL").size == 2)
        assertTrue(text.contains("\r\nADR;TYPE=HOME:;;Hauptstraße 1;Hamburg;;20095;DE\r\n"))
        assertTrue(text.contains("\r\nGEO:53.55;10\r\n"))
        assertTrue(text.contains("\r\nBDAY;X-APPLE-OMIT-YEAR=1604:1604-04-30\r\n"))
        assertTrue(text.contains("\r\nNOTE:line one\\nline two\r\n"))
        assertTrue(text.contains("\r\nCATEGORIES:Personal,Work\\, private\r\n"))
        assertTrue(text.contains("\r\nX-SOCIAL:anna\r\n"))
        assertTrue(text.contains("\r\nUID:mycontact-r-1\r\n"))
        assertTrue(text.contains("\r\nPHOTO;ENCODING=b;TYPE=JPEG:AQID\r\n"))
        // raw lines that would end or start a card, or carry control characters, are dropped
        assertEquals(1, Regex("END:VCARD").findAll(card).count())
        assertEquals(1, Regex("BEGIN:VCARD").findAll(card).count())
        assertFalse(card.contains("X-EVIL"))
    }

    @Test
    fun version4() {
        val card = unfolded(VCards.toVcard(anna, "u1", emptyList(), VCards.Photo(byteArrayOf(1, 2, 3), "image/png"), "4.0"))
        assertTrue(card.contains("\r\nVERSION:4.0\r\n"))
        assertTrue(card.contains("\r\nTEL;TYPE=cell:+49 170 1234567\r\n"))
        assertTrue(card.contains("\r\nEMAIL;TYPE=work:anna@acme.example\r\n"))
        assertTrue(card.contains("\r\nGEO:geo:53.55,10\r\n"))
        assertTrue(card.contains("\r\nBDAY:--0430\r\n"))
        assertTrue(card.contains("\r\nPHOTO:data:image/png;base64,AQID\r\n"))
    }

    @Test
    fun foldsAt75OctetsWithoutSplittingCharacters() {
        val long = JSONObject().put("n", JSONObject().put("g", "ü".repeat(100)))
        val card = VCards.toVcard(long, "u", emptyList(), null)
        for (line in card.split("\r\n")) assertTrue(line, line.toByteArray(Charsets.UTF_8).size <= 75)
        assertTrue(unfolded(card).contains("FN:" + "ü".repeat(100)))
    }

    @Test
    fun companyAndFallbackNames() {
        val company = JSONObject().put("n", JSONObject().put("c", "Monster GmbH").put("lf", "& Co. KG"))
        val text = VCards.toVcard(company, "u", emptyList(), null)
        assertTrue(text.contains("FN:Monster GmbH & Co. KG\r\n"))
        assertTrue(text.contains("X-ABShowAs:COMPANY"))
        assertTrue(VCards.toVcard(company, "u", emptyList(), null, "4.0").contains("KIND:org"))
        val onlyNumber = JSONObject().put("p", JSONArray().put(JSONObject().put("t", "Home").put("n", "123")))
        assertTrue(VCards.toVcard(onlyNumber, "u", emptyList(), null).contains("FN:123\r\n"))
    }

    @Test
    fun ownUidIsKept() {
        val c = JSONObject().put("n", JSONObject().put("g", "X")).put("raw", JSONArray().put("UID:client-chosen"))
        val text = VCards.toVcard(c, "ours", emptyList(), null)
        assertTrue(text.contains("UID:client-chosen"))
        assertFalse(text.contains("UID:ours"))
    }

    /**
     * Nickname, phonetic name, social media, messengers, bank accounts, payment handles and more dates (API
     * docs/profile-fields-draft.md §3): the lines of the shared vectors (the app's copy of the API repo's
     * dev/profile-fields-vectors.json), and what the app's Vcard reads back from a card written here (a CardDAV round trip).
     */
    @Test
    fun profileFields() {
        // the proxy's own copy (test resources), so the public repository's build has it too
        val vectors = JSONObject(VCardsTest::class.java.getResource("/profile-fields-vectors.json")!!.readText())
        val case = vectors.getJSONArray("vcard").getJSONObject(0)
        val profile = case.getJSONObject("profile")
        val lines = unfolded(VCards.toVcard(profile, "u", emptyList(), null)).split("\r\n")
        for (i in 0 until case.getJSONArray("lines").length()) {
            val line = case.getJSONArray("lines").getString(i)
            assertTrue(line, line in lines)
        }
        val v4 = unfolded(VCards.toVcard(profile, "u", emptyList(), null, "4.0")).split("\r\n")
        assertTrue(v4.toString(), "X-ANNIVERSARY:20100612" in v4 && "date1.X-ABDATE:--0726" in v4)
        for (card in listOf(VCards.toVcard(profile, "u", emptyList(), null), VCards.toVcard(profile, "u", emptyList(), null, "4.0"))) {
            val back = monster.mycontact.android.e2e.Vcard.parseVcards(card).contacts.single()
            for (list in listOf("sm", "im", "ba", "pa", "e")) assertEquals(list, profile.getJSONArray(list).length(), back.getJSONArray(list).length())
            assertEquals("Muster;Meier", back.getJSONObject("n").getString("pf"))
            assertEquals("Annie", back.getString("nk"))
        }
    }

    @Test
    fun publicKeys() {
        // API docs/pgp-keys-draft.md §4, the proxy's own copy of dev/pgp-vectors.json
        val v = JSONObject(VCardsTest::class.java.getResource("/pgp-vectors.json")!!.readText()).getJSONObject("vcard")
        val w = v.getJSONObject("write")
        val profile = JSONObject().put("n", JSONObject().put("g", "Ann")).put("pk", w.getJSONArray("entries"))
        for ((version, expected) in listOf("3.0" to w.getJSONObject("lines").getJSONArray("3.0"), "4.0" to w.getJSONObject("lines").getJSONArray("4.0"))) {
            val lines = unfolded(VCards.toVcard(profile, "u", emptyList(), null, version)).split("\r\n").filter { it.startsWith("key") }
            assertEquals(version, (0 until expected.length()).map { expected.getString(it) }, lines)
            // read back with the app's code: the same keys
            val back = monster.mycontact.android.e2e.Vcard.parseVcards(VCards.toVcard(profile, "u", emptyList(), null, version)).contacts.single()
            val fps = (0 until back.getJSONArray("pk").length()).map { back.getJSONArray("pk").getJSONObject(it).getString("fp") }
            assertEquals(version, (0 until w.getJSONArray("entries").length()).map { w.getJSONArray("entries").getJSONObject(it).getString("fp") }, fps)
        }
        val read = v.getJSONArray("read")
        for (i in 0 until read.length()) {
            val c = read.getJSONObject(i)
            val contact = monster.mycontact.android.e2e.Vcard.parseVcards(c.getString("card")).contacts.single()
            val got = contact.optJSONArray("pk") ?: org.json.JSONArray()
            assertEquals(c.getString("name"), c.getJSONArray("pk").length(), got.length())
            for (j in 0 until got.length()) assertEquals(c.getString("name"), c.getJSONArray("pk").getJSONObject(j).getString("fp"), got.getJSONObject(j).getString("fp"))
        }
    }

    /**
     * Addressing, business and family fields (API docs/profile-more-draft.md §3, §7): the lines of the proxy's own copy
     * of dev/profile-more-vectors.json in 3.0, the 4.0 properties, and what the shared Vcard reads back of both.
     */
    @Test
    fun profileMore() {
        val v = JSONObject(VCardsTest::class.java.getResource("/profile-more-vectors.json")!!.readText())
        for (i in 0 until v.getJSONArray("vcard").length()) {
            val case = v.getJSONArray("vcard").getJSONObject(i)
            val profile = case.getJSONObject("profile")
            val lines = unfolded(VCards.toVcard(profile, "u", emptyList(), null)).split("\r\n")
            for (j in 0 until case.getJSONArray("lines").length()) {
                val line = case.getJSONArray("lines").getString(j)
                assertTrue(line + "\n" + lines.joinToString("\n"), line in lines)
            }
            for (j in 0 until case.getJSONArray("absent").length()) {
                val start = case.getJSONArray("absent").getString(j)
                assertFalse(start, lines.any { it.startsWith(start) })
            }
            val v4 = unfolded(VCards.toVcard(profile, "u", emptyList(), null, "4.0")).split("\r\n")
            for (line in listOf("PRONOUNS:she/her", "TEL;TYPE=home,voice;PREF=1:+49 30 1234567", "TZ:Europe/Berlin", "LANG;PREF=1;X-LEVEL=native:de",
                "LANG;PREF=3;X-LEVEL=basic:pt-BR", "book1.CALURI:https://cal.example/anna", "RELATED;TYPE=spouse;VALUE=text:Max Muster",
                "RELATED;TYPE=kin;VALUE=text:Tom")) assertTrue(line + "\n" + v4.joinToString("\n"), line in v4)
            for (card in listOf(VCards.toVcard(profile, "u", emptyList(), null), VCards.toVcard(profile, "u", emptyList(), null, "4.0"))) {
                val back = monster.mycontact.android.e2e.Vcard.parseVcards(card).contacts.single()
                for (list in listOf("lg", "bk", "tx", "rl", "wl", "sz")) assertEquals(list, profile.getJSONArray(list).length(), back.getJSONArray(list).length())
                assertEquals("she/her", back.getJSONObject("n").getString("pr"))
                assertEquals("Europe/Berlin", back.getJSONObject("rh").getString("tz"))
                assertTrue(back.getJSONArray("p").getJSONObject(1).optBoolean("pf"))
            }
        }
    }
}
