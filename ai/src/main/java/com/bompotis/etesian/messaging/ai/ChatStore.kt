package com.bompotis.etesian.messaging.ai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * A conversation with an agent ([agent], one of its members). [kind]: the one ongoing conversation of the agent, one that
 * an app began, or one from before there were agents. [title] is its first prompt. [backend] and [model]: the service
 * and model it was begun with. [origin]: the app that started it ([com.bompotis.etesian.messaging.access.AppSubject]
 * as JSON), whose rules hold in it too; empty when the user did. [updated] is 0 while nothing was ever said in it.
 */
data class Chat(val id: Long, val title: String, val backend: String, val model: String, val created: Long, val updated: Long,
                val origin: String = "", val kind: String = AGENT, val archived: Boolean = false, val agent: String = "") {
    companion object {
        const val AGENT = "agent"
        const val APP = "app"
        /** Only read: the agent's own conversation goes on. */
        const val EARLIER = "earlier"
    }
}

/** A message as kept: [Message] with where it is and who wrote it ([Who], or an app's key; empty when it was not kept). */
data class Stored(val id: Long, val chat: Long, val message: Message, val created: Long, val sender: String = "")

/**
 * From where on the model remembers a conversation: all up to the message [upto] is given to it as [summary], or, for a
 * [CLEAR], not at all. The messages themselves stay. [extra]: what the summary was made from ([ToolJson.summary]).
 */
data class Point(val id: Long, val chat: Long, val upto: Long, val kind: String, val summary: String = "", val extra: String = "", val created: Long = 0) {
    companion object {
        const val COMPACT = "compact"
        const val CLEAR = "clear"
    }
}

/** A chat found by search: the matching message and a piece of its text around the words. */
data class Hit(val chat: Chat, val messageId: Long, val snippet: String)

/**
 * The agents and the conversations with them, on the phone only (SQLite, chats.db): agents, conversations and who is in
 * them, their messages (role, sender, text, and JSON for what is not text: tool calls and results), the points from
 * which a model remembers, and a full-text index (FTS4) over the messages for search. Older phones'
 * SQLite without the unicode61 tokenizer fall back to the simple one; without FTS at all, LIKE.
 */
class ChatStore private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "chats.db", null, 4), Moving.Book {
    companion object {
        @Volatile private var one: ChatStore? = null
        fun of(ctx: Context): ChatStore = one ?: synchronized(this) { one ?: ChatStore(ctx.applicationContext).also { one = it } }

        private const val TITLE_MAX = 80
        /** How many columns a chat has ([chatCols]). */
        private const val COLS = 10

        /** A chat's title from its first prompt: one line, trimmed, cut at a word. */
        fun title(prompt: String): String {
            val t = prompt.trim().replace(Regex("\\s+"), " ")
            if (t.length <= TITLE_MAX) return t
            val cut = t.substring(0, TITLE_MAX).substringBeforeLast(' ').ifEmpty { t.substring(0, TITLE_MAX) }
            return "$cut…"
        }

        /** An FTS MATCH for what was typed: each word as a prefix ("mar ka" → `"mar"* "ka"*`); null when nothing is left. */
        fun ftsQuery(q: String): String? {
            val words = q.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            return if (words.isEmpty()) null else words.joinToString(" ") { "\"$it\"*" }
        }

        /** A short piece of [text] around the first of [q]'s words, for when the index gives none (LIKE). */
        fun snippet(text: String, q: String, around: Int = 60): String {
            val flat = text.replace(Regex("\\s+"), " ").trim()
            val words = q.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val at = words.map { flat.lowercase().indexOf(it) }.filter { it >= 0 }.minOrNull() ?: 0
            val from = (at - around / 2).coerceAtLeast(0).let { s -> if (s == 0) 0 else flat.indexOf(' ', s).let { if (it in s until at) it + 1 else s } }
            val to = (from + around * 2).coerceAtMost(flat.length)
            return (if (from > 0) "…" else "") + flat.substring(from, to).trim() + (if (to < flat.length) "…" else "")
        }
    }

    private var fts = true

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE chats (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, backend TEXT NOT NULL, " +
            "model TEXT NOT NULL, created INTEGER NOT NULL, updated INTEGER NOT NULL, seen INTEGER NOT NULL DEFAULT 0, " +
            "origin TEXT NOT NULL DEFAULT '', kind TEXT NOT NULL DEFAULT 'agent', archived INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, chat INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE, " +
            "role TEXT NOT NULL, content TEXT NOT NULL, extra TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, sender TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE INDEX messages_chat ON messages(chat, id)")
        createIndex(db)
        createAgents(db)
    }

    private fun createAgents(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE agents (id TEXT PRIMARY KEY, name TEXT NOT NULL, service TEXT NOT NULL, model TEXT NOT NULL, purpose TEXT NOT NULL, " +
            "photo TEXT NOT NULL, tools INTEGER NOT NULL, compact INTEGER NOT NULL, main INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL)")
        // the services that became agents, or were set up as nothing but services
        db.execSQL("CREATE TABLE moved (service TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE members (chat INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE, who TEXT NOT NULL, added INTEGER NOT NULL, " +
            "PRIMARY KEY (chat, who))")
        db.execSQL("CREATE TABLE points (id INTEGER PRIMARY KEY AUTOINCREMENT, chat INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE, " +
            "upto INTEGER NOT NULL, kind TEXT NOT NULL, summary TEXT NOT NULL DEFAULT '', extra TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL)")
    }

    private fun createIndex(db: SQLiteDatabase) {
        val made = listOf("tokenize=unicode61", "").any { tok ->
            runCatching { db.execSQL("CREATE VIRTUAL TABLE messages_fts USING fts4(content${if (tok.isEmpty()) "" else ", $tok"})") }.isSuccess
        }
        if (!made) return
        db.execSQL("CREATE TRIGGER messages_ai AFTER INSERT ON messages BEGIN INSERT INTO messages_fts(docid, content) VALUES (new.id, new.content); END")
        db.execSQL("CREATE TRIGGER messages_au AFTER UPDATE OF content ON messages BEGIN UPDATE messages_fts SET content = new.content WHERE docid = new.id; END")
        db.execSQL("CREATE TRIGGER messages_ad AFTER DELETE ON messages BEGIN DELETE FROM messages_fts WHERE docid = old.id; END")
    }

    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }

    override fun onOpen(db: SQLiteDatabase) {
        fts = db.rawQuery("SELECT 1 FROM sqlite_master WHERE name = 'messages_fts'", null).use { it.moveToFirst() }
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        // 2: what was read (Messaging's unread chats): what is there now counts as read
        if (old < 2) {
            db.execSQL("ALTER TABLE chats ADD COLUMN seen INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE chats SET seen = IFNULL((SELECT MAX(id) FROM messages m WHERE m.chat = chats.id), 0)")
        }
        // 3: which app started a chat
        if (old < 3) db.execSQL("ALTER TABLE chats ADD COLUMN origin TEXT NOT NULL DEFAULT ''")
        // 4: agents. What is there is from before them; who it was held with is found once the settings are read (Moving)
        if (old < 4) {
            db.execSQL("ALTER TABLE chats ADD COLUMN kind TEXT NOT NULL DEFAULT 'agent'")
            db.execSQL("ALTER TABLE chats ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE chats SET kind = CASE WHEN origin = '' THEN 'earlier' ELSE 'app' END")
            db.execSQL("ALTER TABLE messages ADD COLUMN sender TEXT NOT NULL DEFAULT ''")
            createAgents(db)
        }
    }

    // ---- agents ----

    override fun agents(): List<Agent> = readableDatabase.rawQuery(
        "SELECT id, name, service, model, purpose, photo, tools, compact, created FROM agents ORDER BY created, rowid", null).use { c ->
        buildList { while (c.moveToNext()) add(Agent(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5),
            c.getInt(6) != 0, c.getInt(7) != 0, c.getLong(8))) }
    }

    private fun put(db: SQLiteDatabase, a: Agent) {
        val v = ContentValues().apply {
            put("name", a.name); put("service", a.service); put("model", a.model); put("purpose", a.purpose); put("photo", a.photo)
            put("tools", if (a.tools) 1 else 0); put("compact", if (a.compact) 1 else 0); put("created", a.created)
        }
        if (db.update("agents", v, "id = ?", arrayOf(a.id)) == 0) db.insertOrThrow("agents", null, v.apply { put("id", a.id) })
    }

    fun save(a: Agent) = put(writableDatabase, a)

    /** The agent and every conversation with it. */
    fun remove(agent: String) = write { db ->
        db.delete("chats", "id IN (SELECT chat FROM members WHERE who = ?)", arrayOf(Who.agent(agent)))
        db.delete("agents", "id = ?", arrayOf(agent))
    }

    /** The agent that apps' questions and summaries go to; null while the user named none. */
    fun main(): String? = readableDatabase.rawQuery("SELECT id FROM agents WHERE main = 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
    fun setMain(agent: String) = writableDatabase.execSQL("UPDATE agents SET main = (id = ?)", arrayOf(agent))

    override fun moved(): Set<String> = readableDatabase.rawQuery("SELECT service FROM moved", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    /** The service [id] is nothing but a service: no agent is made from it. */
    fun service(id: String) = writableDatabase.execSQL("INSERT OR IGNORE INTO moved(service) VALUES (?)", arrayOf(id))

    override fun loose(): List<Moving.Loose> = readableDatabase.rawQuery(
        "SELECT id, backend, model FROM chats c WHERE NOT EXISTS (SELECT 1 FROM members m WHERE m.chat = c.id)", null).use { c ->
        buildList { while (c.moveToNext()) add(Moving.Loose(c.getLong(0), c.getString(1), c.getString(2))) }
    }

    override fun move(agents: List<Agent>, services: Set<String>, chats: Map<Long, String>, main: String?) = write { db ->
        agents.forEach { put(db, it) }
        if (main != null && main() == null) setMain(main)
        services.forEach { db.execSQL("INSERT OR IGNORE INTO moved(service) VALUES (?)", arrayOf(it)) }
        for ((chat, agent) in chats) {
            join(db, chat, agent, chat(chat)?.origin.orEmpty())
            db.execSQL("UPDATE messages SET sender = CASE role WHEN 'user' THEN 'user' ELSE ? END WHERE chat = ? AND sender = ''", arrayOf<Any>(Who.agent(agent), chat))
            // the first words of an app's chat are the app's
            app(chat(chat)?.origin.orEmpty())?.let { db.execSQL("UPDATE messages SET sender = ? WHERE id = (SELECT MIN(id) FROM messages WHERE chat = ? AND role = 'user')", arrayOf<Any>(it, chat)) }
        }
        // where they stood in the list, the agent's own conversation stands from now on
        for (agent in chats.values.toSet()) {
            val last = db.rawQuery("SELECT MAX(c.updated) FROM chats c JOIN members m ON m.chat = c.id WHERE m.who = ? AND c.kind = 'earlier'", arrayOf(Who.agent(agent)))
                .use { if (it.moveToFirst()) it.getLong(0) else 0L }
            if (last > 0) conversation(agent).let { id -> db.execSQL("UPDATE chats SET updated = MAX(updated, ?) WHERE id = ?", arrayOf<Any>(last, id)) }
        }
    }

    private fun app(origin: String) = com.bompotis.etesian.messaging.access.AppSubject.fromJson(origin)?.key

    private fun join(db: SQLiteDatabase, chat: Long, agent: String, origin: String) =
        listOfNotNull(Who.USER, Who.agent(agent), app(origin)).forEach { db.execSQL("INSERT OR IGNORE INTO members(chat, who, added) VALUES (?, ?, ?)",
            arrayOf<Any>(chat, it, System.currentTimeMillis())) }

    /** The one ongoing conversation with [agent], made when there is none yet; it is in no list before something is said in it. */
    fun conversation(agent: String): Long {
        fun there(db: SQLiteDatabase) = db.rawQuery("SELECT c.id FROM chats c JOIN members m ON m.chat = c.id WHERE m.who = ? AND c.kind = 'agent'", arrayOf(Who.agent(agent)))
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        there(readableDatabase).let { if (it > 0) return it }
        return write { db ->
            there(db).takeIf { it > 0 } ?: db.insertOrThrow("chats", null, ContentValues().apply {
                put("title", ""); put("backend", ""); put("model", ""); put("created", System.currentTimeMillis()); put("updated", 0L); put("kind", Chat.AGENT)
            }).also { join(db, it, agent, "") }
        }
    }

    /** Every conversation [agent] is in. */
    fun with(agent: String): List<Long> = readableDatabase.rawQuery("SELECT chat FROM members WHERE who = ?", arrayOf(Who.agent(agent))).use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0)) }
    }

    /** The conversations with [agent] from before there were agents, newest first. */
    fun earlier(agent: String): List<Chat> = chats("c.kind = 'earlier' AND $agentCol = ?", arrayOf(agent))

    private fun <T> write(what: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try { return what(db).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    // ---- points ----

    fun points(chat: Long): List<Point> = readableDatabase.rawQuery(
        "SELECT id, chat, upto, kind, summary, extra, created FROM points WHERE chat = ? ORDER BY id", arrayOf(chat.toString())).use { c ->
        buildList { while (c.moveToNext()) add(Point(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3), c.getString(4), c.getString(5), c.getLong(6))) }
    }

    fun add(p: Point): Long = writableDatabase.insertOrThrow("points", null, ContentValues().apply {
        put("chat", p.chat); put("upto", p.upto); put("kind", p.kind); put("summary", p.summary); put("extra", p.extra); put("created", System.currentTimeMillis())
    })

    /** Every message of the conversation is gone, and what was summed up of them. */
    fun empty(chat: Long) = write { db ->
        db.delete("messages", "chat = ?", arrayOf(chat.toString())); db.delete("points", "chat = ?", arrayOf(chat.toString()))
        db.execSQL("UPDATE chats SET title = '', updated = 0, archived = 0 WHERE id = ?", arrayOf<Any>(chat))
    }

    /** Something is being written there: the conversation is in the list from now on. */
    fun begin(chat: Long) = writableDatabase.execSQL("UPDATE chats SET updated = ? WHERE id = ? AND updated = 0", arrayOf<Any>(System.currentTimeMillis(), chat))

    fun archive(chat: Long, on: Boolean) = writableDatabase.execSQL("UPDATE chats SET archived = ? WHERE id = ?", arrayOf<Any>(if (on) 1 else 0, chat))

    /** A chat for a list: its newest words (an answer's or the user's; tool steps skipped) and whether an answer came unread. */
    data class Summary(val chat: Chat, val last: String, val lastRole: String, val unread: Boolean)

    /** The conversations of the list ([archived]: of the archive; [earlier]: those on the agents' pages), or only [one] of any kind. */
    fun summaries(limit: Int = 200, archived: Boolean = false, one: Long = 0, earlier: Boolean = false): List<Summary> = readableDatabase.rawQuery(
        "SELECT $chatCols, " +
            "(SELECT m.content FROM messages m WHERE m.chat = c.id AND m.role IN ('user','assistant') AND m.content <> '' ORDER BY m.id DESC LIMIT 1), " +
            "(SELECT m.role FROM messages m WHERE m.chat = c.id AND m.role IN ('user','assistant') AND m.content <> '' ORDER BY m.id DESC LIMIT 1), " +
            "EXISTS (SELECT 1 FROM messages m WHERE m.chat = c.id AND m.role = 'assistant' AND m.content <> '' AND m.id > c.seen) " +
            "FROM chats c WHERE ${if (one > 0) "c.id = $one"
                else "${if (earlier) "NOT " else ""}(c.kind <> 'earlier' OR NOT EXISTS (SELECT 1 FROM members w WHERE w.chat = c.id)) AND c.updated > 0 AND c.archived = ${if (archived) 1 else 0}"} " +
            "ORDER BY c.updated DESC LIMIT $limit", null).use { c ->
        buildList { while (c.moveToNext()) add(Summary(chat(c), c.getString(COLS).orEmpty(), c.getString(COLS + 1).orEmpty(), c.getInt(COLS + 2) != 0)) }
    }

    /** The newest answer is not read: it was there, still empty, when the user looked last. */
    fun unread(chat: Long) = writableDatabase.execSQL("UPDATE chats SET seen = MIN(seen, IFNULL((SELECT MAX(id) FROM messages m WHERE m.chat = chats.id " +
        "AND m.role = 'assistant' AND m.content <> ''), 1) - 1) WHERE id = ?", arrayOf<Any>(chat))

    /** Everything in the chat so far is read. */
    fun markSeen(chat: Long) {
        writableDatabase.execSQL("UPDATE chats SET seen = IFNULL((SELECT MAX(id) FROM messages m WHERE m.chat = chats.id), 0) WHERE id = ?",
            arrayOf<Any>(chat))
    }

    private fun chat(c: android.database.Cursor, at: Int = 0) =
        Chat(c.getLong(at), c.getString(at + 1), c.getString(at + 2), c.getString(at + 3), c.getLong(at + 4), c.getLong(at + 5), c.getString(at + 6),
            c.getString(at + 7), c.getInt(at + 8) != 0, c.getString(at + 9).orEmpty())

    private val agentCol = "(SELECT SUBSTR(b.who, 7) FROM members b WHERE b.chat = c.id AND b.who LIKE 'agent:%' ORDER BY b.rowid LIMIT 1)"
    private val chatCols = "c.id, c.title, c.backend, c.model, c.created, c.updated, c.origin, c.kind, c.archived, $agentCol"

    private fun chats(where: String, args: Array<String>): List<Chat> = readableDatabase.rawQuery(
        "SELECT $chatCols FROM chats c WHERE $where ORDER BY c.updated DESC", args).use { c ->
        buildList { while (c.moveToNext()) add(chat(c)) }
    }

    fun chat(id: Long): Chat? = readableDatabase.rawQuery("SELECT $chatCols FROM chats c WHERE c.id = ?", arrayOf(id.toString()))
        .use { if (it.moveToFirst()) chat(it) else null }

    /** The conversation's messages, or its [last] ones, oldest first. */
    fun messages(chat: Long, last: Int = Int.MAX_VALUE): List<Stored> = readableDatabase.rawQuery(
        "SELECT * FROM (SELECT id, chat, role, content, extra, created, sender FROM messages WHERE chat = ? ORDER BY id DESC LIMIT $last) ORDER BY id", arrayOf(chat.toString())).use { c ->
        buildList { while (c.moveToNext()) add(Stored(c.getLong(0), c.getLong(1), Message(c.getString(2), c.getString(3), c.getString(4)), c.getLong(5), c.getString(6))) }
    }

    /** A chat an app begins with [agent] ([origin]; empty: the user, without a conversation of its own to go on), titled by its first prompt. */
    fun create(firstPrompt: String, agent: Agent, model: String, now: Long = System.currentTimeMillis(), origin: String = ""): Long = write { db ->
        db.insertOrThrow("chats", null, ContentValues().apply {
            put("title", title(firstPrompt)); put("backend", agent.service); put("model", model); put("created", now); put("updated", now)
            put("origin", origin); put("kind", Chat.APP)
        }).also { join(db, it, agent.id, origin) }
    }

    /** A message, which also brings the conversation back from the archive. */
    fun add(chat: Long, m: Message, sender: String, now: Long = System.currentTimeMillis()): Long = write { db ->
        val id = db.insertOrThrow("messages", null, ContentValues().apply {
            put("chat", chat); put("role", m.role); put("content", m.content); put("extra", m.extra); put("created", now); put("sender", sender)
        })
        db.execSQL("UPDATE chats SET updated = ?, archived = 0, title = CASE title WHEN '' THEN ? ELSE title END WHERE id = ?",
            arrayOf<Any>(now, if (m.role == Message.USER) title(m.content) else "", chat))
        id
    }

    /** A streamed answer as it grows (kept even if the app goes away mid-answer). */
    fun setContent(message: Long, content: String) {
        writableDatabase.update("messages", ContentValues().apply { put("content", content) }, "id = ?", arrayOf(message.toString()))
    }

    /** An answer's tool calls ([ToolJson]), once it is complete. */
    fun setExtra(message: Long, extra: String) {
        writableDatabase.update("messages", ContentValues().apply { put("extra", extra) }, "id = ?", arrayOf(message.toString()))
    }

    /**
     * A chat brought from elsewhere (the import from Glance) with its own times, in one step: all of it or nothing.
     * What is in it counts as read. It is one from before there were agents; [Moving] finds its agent.
     */
    fun import(title: String, backend: String, model: String, created: Long, updated: Long, messages: List<Pair<Message, Long>>): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val chat = db.insertOrThrow("chats", null, ContentValues().apply {
                put("title", title); put("backend", backend); put("model", model); put("created", created); put("updated", updated)
                put("kind", Chat.EARLIER)
            })
            var last = 0L
            messages.forEach { (m, at) ->
                last = db.insertOrThrow("messages", null, ContentValues().apply {
                    put("chat", chat); put("role", m.role); put("content", m.content); put("extra", m.extra); put("created", at)
                })
            }
            db.update("chats", ContentValues().apply { put("seen", last) }, "id = ?", arrayOf(chat.toString()))
            db.setTransactionSuccessful()
            return chat
        } finally { db.endTransaction() }
    }

    fun deleteMessage(message: Long) { writableDatabase.delete("messages", "id = ?", arrayOf(message.toString())) }

    fun delete(chat: Long) { writableDatabase.delete("chats", "id = ?", arrayOf(chat.toString())) }

    /**
     * Chats whose messages or title hold every word of [q] (as word starts), newest first, one hit per chat. [may]:
     * whether the one who asks may see a message (its chat, its id); one it may not is as if it were not there.
     */
    fun search(q: String, limit: Int = 8, may: (Long, Long) -> Boolean = { _, _ -> true }): List<Hit> {
        val match = ftsQuery(q) ?: return emptyList()
        val db = readableDatabase
        val hits = LinkedHashMap<Long, Hit>()
        if (fts) runCatching {
            db.rawQuery("SELECT $chatCols, m.id, snippet(messages_fts, '', '', '…', -1, 10) FROM messages_fts " +
                "JOIN messages m ON m.id = messages_fts.docid JOIN chats c ON c.id = m.chat " +
                "WHERE messages_fts MATCH ? ORDER BY c.updated DESC, m.id", arrayOf(match)).use { c ->
                while (c.moveToNext() && hits.size < limit) {
                    val ch = chat(c)
                    if (ch.id !in hits && may(ch.id, c.getLong(COLS))) hits[ch.id] = Hit(ch, c.getLong(COLS), c.getString(COLS + 1).replace(Regex("\\s+"), " ").trim())
                }
            }
        }.onFailure { fts = false }
        if (!fts) {
            val words = q.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val where = words.joinToString(" AND ") { "m.content LIKE ? ESCAPE '\\'" }
            val args = words.map { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }.toTypedArray()
            db.rawQuery("SELECT $chatCols, m.id, m.content FROM messages m JOIN chats c ON c.id = m.chat WHERE $where " +
                "ORDER BY c.updated DESC, m.id", args).use { c ->
                while (c.moveToNext() && hits.size < limit) {
                    val ch = chat(c)
                    if (ch.id !in hits && may(ch.id, c.getLong(COLS))) hits[ch.id] = Hit(ch, c.getLong(COLS), snippet(c.getString(COLS + 1), q))
                }
            }
        }
        return hits.values.toList()
    }
}
