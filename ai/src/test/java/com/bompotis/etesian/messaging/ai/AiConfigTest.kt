package com.bompotis.etesian.messaging.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AiConfigTest {
    private class Fake(override val readOnly: Boolean, private val list: List<Backend>, private val def: String? = null) : AiConfig {
        override fun backends() = list
        override fun defaultId() = def
        override fun key(id: String) = "key-$id"
        override fun askAsYouType() = false
        override fun chatsInSearch() = true
        override fun mcpServers() = listOf(McpServer("m1", "Home", "http://h/mcp"), McpServer("m2", "Off", "http://o/mcp", enabled = false))
        override fun mcpToken(id: String) = "tok-$id"
    }
    private val etesian = Fake(true, listOf(Backend("e", Providers.OLLAMA, "Home", "http://h:11434", "llama")))
    private val own = Fake(false, emptyList())

    @Test fun etesianSettingsWinWhenThere() {
        assertSame(etesian, Ai.choose({ true }, { etesian }, { own }))
        assertTrue(Ai.choose({ true }, { etesian }, { own }).readOnly)
    }

    @Test fun ownSettingsOtherwise() {
        assertSame(own, Ai.choose({ false }, { etesian }, { own }))
        // A lookup that fails (no permission, a broken provider) means Messaging's own.
        assertSame(own, Ai.choose({ throw SecurityException("no") }, { etesian }, { own }))
    }

    @Test fun defaultFallsBackToFirst() {
        val a = Backend("a", Providers.OPENAI, "A", "", "m")
        val b = Backend("b", Providers.ANTHROPIC, "B", "", "m")
        assertEquals("b", Fake(false, listOf(a, b), "b").default()!!.id)
        assertEquals("a", Fake(false, listOf(a, b), "gone").default()!!.id)
        assertNull(Fake(false, emptyList(), "a").default())
        assertEquals("key-a", Fake(false, listOf(a)).withKey(a).key)
    }

    @Test fun storedBackendsNeverHoldKeys() {
        val l = listOf(Backend("a", Providers.OPEN_WEBUI, "Home", "http://h:3000", "helper", "Be brief", key = "sk-secret"))
        val json = OwnAiConfig.toJson(l)
        assertFalse(json.contains("sk-secret"))
        assertEquals(listOf(l[0].copy(key = "")), OwnAiConfig.fromJson(json))
        assertEquals(emptyList<Backend>(), OwnAiConfig.fromJson("not json"))
    }

    @Test fun mcpReadyIsEnabledWithTokens() {
        val ready = own.mcpReady()
        assertEquals(listOf("m1"), ready.map { it.id })
        assertEquals("tok-m1", ready.single().token)
        assertFalse(ready.single().toString().contains("tok-"))
    }

    @Test fun backendsAndServersRoundTrip() {
        val b = Backend("a", Providers.OLLAMA, "Home", "http://h:11434", "llama", "Be brief", tools = false)
        assertEquals(listOf(b), OwnAiConfig.fromJson(OwnAiConfig.toJson(listOf(b))))
        // Older saved backends had no "tools": they get tools.
        assertTrue(OwnAiConfig.fromJson("""[{"id":"x","provider":"openai"}]""").single().tools)
        val m = McpServer("m", "Files", "https://f/mcp", enabled = false)
        assertEquals(listOf(m), OwnAiConfig.mcpFromJson(OwnAiConfig.mcpToJson(listOf(m.copy(token = "secret")))))
        assertFalse(OwnAiConfig.mcpToJson(listOf(m.copy(token = "secret"))).contains("secret"))
    }
}
