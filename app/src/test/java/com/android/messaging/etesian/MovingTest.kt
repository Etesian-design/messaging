// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a backup takes, and Android moves to a new phone; everything else stays (patches/messaging/0033-backup.patch). */
class MovingTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "upstream.lock").exists() }
    private val rules = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File(root, "work/messaging/res/xml/etesian_data_extraction_rules.xml")).documentElement

    private fun taken(section: String): Set<String> {
        val s = rules.getElementsByTagName(section).also { assertEquals(1, it.length) }.item(0).childNodes
        return (0 until s.length).map { s.item(it) }.filter { it.nodeType == org.w3c.dom.Node.ELEMENT_NODE }.map {
            // only what is named is taken: an "exclude" alone would take all the rest
            assertEquals("include", it.nodeName)
            it.attributes.getNamedItem("domain").nodeValue + ":" + it.attributes.getNamedItem("path").nodeValue
        }.toSet()
    }

    @Test fun onlyTheSettingsAndTheAgentsAreTaken() {
        val take = setOf("sharedpref:bugle.xml", "sharedpref:etesian_spam.xml", "sharedpref:messaging_ai.xml",
            "database:chats.db", "database:chats.db-journal", "database:chats.db-wal", "file:agents")
        for (section in listOf("cloud-backup", "device-transfer")) assertEquals(section, take, taken(section))
    }

    /** The files that are taken hold no key: the AI services' have a file of their own. */
    @Test fun theKeysHaveAFileOfTheirOwn() {
        val config = File(root, "ai/src/main/java/com/bompotis/etesian/messaging/ai/AiConfig.kt").readText()
        assertTrue(config.contains("KEYS = \"messaging_ai_keys\""))
        for (l in config.lines().filter { "Secrets." in it }) assertTrue(l, "prefs." !in l)
    }

    @Test fun aBackupIsMadeOnlyEncryptedAndByTheRules() {
        val m = File(root, "work/messaging/AndroidManifest.xml").readText()
        for (a in listOf("dataExtractionRules=\"@xml/etesian_data_extraction_rules\"", "allowBackup=\"true\"", "fullBackupOnly=\"true\"")) assertTrue(a, m.contains("android:$a"))
        assertEquals("true", (rules.getElementsByTagName("cloud-backup").item(0) as org.w3c.dom.Element).getAttribute("disableIfNoEncryptionCapabilities"))
    }
}
