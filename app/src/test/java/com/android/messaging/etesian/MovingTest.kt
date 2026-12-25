// SPDX-License-Identifier: AGPL-3.0-only
package com.android.messaging.etesian

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What stays behind when Android moves the app to a new phone (patches/messaging/0015-keys-stay.patch). */
class MovingTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "upstream.lock").exists() }
    private val rules = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File(root, "work/messaging/res/xml/etesian_data_extraction_rules.xml")).documentElement

    private fun left(section: String): Set<String> {
        val s = rules.getElementsByTagName(section).also { assertEquals(1, it.length) }.item(0).childNodes
        return (0 until s.length).map { s.item(it) }.filter { it.nodeType == org.w3c.dom.Node.ELEMENT_NODE }.map {
            // an "include" would leave out all the rest
            assertEquals("exclude", it.nodeName)
            it.attributes.getNamedItem("domain").nodeValue + ":" + it.attributes.getNamedItem("path").nodeValue
        }.toSet()
    }

    /** The names in the code, so that a new file of the kind is not forgotten here. */
    private fun names(dir: String, pattern: String): Set<String> = File(root, dir).walk().filter { it.extension == "kt" }
        .flatMap { Regex(pattern).findAll(it.readText()).map { m -> m.groupValues[1] } }.toSet()

    @Test fun theKeysTheAccountsAndTheRulesStay() {
        val databases = names("chat/src/main", "\"(\\w+\\.db)\"") + names("chat/src/xmpp", "\"(\\w+\\.db)\"") +
            // what stands written in those chats goes with them
            "etesian_drafts.db"
        val files = names("ai/src/main/java/com/bompotis/etesian/messaging/access", "file\\(\"([^\"]+)\"\\)")
        assertTrue(databases.toString(), databases.size >= 2); assertTrue(files.toString(), files.size >= 3)
        val stay = databases.flatMap { d -> listOf("", "-journal", "-wal", "-shm").map { "database:$d$it" } } +
            files.flatMap { f -> listOf("file:$f", "file:$f.new") }
        for (section in listOf("cloud-backup", "device-transfer")) assertEquals(section, stay.toSet(), left(section))
    }

    @Test fun theManifestNamesTheRulesAndNoBackupIsMade() {
        val m = File(root, "work/messaging/AndroidManifest.xml").readText()
        assertTrue(m.contains("android:dataExtractionRules=\"@xml/etesian_data_extraction_rules\"")); assertTrue(m.contains("android:allowBackup=\"false\""))
    }
}
