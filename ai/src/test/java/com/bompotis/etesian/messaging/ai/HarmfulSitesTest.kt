// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.ai

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HarmfulSitesTest {
    @get:Rule val folder = TemporaryFolder()
    private var body = "# Title\n\nevil.example\nBad.Shared.Example\n"
    private var code = 200
    private var time = 1_800_000_000_000L
    private val asked = ArrayList<Boolean>() // whether it was asked for only if it is another one

    private inner class Site : HttpURLConnection(URL("https://lists.example/a.txt")) {
        private val same get() = getRequestProperty("If-None-Match") == tag
        private val tag get() = "\"${body.hashCode()}\""
        override fun getResponseCode(): Int { asked += getRequestProperty("If-None-Match") != null; return if (code == 200 && same) 304 else code }
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
        override fun getHeaderField(name: String) = if (name == "ETag") tag else null
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
    }
    private val file by lazy { File(folder.root, "sites") }
    private val list by lazy { SiteList(file, "https://lists.example/a.txt", { Site() }, { time }) }

    @Test fun aSiteIsLookedUp() {
        assertNull("nothing is known yet", list.has("evil.example"))
        assertEquals(Long.MAX_VALUE, list.age())
        list.renew()
        for (s in listOf("evil.example", "EVIL.example.", "a.b.evil.example", "evil.example:8443", "www.bad.shared.example")) assertEquals(s, true, list.has(s))
        for (s in listOf("shared.example", "notevil.example", "evil.example.org", "example", "", ".", "..", "93.184.216.34", "[::1]:80", "a b.example", "a.".repeat(200) + "evil.example"))
            assertEquals(s, false, list.has(s))
    }

    @Test fun itIsRenewed() {
        list.renew()
        time += 1000
        assertEquals(1000, list.age())
        list.renew()
        assertEquals("the same one is not sent again", listOf(false, true), asked)
        assertEquals(0, list.age())
        assertEquals(true, list.has("evil.example"))
        // what is no list, or half of one, leaves the old one
        val whole = body
        for (b in listOf("<html><body>Too many requests</body></html>", "", "# nothing\n")) { body = b; assertThrows(IOException::class.java) { list.renew() } }
        body = whole; code = 503
        assertThrows(IOException::class.java) { list.renew() }
        assertEquals(true, list.has("evil.example"))
        code = 200; body = "a.example\nb.example\nc.example\nd.example\n"
        list.renew()
        assertEquals(false, list.has("evil.example"))
        body = "a.example\n"
        assertThrows(IOException::class.java) { list.renew() }
        assertEquals(true, list.has("d.example"))
        time += 15 * 24 * 3600_000L
        assertNull("too old to say anything", list.has("d.example"))
        list.delete()
        assertNull(list.has("a.example"))
    }

    @Test fun aFileThatIsNotWhole() {
        list.renew()
        val whole = file.readBytes()
        for (b in listOf(ByteArray(0), whole.copyOf(whole.size - 3), whole.copyOf(5), ByteArray(200))) { file.writeBytes(b); assertNull(list.has("evil.example")) }
        file.writeBytes(whole)
        assertEquals(true, list.has("evil.example"))
    }

    @Test fun whatCloudCompanionSays() {
        assertEquals(HarmfulSites.Found(true, listOf("One", "Two")), HarmfulSites.parse("""{"ready":true,"lists":["One","Two"]}"""))
        assertEquals(HarmfulSites.Found(false, emptyList()), HarmfulSites.parse("""{"ready":false,"lists":[]}"""))
        for (b in listOf("", "{}", "404 page not found", """{"error":"no"}""")) assertNull(b, HarmfulSites.parse(b))
        assertTrue(HarmfulSites.serves("""{"on":true,"lists":[{"name":"One"},{"name":"Two","ts":1800000000}]}"""))
        for (b in listOf("", "{}", """{"on":true,"lists":[{"name":"One"}]}""", """{"on":false,"lists":[{"name":"One","ts":1800000000}]}""")) assertFalse(b, HarmfulSites.serves(b))
    }

    @Test fun shieldsAnswer() {
        assertNull("no list there yet: the app looks further", Shield.answer(false, false, null))
        assertEquals(HarmfulSites.Found(true, emptyList()), Shield.answer(true, false, "A list"))
        assertEquals(HarmfulSites.Found(true, listOf("A list")), Shield.answer(true, true, "A list"))
        assertEquals(HarmfulSites.Found(true, listOf(HarmfulSites.NAME)), Shield.answer(true, true, null))
    }
}
