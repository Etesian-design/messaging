// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.ai

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinksTest {
    private fun leads(address: String) = Links.whole(address)?.let { it to Links.site(it) }

    @Test fun theSiteIsWhereItReallyLeads() {
        assertEquals("https://example.org/a_b?c=1#d" to "example.org", leads("HTTPS://Example.org/a_b?c=1#d"))
        assertEquals("https://bank.example.org@evil.example.com/" to "evil.example.com", leads("https://bank.example.org@evil.example.com/"))
        assertEquals("https://bank.example.org/@evil.example.com" to "bank.example.org", leads("https://bank.example.org\\@evil.example.com"))
        assertEquals("https://a@b@evil.example.com:8443?x=https://bank.example.org" to "evil.example.com:8443", leads("https://a@b@evil.example.com:8443?x=https://bank.example.org"))
        assertEquals("http://evil.example.com/?q=a\\b" to "evil.example.com", leads("http://evil.exa\nmple.com/?q=a\\b"))
    }

    @Test fun noLetterPassesForAnother() {
        assertEquals("https://xn--exmple-4nf.org/" to "xn--exmple-4nf.org", leads("https://ex\u0430mple.org/"))
        assertEquals("https://example.org/%E2%80%AEgpj.exe%20x" to "example.org", leads("https://example.org/\u202Egpj.exe x"))
    }

    @Test fun whatLooksWrongWithAnAddress() {
        fun say(a: String) = Links.suspect(a).joinToString(" ") { r -> r.why.name.lowercase() + if (r.why == Links.Why.PRETENDS) ":" + r.name else "" }.ifEmpty { "-" }
        val rows = File("src/test/suspect.txt").readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.map { it.split('\t') }
        assertTrue(rows.size > 40)
        for ((address, reasons) in rows) {
            assertEquals(address, reasons, say(address))
            assertEquals(address, reasons, say(Links.whole(address)!!))
        }
        for (a in listOf("", "https://", "https://xn--/", "https://xn--99999999.example/", "https://.../")) Links.suspect(a)
    }

    @Test fun whatIsNoAddressOfTheWeb() {
        for (a in listOf("", "https://", "https:///x", "http://:80/", "https://u@/", "file:///sdcard/x", "javascript:alert(1)", "intent://x#Intent;end", "example.org", "https://a b.example.org/", "https://a%2eb/"))
            assertNull(a, Links.whole(a))
    }

    /** In Messaging's own code only the question itself opens an address of the web. */
    @Test fun nothingElseGoesToTheBrowser() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "upstream.lock").exists() }
        val src = File(root, "work/messaging/src/com/android/messaging")
        // its place on a map, a file that was given, and Messaging's own conversations
        val others = setOf("etesian/LinkActivity.kt", "datamodel/media/VCardResourceEntry.java", "etesian/send/Hints.kt", "ui/UIIntentsImpl.java", "ui/conversation/LaunchConversationActivity.java")
        val view = src.walk().filter { it.extension in setOf("kt", "java") && Regex("(Intent\\(|setAction\\()(Intent\\.)?ACTION_VIEW").containsMatchIn(it.readText()) }.map { it.relativeTo(src).invariantSeparatorsPath }.toSet()
        assertEquals(others, view + "ui/conversation/LaunchConversationActivity.java")
        for (f in listOf("etesian/send/Hints.kt", "datamodel/media/VCardResourceEntry.java"))
            assertEquals(f, 1, Regex("ACTION_VIEW").findAll(File(src, f).readText()).count())
        for (f in listOf("etesian/ChatActivity.kt", "etesian/beside/BesideView.kt", "util/LinkifyHelper.java"))
            assertTrue(f, "LinkSpan.ask" in File(src, f).readText())
        assertTrue("Links.INSTANCE.intent" in File(src, "ui/UIIntentsImpl.java").readText().substringAfter("void launchBrowserForUrl(").substringBefore("}"))
        assertTrue("ACTION_VIEW" !in File(root, "ai/src/main/java/com/bompotis/etesian/messaging/ai/PhoneTools.kt").readText())
    }
}
