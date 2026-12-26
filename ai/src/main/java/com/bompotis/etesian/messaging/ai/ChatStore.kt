package com.bompotis.etesian.messaging.ai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.bompotis.etesian.messaging.access.Access
import com.bompotis.etesian.messaging.access.AgentSubject
import com.bompotis.etesian.messaging.access.AppSubject
import org.json.JSONObject

/**
 * A conversation with an agent ([agent], one of its members). [kind]: the one ongoing conversation of the agent with the
 * user, the one it has with an app and the user, a group of the user and several agents, or one from before there were any.
 * [title] is its first prompt, or what the user called the group.
 * [backend] and [model]: the service and model an earlier one was held with. [origin]: the app in it
 * ([com.bompotis.etesian.messaging.access.AppSubject] as JSON, and its name), whose rules hold in it too; empty when there
 * is none. [updated] is 0 while nothing was ever said in it. [round]: who has still to speak in a group ([Round]). [muted]:
 * it makes no notifications. [beside]: the conversation with people that agents are beside ([Talk.key]).
 */
data class Chat(val id: Long, val title: String, val backend: String, val model: String, val created: Long, val updated: Long,
                val origin: String = "", val kind: String = AGENT, val archived: Boolean = false, val agent: String = "",
                val muted: Boolean = false, val round: String = "", val beside: String = "") {
    /** Several agents can be in it, one after the other. */
    val several get() = kind == GROUP || kind == BESIDE

    companion object {
        const val AGENT = "agent"
        /** What an app asked the agent, where the user can read it and join in. */
        const val APP = "app"
        /** The user and several agents; none of them is its [agent] ([ChatStore.members]). */
        const val GROUP = "group"
        /** What agents and the user write to each other beside a conversation with people, on its screen alone: it is in no list. */
        const val BESIDE = "beside"
        /** Only read: the agent's own conversation goes on. */
        const val EARLIER = "earlier"
        private const val NAME = "name"

        /** [app] as an [origin]: with its [name], which is there also when the app is not any more. */
        fun origin(app: AppSubject, name: String): String = JSONObject(app.toJson()).put(NAME, name).toString()
    }

    /** What it is called, with its agent called [agent]: "Glance, News editor". */
    fun name(agent: String) = if (kind == APP) "$app, $agent" else agent

    /** The app in it, by name; empty when there is none. */
    val app: String get() = if (origin.isEmpty()) "" else runCatching { JSONObject(origin).let { it.optString(NAME).ifEmpty { it.getString("package") } } }.getOrDefault("?")
}

/**
 * A message as kept: [Message] with where it is and who wrote it ([Who], or an app's key; empty when it was not kept).
 * [answers]: the request of an app's it is the answer to; 0 for all others. [turn]: in a group, the first message of the
 * agent's turn it belongs to: the user may have written in between.
 */
data class Stored(val id: Long, val chat: Long, val message: Message, val created: Long, val sender: String = "", val answers: Long = 0, val turn: Long = 0) {
    /** Where it stands: an agent's turn stands together. */
    val at get() = if (turn > 0) turn else id
}

/**
 * Who is, or was ([gone]), in a group, by [who] ([Who]). [name] and [photo]: how an agent looked that the user has deleted since; empty while
 * it is there. [given]: what the user let it have of what the others read ([Handed]).
 */
data class Member(val who: String, val gone: Boolean = false, val name: String = "", val photo: String = "", val given: String = "") {
    val agent get() = who.removePrefix(AgentSubject.PREFIX)
}

/**
 * From where on the model remembers a conversation: all up to the message [upto] is given to it as [summary], or, for a
 * [CLEAR], not at all. The messages themselves stay. [extra]: what the summary was made from ([ToolJson.summary]). [agent]: the
 * one member of a group whose summary it is; empty for all.
 */
data class Point(val id: Long, val chat: Long, val upto: Long, val kind: String, val summary: String = "", val extra: String = "", val created: Long = 0, val agent: String = "") {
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
class ChatStore private constructor(private val app: Context) : SQLiteOpenHelper(app, "chats.db", null, 4), Moving.Book {
    companion object {
        @Volatile private var one: ChatStore? = null
        fun of(ctx: Context): ChatStore = one ?: synchronized(this) { one ?: ChatStore(ctx.applicationContext).also { one = it } }

        private const val TITLE_MAX = 80
        /** How many columns a chat has ([chatCols]). */
        private const val COLS = 13
        /** The kinds with several agents, as SQL. */
        private const val SEVERAL = "('group','beside')"
        /** Messages the user gave something with ([ToolJson.things]), as SQL. */
        private const val GAVE = "(role = 'user' AND extra LIKE '%\"things\":%')"
        /** As much of the newest words as a list can show. */
        private const val LAST = 500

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
            "origin TEXT NOT NULL DEFAULT '', kind TEXT NOT NULL DEFAULT 'agent', archived INTEGER NOT NULL DEFAULT 0, " +
            "muted INTEGER NOT NULL DEFAULT 0, round TEXT NOT NULL DEFAULT '', beside TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, chat INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE, " +
            "role TEXT NOT NULL, content TEXT NOT NULL, extra TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, sender TEXT NOT NULL DEFAULT '', answers INTEGER NOT NULL DEFAULT 0, " +
            "turn INTEGER NOT NULL DEFAULT 0)")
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
            "gone INTEGER NOT NULL DEFAULT 0, name TEXT NOT NULL DEFAULT '', photo TEXT NOT NULL DEFAULT '', given TEXT NOT NULL DEFAULT '', " +
            "PRIMARY KEY (chat, who))")
        db.execSQL("CREATE TABLE points (id INTEGER PRIMARY KEY AUTOINCREMENT, chat INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE, " +
            "upto INTEGER NOT NULL, kind TEXT NOT NULL, summary TEXT NOT NULL DEFAULT '', extra TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, agent TEXT NOT NULL DEFAULT '')")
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
            db.execSQL("ALTER TABLE chats ADD COLUMN muted INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE chats ADD COLUMN round TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE chats ADD COLUMN beside TEXT NOT NULL DEFAULT ''")
            db.execSQL("UPDATE chats SET kind = 'earlier'")
            db.execSQL("ALTER TABLE messages ADD COLUMN sender TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN answers INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN turn INTEGER NOT NULL DEFAULT 0")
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

    /** The agent and every conversation with it; what it wrote in groups and beside people stays there, with its name and photo. */
    fun remove(agent: String) = write { db ->
        val a = agents().firstOrNull { it.id == agent }
        db.execSQL("UPDATE members SET gone = 1, given = '', name = ?, photo = ? WHERE who = ? AND chat IN (SELECT id FROM chats WHERE kind IN $SEVERAL)", arrayOf<Any>(a?.name.orEmpty(), a?.photo.orEmpty(), Who.agent(agent)))
        db.delete("chats", "kind NOT IN $SEVERAL AND id IN (SELECT chat FROM members WHERE who = ?)", arrayOf(Who.agent(agent)))
        db.delete("agents", "id = ?", arrayOf(agent))
    }

    // ---- groups ----

    /** A new group of the user and [agents]. */
    fun group(agents: List<String>): Long = write { db ->
        db.insertOrThrow("chats", null, ContentValues().apply {
            put("title", ""); put("backend", ""); put("model", ""); put("created", System.currentTimeMillis()); put("updated", 0L); put("kind", Chat.GROUP)
        }).also { id -> (listOf(Who.USER) + agents.map { Who.agent(it) }).forEach { join(db, id, it) } }
    }

    private fun join(db: SQLiteDatabase, chat: Long, who: String) = db.execSQL("INSERT OR IGNORE INTO members(chat, who, added) VALUES (?, ?, ?)", arrayOf<Any>(chat, who, System.currentTimeMillis()))

    // ---- beside a conversation with people ----

    /** The one chat beside the conversation [key]; 0: none yet, and it is not to be made ([make]). */
    fun beside(key: String, make: Boolean = false): Long {
        fun there(db: SQLiteDatabase) = db.rawQuery("SELECT id FROM chats WHERE kind = 'beside' AND beside = ?", arrayOf(key)).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        there(readableDatabase).let { if (it > 0 || !make) return it }
        return write { db -> there(db).takeIf { it > 0 } ?: db.insertOrThrow("chats", null, ContentValues().apply {
            put("title", ""); put("backend", ""); put("model", ""); put("created", System.currentTimeMillis()); put("updated", 0L); put("kind", Chat.BESIDE); put("beside", key)
        }).also { join(db, it, Who.USER) } }
    }

    /** The conversations with people that have such a chat, and which. */
    fun besides(): Map<String, Long> = readableDatabase.rawQuery("SELECT beside, id FROM chats WHERE kind = 'beside'", null).use { c -> buildMap { while (c.moveToNext()) put(c.getString(0), c.getLong(1)) } }

    /** What [agent] wrote there, and what the user wrote to it. */
    fun deleteOf(chat: Long, agent: String) = write { db ->
        messages(chat).filter { it.sender == Who.agent(agent) || ToolJson.to(it.message) == agent }.forEach { db.delete("messages", "id = ?", arrayOf(it.id.toString())) }
        db.delete("points", "chat = ? AND agent = ?", arrayOf(chat.toString(), agent))
    }

    /** The agents that are or were in a group, in the order they came. */
    fun members(chat: Long): List<Member> = readableDatabase.rawQuery("SELECT who, gone, name, photo, given FROM members WHERE chat = ? AND who LIKE 'agent:%' ORDER BY rowid", arrayOf(chat.toString())).use { c ->
        buildList { while (c.moveToNext()) add(Member(c.getString(0), c.getInt(1) != 0, c.getString(2), c.getString(3), c.getString(4))) }
    }

    /** [agent] is in the group from now on, or not any more. */
    fun member(chat: Long, agent: String, there: Boolean) = write { db ->
        if (there) join(db, chat, Who.agent(agent))
        db.execSQL("UPDATE members SET gone = ?, given = '' WHERE chat = ? AND who = ?", arrayOf<Any>(if (there) 0 else 1, chat, Who.agent(agent)))
    }

    /** What the user let the agent have of what others read there ([Handed]). */
    fun given(chat: Long, agent: String, given: String) = writableDatabase.execSQL("UPDATE members SET given = ? WHERE chat = ? AND who = ?", arrayOf<Any>(given, chat, Who.agent(agent)))

    /** What the user calls the group; empty: as its members are called. */
    fun rename(chat: Long, name: String) = writableDatabase.execSQL("UPDATE chats SET title = ? WHERE id = ? AND kind = 'group'", arrayOf<Any>(name, chat))
    fun mute(chat: Long, on: Boolean) = writableDatabase.execSQL("UPDATE chats SET muted = ? WHERE id = ?", arrayOf<Any>(if (on) 1 else 0, chat))
    fun round(chat: Long, round: String) = writableDatabase.execSQL("UPDATE chats SET round = ? WHERE id = ?", arrayOf<Any>(round, chat))

    /** The photos of agents that are gone and still seen in a group. */
    fun photos(): Set<String> = readableDatabase.rawQuery("SELECT photo FROM members WHERE photo <> ''", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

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
        // where they stood in the list, the agent's own conversation stands from now on, and the one with each app
        for ((chat, agent) in chats) {
            val c = chat(chat) ?: continue
            val by = AppSubject.fromJson(c.origin)
            by?.let { AppFaces.keep(app, it) }
            val now = if (by == null) conversation(agent) else conversation(agent, by, Access.words(app).app(by))
            db.execSQL("UPDATE chats SET updated = MAX(updated, ?) WHERE id = ?", arrayOf<Any>(c.updated, now))
        }
    }

    private fun app(origin: String) = AppSubject.fromJson(origin)?.key

    private fun join(db: SQLiteDatabase, chat: Long, agent: String, origin: String) =
        listOfNotNull(Who.USER, Who.agent(agent), app(origin)).forEach { join(db, chat, it) }

    /** The one ongoing conversation with [agent], made when there is none yet; it is in no list before something is said in it. */
    fun conversation(agent: String): Long = conversation(Chat.AGENT, agent, "", "SELECT c.id FROM chats c JOIN members m ON m.chat = c.id WHERE m.who = ? AND c.kind = 'agent'",
        arrayOf(Who.agent(agent)))

    /** The one ongoing conversation of [agent] with [app], called [name], and the user. */
    fun conversation(agent: String, app: AppSubject, name: String): Long {
        val origin = Chat.origin(app, name)
        val id = conversation(Chat.APP, agent, origin, "SELECT c.id FROM chats c JOIN members m ON m.chat = c.id JOIN members n ON n.chat = c.id " +
            "WHERE m.who = ? AND n.who = ? AND c.kind = 'app'", arrayOf(Who.agent(agent), app.key))
        // the app as it is now: it may have been installed anew, or have another name
        writableDatabase.execSQL("UPDATE chats SET origin = ? WHERE id = ? AND origin <> ?", arrayOf<Any>(origin, id, origin))
        return id
    }

    private fun conversation(kind: String, agent: String, origin: String, find: String, who: Array<String>): Long {
        fun there(db: SQLiteDatabase) = db.rawQuery(find, who).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        there(readableDatabase).let { if (it > 0) return it }
        return write { db ->
            there(db).takeIf { it > 0 } ?: db.insertOrThrow("chats", null, ContentValues().apply {
                put("title", ""); put("backend", ""); put("model", ""); put("created", System.currentTimeMillis()); put("updated", 0L); put("kind", kind); put("origin", origin)
            }).also { join(db, it, agent, origin) }
        }
    }

    /** Every conversation [agent] is in alone; or only those with several, the [groups]. */
    fun with(agent: String, groups: Boolean): List<Long> = readableDatabase.rawQuery("SELECT m.chat FROM members m JOIN chats c ON c.id = m.chat WHERE m.who = ? AND m.gone = 0 AND c.kind ${if (groups) "" else "NOT "}IN $SEVERAL", arrayOf(Who.agent(agent))).use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0)) }
    }

    /**
     * The earlier chats of the conversation [of], newest first: the user's with its agent, or those its app began with
     * it. An app's are the agent's own as long as they have no conversation: it was deleted.
     */
    fun earlier(of: Chat): List<Chat> = app(of.origin).let { app ->
        val with = "c.kind = 'earlier' AND EXISTS (SELECT 1 FROM members a WHERE a.chat = c.id AND a.who = ?) AND "
        if (app != null) chats(with + "EXISTS (SELECT 1 FROM members p WHERE p.chat = c.id AND p.who = ?)", arrayOf(Who.agent(of.agent), app))
        else chats(with + "NOT EXISTS (SELECT 1 FROM members p JOIN members q ON q.who = p.who JOIN chats o ON o.id = q.chat JOIN members r ON r.chat = o.id " +
            "WHERE p.chat = c.id AND p.who LIKE 'app:%' AND o.kind = 'app' AND r.who = ?)", arrayOf(Who.agent(of.agent), Who.agent(of.agent)))
    }
    fun earlier(agent: String): List<Chat> = earlier(Chat(0, "", "", "", 0, 0, agent = agent))

    private fun <T> write(what: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try { return what(db).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    // ---- points ----

    fun points(chat: Long): List<Point> = readableDatabase.rawQuery(
        "SELECT id, chat, upto, kind, summary, extra, created, agent FROM points WHERE chat = ? ORDER BY id", arrayOf(chat.toString())).use { c ->
        buildList { while (c.moveToNext()) add(Point(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3), c.getString(4), c.getString(5), c.getLong(6), c.getString(7))) }
    }

    fun add(p: Point): Long = writableDatabase.insertOrThrow("points", null, ContentValues().apply {
        put("chat", p.chat); put("upto", p.upto); put("kind", p.kind); put("summary", p.summary); put("extra", p.extra); put("created", System.currentTimeMillis()); put("agent", p.agent)
    })

    /** Every message of the conversation is gone, and what was summed up of them. */
    fun empty(chat: Long) = write { db ->
        db.delete("messages", "chat = ?", arrayOf(chat.toString())); db.delete("points", "chat = ?", arrayOf(chat.toString()))
        db.execSQL("UPDATE chats SET title = CASE WHEN kind IN $SEVERAL THEN title ELSE '' END, updated = 0, archived = 0, round = '' WHERE id = ?", arrayOf<Any>(chat))
    }

    /** What the user let agents have of each other's words there counts no more. */
    fun forget(chat: Long) = writableDatabase.execSQL("UPDATE members SET given = '' WHERE chat = ?", arrayOf<Any>(chat))

    /** Something is being written there: the conversation is in the list from now on. */
    fun begin(chat: Long) = writableDatabase.execSQL("UPDATE chats SET updated = ? WHERE id = ? AND updated = 0", arrayOf<Any>(System.currentTimeMillis(), chat))

    fun archive(chat: Long, on: Boolean) = writableDatabase.execSQL("UPDATE chats SET archived = ? WHERE id = ?", arrayOf<Any>(if (on) 1 else 0, chat))

    /** A chat for a list: its newest words ([last]: their beginning; tool steps skipped) and whether an answer came unread. What an app asks and is answered never is. */
    data class Summary(val chat: Chat, val last: Message, val unread: Boolean, val sender: String)

    /** The conversations of the list ([archived]: of the archive; [earlier]: those on the agents' pages), or only [one] of any kind. */
    fun summaries(limit: Int = 200, archived: Boolean = false, one: Long = 0, earlier: Boolean = false): List<Summary> = readableDatabase.rawQuery(
        "SELECT $chatCols, l.role, SUBSTR(l.content, 1, $LAST), l.extra, l.sender, " +
            "EXISTS (SELECT 1 FROM messages m WHERE m.chat = c.id AND m.id > c.seen AND m.role = 'assistant' AND m.answers = 0 AND m.content <> '') " +
            "FROM chats c LEFT JOIN messages l ON l.id = (SELECT m.id FROM messages m WHERE m.chat = c.id AND m.role IN ('user','assistant') AND (m.content <> '' OR m.role = 'user' AND m.extra LIKE '%\"things\":%') ORDER BY m.id DESC LIMIT 1) WHERE ${if (one > 0) "c.id = $one"
                else "${if (earlier) "NOT " else ""}(c.kind <> 'earlier' OR NOT EXISTS (SELECT 1 FROM members w WHERE w.chat = c.id)) AND c.kind <> 'beside' AND c.updated > 0 AND c.archived = ${if (archived) 1 else 0}"} " +
            "ORDER BY c.updated DESC LIMIT $limit", null).use { c ->
        buildList { while (c.moveToNext()) add(Summary(chat(c), Message(c.getString(COLS).orEmpty(), c.getString(COLS + 1).orEmpty(), c.getString(COLS + 2).orEmpty()), c.getInt(COLS + 4) != 0, c.getString(COLS + 3).orEmpty())) }
    }

    /** The newest answer is not read: it was there, still empty, when the user looked last. */
    fun unread(chat: Long) = writableDatabase.execSQL("UPDATE chats SET seen = MIN(seen, IFNULL((SELECT MAX(id) FROM messages m WHERE m.chat = chats.id " +
        "AND m.role = 'assistant' AND m.answers = 0 AND m.content <> ''), 1) - 1) WHERE id = ?", arrayOf<Any>(chat))

    /** Everything in the chat so far is read. */
    fun markSeen(chat: Long) {
        writableDatabase.execSQL("UPDATE chats SET seen = IFNULL((SELECT MAX(id) FROM messages m WHERE m.chat = chats.id), 0) WHERE id = ?",
            arrayOf<Any>(chat))
    }

    private fun chat(c: android.database.Cursor, at: Int = 0) =
        Chat(c.getLong(at), c.getString(at + 1), c.getString(at + 2), c.getString(at + 3), c.getLong(at + 4), c.getLong(at + 5), c.getString(at + 6),
            c.getString(at + 7), c.getInt(at + 8) != 0, c.getString(at + 9).orEmpty(), c.getInt(at + 10) != 0, c.getString(at + 11), c.getString(at + 12))

    private val agentCol = "(SELECT SUBSTR(b.who, 7) FROM members b WHERE c.kind NOT IN $SEVERAL AND b.chat = c.id AND b.who LIKE 'agent:%' ORDER BY b.rowid LIMIT 1)"
    private val chatCols = "c.id, c.title, c.backend, c.model, c.created, c.updated, c.origin, c.kind, c.archived, $agentCol, c.muted, c.round, c.beside"

    private fun chats(where: String, args: Array<String>): List<Chat> = readableDatabase.rawQuery(
        "SELECT $chatCols FROM chats c WHERE $where ORDER BY c.updated DESC", args).use { c ->
        buildList { while (c.moveToNext()) add(chat(c)) }
    }

    fun chat(id: Long): Chat? = readableDatabase.rawQuery("SELECT $chatCols FROM chats c WHERE c.id = ?", arrayOf(id.toString()))
        .use { if (it.moveToFirst()) chat(it) else null }

    /** The conversation's messages, or its [last] ones, oldest first; in a group each agent's turn together. */
    fun messages(chat: Long, last: Int = Int.MAX_VALUE): List<Stored> = messages("chat = ?", arrayOf(chat.toString()), last)
    /** The messages from [id] on. */
    fun since(chat: Long, id: Long): List<Stored> = messages("chat = ? AND id >= ?", arrayOf(chat.toString(), id.toString()))
    fun message(id: Long): Stored? = messages("id = ?", arrayOf(id.toString())).firstOrNull()
    /** The newest message, or the newest the user wrote; 0: none. */
    fun newest(chat: Long, users: Boolean = false): Long = readableDatabase.rawQuery("SELECT IFNULL(MAX(id), 0) FROM messages WHERE chat = ?" +
        if (users) " AND role = 'user' AND sender NOT LIKE 'app:%'" else "", arrayOf(chat.toString())).use { it.moveToFirst(); it.getLong(0) }

    /** The messages a model can still be given ([Memory.given]): what comes after the last of the [points], without the many an app asked before the newest. */
    fun remembered(chat: Long, points: List<Point>): List<Stored> = messages("chat = ? AND id > ? AND (answers = 0 AND sender NOT LIKE 'app:%' OR id >= " +
        "IFNULL((SELECT id FROM messages WHERE chat = ? AND sender LIKE 'app:%' ORDER BY id DESC LIMIT 1 OFFSET ${Memory.ASKED * 3}), 0))",
        arrayOf(chat.toString(), (points.maxOfOrNull { it.upto } ?: 0L).toString(), chat.toString()))

    private fun messages(where: String, args: Array<String>, last: Int = Int.MAX_VALUE): List<Stored> = readableDatabase.rawQuery(
        "SELECT * FROM (SELECT id, chat, role, content, extra, created, sender, answers, turn FROM messages WHERE $where ORDER BY id DESC LIMIT $last) ORDER BY id", args).use { c ->
        buildList { while (c.moveToNext()) add(Stored(c.getLong(0), c.getLong(1), Message(c.getString(2), c.getString(3), c.getString(4)), c.getLong(5), c.getString(6), c.getLong(7), c.getLong(8))) }
            .let { l -> if (l.any { it.turn > 0 }) l.sortedBy { it.at } else l }
    }

    /** What says what was read for the conversation, without the words: its tool steps, what the user gave, and beside people everything. */
    fun steps(chat: Long): List<Stored> = readableDatabase.rawQuery("SELECT id, extra, created, role FROM messages WHERE chat = ? AND (role = 'tool' OR $GAVE OR chat IN (SELECT id FROM chats WHERE kind = 'beside')) ORDER BY id", arrayOf(chat.toString())).use { c ->
        buildList { while (c.moveToNext()) add(Stored(c.getLong(0), chat, Message(c.getString(3), "", c.getString(1)), c.getLong(2))) }
    }

    /** The messages the user gave something with that agents still know of: of one conversation, or of all (0). */
    fun gave(chat: Long): List<Stored> = messages("$GAVE AND id > IFNULL((SELECT MAX(p.upto) FROM points p WHERE p.chat = messages.chat AND p.kind = '${Point.CLEAR}'), 0)" +
        if (chat > 0) " AND chat = $chat" else "", emptyArray())

    /** What the user wrote and got in the conversations of the app [key] with agents: all there but its own requests and their answers. */
    fun users(key: String): Set<Long> = readableDatabase.rawQuery("SELECT m.id FROM messages m JOIN chats c ON c.id = m.chat JOIN members a ON a.chat = c.id " +
        "WHERE c.kind = 'app' AND a.who = ? AND m.answers = 0 AND m.sender <> a.who", arrayOf(key)).use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } }

    /** A message, which also brings the conversation back from the archive; not one of what an app asked ([answers]). */
    fun add(chat: Long, m: Message, sender: String, answers: Long = 0, now: Long = System.currentTimeMillis(), turn: Long = 0): Long = write { db ->
        val id = insert(db, chat, m, sender, answers, now, turn)
        if (answers > 0) return@write id
        db.execSQL("UPDATE chats SET updated = ?, archived = 0, title = CASE WHEN title = '' AND kind NOT IN $SEVERAL THEN ? ELSE title END WHERE id = ?",
            arrayOf<Any>(now, if (m.role == Message.USER) title(m.content) else "", chat))
        id
    }

    private fun insert(db: SQLiteDatabase, chat: Long, m: Message, sender: String, answers: Long, now: Long, turn: Long = 0) = db.insertOrThrow("messages", null, ContentValues().apply {
        put("chat", chat); put("role", m.role); put("content", m.content); put("extra", m.extra); put("created", now); put("sender", sender); put("answers", answers); put("turn", turn)
    })

    /** What [app] asked and [agent]'s [answer], empty while it is still to come: both ids. An archived conversation stays in the archive. */
    fun ask(chat: Long, request: Message, app: String, answer: Message, agent: String, now: Long = System.currentTimeMillis()): Pair<Long, Long> = write { db ->
        val id = insert(db, chat, request, app, 0, now)
        val reply = insert(db, chat, answer, Who.agent(agent), id, now)
        db.execSQL("UPDATE chats SET updated = ? WHERE id = ?", arrayOf<Any>(now, chat))
        id to reply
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
     * whether the one who asks may see a message (its chat, its id); one it may not is as if it were not there. Groups are
     * never among them: no app gets to know of one.
     */
    fun search(q: String, limit: Int = 8, may: (Long, Long) -> Boolean = { _, _ -> true }): List<Hit> {
        val match = ftsQuery(q) ?: return emptyList()
        val db = readableDatabase
        val hits = LinkedHashMap<Long, Hit>()
        if (fts) runCatching {
            db.rawQuery("SELECT $chatCols, m.id, snippet(messages_fts, '', '', '…', -1, 10) FROM messages_fts " +
                "JOIN messages m ON m.id = messages_fts.docid JOIN chats c ON c.id = m.chat " +
                "WHERE messages_fts MATCH ? AND c.kind <> 'group' ORDER BY c.updated DESC, m.id", arrayOf(match)).use { c ->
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
            db.rawQuery("SELECT $chatCols, m.id, m.content FROM messages m JOIN chats c ON c.id = m.chat WHERE $where AND c.kind <> 'group' " +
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
