package com.paradoxdatasystems.bookeduptexter

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    @Test fun parsesOutbox() {
        val o = Protocol.parseOutbox(
            """{"messages":[{"id":123,"phone":"+19405550199","body":"Hi Ana, see you at 2pm"},
               {"id":124,"phone":"(940) 555-0100","body":"Reminder"}],"count":2}"""
        )
        assertEquals(2, o.messages.size)
        assertEquals(Protocol.OutboxMessage(123, "+19405550199", "Hi Ana, see you at 2pm"), o.messages[0])
        assertEquals("9405550100", o.messages[1].phone)
        assertTrue(o.invalidIds.isEmpty())
        assertNull(o.note)
    }

    @Test fun emptyOutboxWithNote() {
        val o = Protocol.parseOutbox("""{"messages":[],"count":0,"note":"Automatic texts are off"}""")
        assertTrue(o.messages.isEmpty())
        assertEquals("Automatic texts are off", o.note)
    }

    @Test fun missingMessagesArrayIsEmpty() {
        assertTrue(Protocol.parseOutbox("""{"count":0}""").messages.isEmpty())
    }

    @Test fun badEntriesAreReportedOrSkipped() {
        val o = Protocol.parseOutbox(
            """{"messages":[
                {"id":"77","phone":"+1 940 555 0101","body":"string id ok"},
                {"id":78,"phone":"","body":"no phone"},
                {"id":79,"phone":"+19405550102","body":"   "},
                {"id":80,"phone":"call me","body":"bad phone"},
                {"phone":"+19405550103","body":"no id"},
                {"id":1.5,"phone":"+19405550104","body":"fractional id"},
                "not an object",
                {"id":77,"phone":"+19405550101","body":"duplicate id in batch"}
            ]}"""
        )
        assertEquals(listOf(77L), o.messages.map { it.id })
        assertEquals("+19405550101", o.messages[0].phone)
        assertEquals(listOf(78L, 79L, 80L), o.invalidIds)
    }

    @Test(expected = Protocol.BadResponse::class)
    fun notJsonThrows() {
        Protocol.parseOutbox("<html>502 Bad Gateway</html>")
    }

    @Test fun cleanPhone() {
        assertEquals("+19405550199", Protocol.cleanPhone(" +1 (940) 555-0199 "))
        assertEquals("9405550199", Protocol.cleanPhone("940.555.0199"))
        assertNull(Protocol.cleanPhone("1+2"))
        assertNull(Protocol.cleanPhone("12"))
        assertNull(Protocol.cleanPhone("+1234567890123456"))
        assertNull(Protocol.cleanPhone("555-CALL"))
        assertNull(Protocol.cleanPhone(null))
    }

    @Test fun buildsReport() {
        val json = Protocol.buildReport(
            listOf(ReportQueue.Item(123, true, null), ReportQueue.Item(124, false, "Generic failure"))
        )
        val arr = JSONObject(json).getJSONArray("results")
        assertEquals(2, arr.length())
        assertEquals(123L, arr.getJSONObject(0).getLong("id"))
        assertTrue(arr.getJSONObject(0).getBoolean("ok"))
        assertFalse(arr.getJSONObject(0).has("error"))
        assertFalse(arr.getJSONObject(1).getBoolean("ok"))
        assertEquals("Generic failure", arr.getJSONObject(1).getString("error"))
    }

    @Test fun pairRequestAndResponse() {
        val req = JSONObject(Protocol.buildPairRequest("123456", "Pixel 9"))
        assertEquals("123456", req.getString("code"))
        assertEquals("Pixel 9", req.getString("device_name"))

        val p = Protocol.parsePairing(
            """{"key":"s3cret","business":"Sunset Hair","server":"https://app.paradoxdatasystems.com/"}""",
            "https://fallback.example"
        )
        assertEquals("s3cret", p.key)
        assertEquals("Sunset Hair", p.business)
        assertEquals("https://app.paradoxdatasystems.com", p.server)

        val noServer = Protocol.parsePairing("""{"key":"k","business":"B"}""", "https://fallback.example")
        assertEquals("https://fallback.example", noServer.server)
        val httpServer = Protocol.parsePairing("""{"key":"k","business":"B","server":"http://evil.example"}""", "https://a.example")
        assertEquals("https://a.example", httpServer.server)
    }

    @Test(expected = Protocol.BadResponse::class)
    fun pairingWithoutKeyThrows() {
        Protocol.parsePairing("""{"business":"B"}""", "https://a.example")
    }

    @Test fun pairCode() {
        assertEquals("123456", Protocol.cleanPairCode("123 456"))
        assertEquals("123456", Protocol.cleanPairCode("123-456"))
        assertNull(Protocol.cleanPairCode("12345"))
        assertNull(Protocol.cleanPairCode("12345a"))
    }

    @Test fun errorMessage() {
        assertEquals("That code has expired", Protocol.parseError("""{"error":"That code has expired"}"""))
        assertNull(Protocol.parseError("""{"ok":false}"""))
        assertNull(Protocol.parseError("Too Many Requests"))
        assertNull(Protocol.parseError(null))
    }

    @Test fun normalizeServer() {
        assertEquals("https://app.paradoxdatasystems.com", Protocol.normalizeServer("https://app.paradoxdatasystems.com/"))
        assertEquals("https://app.paradoxdatasystems.com", Protocol.normalizeServer("app.paradoxdatasystems.com"))
        assertEquals("https://example.com:8443/bookedup", Protocol.normalizeServer("https://Example.com:8443/bookedup/?x=1#f"))
        assertEquals("https://example.com", Protocol.normalizeServer("https://example.com:443"))
        assertNull(Protocol.normalizeServer("http://example.com"))
        assertNull(Protocol.normalizeServer("javascript:alert(1)"))
        assertNull(Protocol.normalizeServer("https://user:pw@example.com"))
        assertNull(Protocol.normalizeServer(""))
        assertNull(Protocol.normalizeServer(null))
    }

    @Test fun parsesLatest() {
        val l = Protocol.parseLatest(
            """{"versionCode":3,"versionName":"1.2.0","url":"https://app.paradoxdatasystems.com/texter/BookedUp-Texter.apk","notes":"Fixes"}"""
        )
        assertEquals(3, l.versionCode)
        assertEquals("1.2.0", l.versionName)
        assertEquals("Fixes", l.notes)
    }

    @Test(expected = Protocol.BadResponse::class)
    fun latestRejectsHttpUrl() {
        Protocol.parseLatest("""{"versionCode":3,"versionName":"1.2.0","url":"http://x.example/a.apk"}""")
    }

    @Test fun pairLink() {
        val p = Protocol.pairFromLink("https://app.paradoxdatasystems.com/", " k3y ", "Sunset  Hair+Studio", "your business")!!
        assertEquals("k3y", p.key)
        assertEquals("https://app.paradoxdatasystems.com", p.server)
        assertEquals("Sunset Hair Studio", p.business)
        assertEquals(Protocol.DEFAULT_SERVER, Protocol.pairFromLink(null, "k", null, "x")!!.server)
        assertEquals("x", Protocol.pairFromLink(null, "k", "  ", "x")!!.business)
    }

    @Test fun pairLinkRejectsBadInput() {
        assertNull(Protocol.pairFromLink("http://app.paradoxdatasystems.com", "k", "B", "x"))
        assertNull(Protocol.pairFromLink("ftp://example.com", "k", "B", "x"))
        assertNull(Protocol.pairFromLink(null, "", "B", "x"))
        assertNull(Protocol.pairFromLink(null, null, "B", "x"))
        assertNull(Protocol.pairFromLink(null, "k".repeat(600), "B", "x"))
    }

    @Test fun defaultServerCheck() {
        assertTrue(Protocol.isDefaultServer("https://app.paradoxdatasystems.com"))
        assertTrue(Protocol.isDefaultServer("https://APP.paradoxdatasystems.com/"))
        assertFalse(Protocol.isDefaultServer("https://app.paradoxdatasystems.com.evil.example"))
        assertFalse(Protocol.isDefaultServer("https://app.paradoxdatasystems.com:8443"))
        assertFalse(Protocol.isDefaultServer("https://app.paradoxdatasystems.com/other"))
        assertFalse(Protocol.isDefaultServer("https://example.com"))
    }

    // ---- the business's look (Nov 28 2026)

    private val lookJson = """{"mode":"dark","accent":"#e63946","on_accent":"#FFFFFF","accent_text":"#E63946",
        "bg":"#121212","surface":"#1E1E1E","ink":"#EDE6D6","muted":"#A39E94","border":"#2E2E2E","tint":"#2A1C1D",
        "tint_ink":"#FFB3B8","font":"bebas","font_upper":true,
        "font_url":"https://app.paradoxdatasystems.com/static/fonts/bebas.ttf"}"""

    @Test fun outboxCarriesTheLook() {
        val o = Protocol.parseOutbox("""{"messages":[],"look":$lookJson}""")
        assertTrue(o.hasLook)
        val l = o.look!!
        assertTrue(l.dark && l.fontUpper)
        assertEquals("#E63946", l.accent)
        assertEquals("bebas", l.font)
        assertEquals(l, Protocol.parseLookJson(l.toJson()))
    }

    @Test fun nullLookMeansTheAppsOwnColours() {
        val o = Protocol.parseOutbox("""{"messages":[],"look":null}""")
        assertTrue(o.hasLook)
        assertNull(o.look)
        assertFalse(Protocol.parseOutbox("""{"messages":[]}""").hasLook)
    }

    @Test fun badLookIsIgnored() {
        assertNull(Protocol.parseLook(JSONObject(lookJson.replace("#e63946", "red"))))
        val noUrl = Protocol.parseLook(JSONObject(lookJson.replace("https://app", "http://app")))!!
        assertEquals("", noUrl.fontUrl)
        assertEquals("", Protocol.parseLook(JSONObject(lookJson.replace("bebas\",", "../x\",")))!!.font)
    }

    @Test fun pairingCarriesTheLook() {
        val p = Protocol.parsePairing("""{"key":"k","business":"Ink","server":"https://app.paradoxdatasystems.com","look":$lookJson}""", "https://x.com")
        assertEquals("bebas", p.look!!.font)
    }
}
