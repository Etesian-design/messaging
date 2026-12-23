package com.bompotis.etesian.messaging.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one-time import from Glance, with a fake Glance: everything once, nothing twice, never done until all of it came. */
class GlanceImportTest {
    private class Glance(var config: String?, var chats: List<String>?, var failAfter: Int = -1) : GlanceExport {
        var configAsked = 0; var chatsAsked = 0
        override fun config(): String? { configAsked++; return config }
        override fun chats(each: (String) -> Unit): Boolean {
            chatsAsked++
            val l = chats ?: return false
            l.forEachIndexed { i, c -> if (i == failAfter) return false; each(c) }
            return true
        }
    }

    private class Here : ImportTarget {
        var done = false
        val map = LinkedHashMap<Long, Long>()
        val backends = LinkedHashMap<String, Pair<Backend, String>>()
        var def: String? = null
        val mcp = LinkedHashMap<String, Pair<McpServer, String>>()
        class Kept(val title: String, val backend: String, val model: String, val created: Long, val updated: Long, val messages: List<Pair<Message, Long>>)
        val chats = ArrayList<Kept>()
        override fun done() = done
        override fun markDone() { done = true }
        override fun imported(glanceChat: Long) = glanceChat in map
        override fun markImported(glanceChat: Long, chat: Long) { map[glanceChat] = chat }
        override fun backendIds() = backends.keys.toSet()
        override fun defaultId() = def
        override fun saveBackend(b: Backend, key: String) { backends[b.id] = b to key }
        override fun setDefault(id: String) { def = id }
        override fun mcpIds() = mcp.keys.toSet()
        override fun saveMcp(m: McpServer, token: String) { mcp[m.id] = m to token }
        override fun addChat(title: String, backend: String, model: String, created: Long, updated: Long, messages: List<Pair<Message, Long>>): Long {
            chats += Kept(title, backend, model, created, updated, messages); return chats.size.toLong()
        }
    }

    private val config = JSONObject().put("version", 1).put("default", "b2")
        .put("backends", JSONArray()
            .put(JSONObject().put("id", "b1").put("provider", "openai").put("label", "OpenAI").put("base_url", "https://api.openai.com/v1")
                .put("model", "gpt").put("system_prompt", "Be brief").put("tools", false).put("key", "sk-one"))
            .put(JSONObject().put("id", "b2").put("provider", "openai_compatible").put("label", "Home").put("base_url", "http://10.0.2.2:8089/v1")
                .put("model", "fake-1").put("key", "sk-home"))
            .put(JSONObject().put("id", "b3").put("provider", "on_device").put("label", "On this phone").put("model", "gemma.litertlm")))
        .put("mcp_servers", JSONArray().put(JSONObject().put("id", "m1").put("label", "Notes").put("url", "https://n.example/mcp")
            .put("enabled", false).put("token", "tok")))
        .toString()

    private fun chat(id: Long, title: String) = JSONObject().put("id", id).put("title", title).put("backend", "b2").put("model", "fake-1")
        .put("created", 1000 + id).put("updated", 2000 + id)
        .put("messages", JSONArray()
            .put(JSONObject().put("role", "user").put("content", "hi $id").put("extra", "").put("created", 1001))
            .put(JSONObject().put("role", "assistant").put("content", "hello").put("extra", "{\"tool_calls\":[]}").put("created", 1002)))
        .toString()

    @Test fun everythingComesOverOnce() {
        val glance = Glance(config, listOf(chat(3, "First"), chat(9, "Second")))
        val here = Here()
        val r = GlanceImport(glance, here).run()
        assertTrue(r.done); assertEquals(2, r.backends); assertEquals(1, r.mcp); assertEquals(2, r.chats)
        // backends keep Glance's ids (the chats name them), with their keys; a model on the phone stays behind
        assertEquals(setOf("b1", "b2"), here.backends.keys)
        val (b1, key1) = here.backends["b1"]!!
        assertEquals(Backend("b1", "openai", "OpenAI", "https://api.openai.com/v1", "gpt", "Be brief", tools = false), b1)
        assertEquals("sk-one", key1); assertEquals("sk-home", here.backends["b2"]!!.second)
        assertTrue(here.backends["b2"]!!.first.tools)
        assertEquals("b2", here.def)
        assertEquals(McpServer("m1", "Notes", "https://n.example/mcp", false) to "tok", here.mcp["m1"])
        assertEquals(listOf("First", "Second"), here.chats.map { it.title })
        val c = here.chats[0]
        assertEquals("b2", c.backend); assertEquals("fake-1", c.model); assertEquals(1003L, c.created); assertEquals(2003L, c.updated)
        assertEquals(listOf(Message("user", "hi 3") to 1001L, Message("assistant", "hello", "{\"tool_calls\":[]}") to 1002L), c.messages)
        assertEquals(mapOf(3L to 1L, 9L to 2L), here.map)
        assertTrue(here.done)

        // a second start asks Glance nothing and brings nothing
        val again = GlanceImport(glance, here).run()
        assertTrue(again.done); assertEquals(0, again.backends + again.mcp + again.chats)
        assertEquals(1, glance.configAsked); assertEquals(1, glance.chatsAsked)
        assertEquals(2, here.chats.size); assertEquals(2, here.backends.size)
    }

    @Test fun noGlanceOrAnOlderOneLeavesItForLater() {
        val here = Here()
        // not installed, or it does not know the calls
        assertFalse(GlanceImport(Glance(null, null), here).run().done)
        assertFalse(GlanceImport(Glance("not json", emptyList()), here).run().done)
        assertFalse(GlanceImport(Glance(config, null), here).run().done)
        assertFalse(here.done); assertTrue(here.chats.isEmpty())
        // the backends that came with the half answer are not brought again when Glance answers in full
        assertEquals(2, here.backends.size)
        val r = GlanceImport(Glance(config, listOf(chat(3, "First"))), here).run()
        assertTrue(r.done); assertEquals(0, r.backends); assertEquals(0, r.mcp); assertEquals(1, r.chats)
    }

    @Test fun anImportThatStoppedMidwayGoesOnWithoutDoubles() {
        val here = Here()
        val all = listOf(chat(3, "First"), chat(9, "Second"), chat(12, "Third"))
        val first = GlanceImport(Glance(config, all, failAfter = 2), here).run()
        assertFalse(first.done); assertEquals(2, first.chats); assertFalse(here.done)
        val second = GlanceImport(Glance(config, all), here).run()
        assertTrue(second.done); assertEquals(1, second.chats); assertEquals(0, second.backends)
        assertEquals(listOf("First", "Second", "Third"), here.chats.map { it.title })
    }

    @Test fun whatIsAlreadyHereIsLeftAsItIs() {
        val here = Here()
        val mine = Backend("b1", "anthropic", "My Claude", "", "claude")
        here.saveBackend(mine, "my-key"); here.setDefault("b1")
        here.saveMcp(McpServer("m1", "Mine", "https://mine/mcp"), "")
        val r = GlanceImport(Glance(config, emptyList()), here).run()
        assertTrue(r.done); assertEquals(1, r.backends); assertEquals(0, r.mcp)
        assertEquals(mine to "my-key", here.backends["b1"]); assertEquals("b1", here.def)
        assertEquals("Mine", here.mcp["m1"]!!.first.label)
    }

    @Test fun aLineThatIsNotAChatKeepsTheImportOpen() {
        val here = Here()
        val r = GlanceImport(Glance(config, listOf(chat(3, "First"), "{broken")), here).run()
        assertFalse(r.done); assertEquals(1, r.chats)
    }

    // --- when it is tried: at the first use, and again once Glance is installed or updated; never after it completed

    @Test fun triedAtTheFirstUseOfAProcess() {
        assertTrue(GlanceImport.due(done = false, tried = null, stamp = 0))     // no Glance yet: asked once, cheaply
        assertTrue(GlanceImport.due(done = false, tried = null, stamp = 1700))
    }

    @Test fun notTriedAgainWhileGlanceIsTheSame() {
        assertFalse(GlanceImport.due(done = false, tried = 0, stamp = 0))
        assertFalse(GlanceImport.due(done = false, tried = 1700, stamp = 1700))
    }

    @Test fun triedAgainWhenGlanceIsInstalledOrUpdatedLater() {
        assertTrue(GlanceImport.due(done = false, tried = 0, stamp = 1700))     // installed after Messaging
        assertTrue(GlanceImport.due(done = false, tried = 1700, stamp = 1800))  // updated (an older Glance had no export)
    }

    @Test fun neverTriedOnceItCompleted() {
        assertFalse(GlanceImport.due(done = true, tried = null, stamp = 1700))
        assertFalse(GlanceImport.due(done = true, tried = 1700, stamp = 1800))
    }
}
