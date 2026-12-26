package com.bompotis.etesian.messaging.ai

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.json.JSONArray
import org.json.JSONObject

/**
 * Something the user gave to the agents of one conversation: a file, a picture, a text or a web address. [id] names Messaging's own
 * copy of it ([Things]); where it came from is not kept, but for what the desktop says of a text: the app it is [from] (its package, and its name
 * then, [app]) and a [note], such as "Event, today 14:00". [size]: of the file it was, in bytes; [chars]: of its text.
 */
data class Thing(val id: String, val name: String, val kind: Kind, val mime: String, val size: Long, val chars: Int = 0, val from: String = "", val app: String = "", val note: String = "") {
    enum class Kind(val id: String) { TEXT("text"), PDF("pdf"), PICTURE("picture"), LINK("web address") }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("kind", kind.id).put("mime", mime).put("size", size).put("chars", chars)
        .apply { if (from.isNotEmpty()) put("from", from).put("app", app); if (note.isNotEmpty()) put("note", note) }

    companion object {
        /** What one thing may be, as a file. */
        const val MOST = 20_000_000L
        const val MOST_TEXT = 5_000_000L
        const val MOST_CHARS = 2_000_000
        /** What one message may carry. */
        const val MOST_THINGS = 10
        const val MOST_MESSAGE = 50_000_000L
        /** What is kept, of all conversations together. */
        const val MOST_KEPT = 200_000_000L
        private const val NAME_MAX = 80

        fun of(o: JSONObject): Thing? = runCatching { Thing(o.getString("id").also { require(Regex("[0-9a-f]{12}").matches(it)) }, o.getString("name"), Kind.entries.first { it.id == o.getString("kind") },
            o.optString("mime"), o.optLong("size"), o.optInt("chars"), o.optString("from"), o.optString("app"), o.optString("note")) }.getOrNull()
        fun all(a: JSONArray?): List<Thing> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { of(it) } }

        /** A name to show and to give on: one line, nothing invisible, nothing that turns the direction of the text, no path; [or] when nothing is left. */
        fun name(given: String?, or: String): String {
            val s = given.orEmpty().substringAfterLast('/').substringAfterLast('\\').map { c -> if (c.isWhitespace() || c.isISOControl()) ' ' else c }
                .filter { Character.getType(it).let { t -> t != Character.FORMAT.toInt() && t != Character.PRIVATE_USE.toInt() && t != Character.UNASSIGNED.toInt() } }
                .joinToString("").replace(Regex("\\s+"), " ").trim().trimStart('.')
            if (s.isEmpty()) return or
            if (s.length <= NAME_MAX) return s
            val end = s.substringAfterLast('.', "").let { if (it.length in 1..8) ".$it" else "" }
            return Give.first(s, NAME_MAX - 1 - end.length).trimEnd() + "…" + end
        }

        private val ADDRESS = Regex("https?://[^\\s<>\"]{3,2000}", RegexOption.IGNORE_CASE)
        /** The web address a text is, and nothing else; null when it is more or something else. */
        fun address(text: String): String? = text.trim().takeIf { ADDRESS.matches(it) }
        fun addressName(url: String): String = name(url.substringAfter("://").replace('/', '\u2215').trimEnd('\u2215'), url).replace('\u2215', '/')

        private val TEXTS = setOf("json", "xml", "javascript", "x-javascript", "ecmascript", "typescript", "yaml", "x-yaml", "toml", "sql", "x-sh", "x-csh", "x-python", "x-perl", "x-httpd-php", "x-ruby",
            "x-tex", "x-latex", "x-subrip", "rtf", "x-ndjson", "graphql", "x-kotlin", "x-java", "x-csrc", "x-c++src", "vnd.google-earth.kml+xml", "x-wine-extension-ini", "x-patch", "x-diff")
        private val ENDS = setOf("txt", "text", "md", "markdown", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg", "properties", "log", "html", "htm", "css", "js", "mjs", "ts", "tsx", "jsx",
            "kt", "kts", "java", "c", "h", "cc", "cpp", "hpp", "cs", "go", "rs", "py", "rb", "php", "pl", "lua", "swift", "sh", "bash", "zsh", "sql", "gradle", "bp", "mk", "diff", "patch", "tex", "srt", "vtt", "ics", "vcf", "eml", "svg", "rst", "org")

        /**
         * What a file is for an agent, from what is said of it and how it begins ([head]); null when none can read it. What is said
         * alone is never enough for a text: [text] still looks at all of it.
         */
        fun kind(mime: String, name: String, head: ByteArray): Kind? {
            val m = mime.lowercase().substringBefore(';').trim(); val end = name.substringAfterLast('.', "").lowercase()
            val sub = m.substringAfter('/', "")
            fun starts(vararg b: Int, at: Int = 0) = head.size >= at + b.size && b.indices.all { head[at + it].toInt() and 0xff == b[it] }
            val pdf = String(head, Charsets.ISO_8859_1).take(1024).contains("%PDF-")
            val drawn = starts(0xff, 0xd8, 0xff) || starts(0x89, 0x50, 0x4e, 0x47) || starts(0x47, 0x49, 0x46, 0x38) || starts(0x52, 0x49, 0x46, 0x46) && starts(0x57, 0x45, 0x42, 0x50, at = 8)
            return when {
                pdf && (m == "application/pdf" || end == "pdf" || !m.startsWith("text/")) -> Kind.PDF
                m == "application/pdf" -> Kind.PDF
                drawn -> Kind.PICTURE
                m == "image/svg+xml" -> Kind.TEXT
                m.startsWith("image/") -> Kind.PICTURE
                m.startsWith("audio/") || m.startsWith("video/") || m.startsWith("vnd.android.document") || sub == "zip" -> null
                m.startsWith("text/") || sub in TEXTS || sub.endsWith("+json") || sub.endsWith("+xml") -> Kind.TEXT
                // Android calls a .ts file a video, and what it does not know a stream of bytes
                m.isEmpty() || m == "*/*" || sub == "octet-stream" || sub == "x-binary" -> if (end in ENDS || plain(head)) Kind.TEXT else null
                else -> null
            }
        }

        /** Whether nothing in the first bytes speaks against a text in some encoding of single bytes, or UTF-8. */
        private fun plain(head: ByteArray) = head.isNotEmpty() && head.none { it.toInt() in 0..8 || it.toInt() in 14..26 }

        private val SAYS = Regex("(?:<\\?xml[^>]{0,80}encoding|<meta[^>]{0,120}charset)\\s*=\\s*[\"']?([A-Za-z0-9._-]{2,40})", RegexOption.IGNORE_CASE)
        /** What texts were written in before UTF-8, where [language] is spoken. */
        private fun before(language: String): String = when (language) {
            "el" -> "windows-1253"; "ru", "uk", "bg", "be", "mk", "sr" -> "windows-1251"
            "pl", "cs", "sk", "hu", "sl", "hr", "ro", "bs", "sq" -> "windows-1250"; "tr", "az" -> "windows-1254"
            "he", "iw" -> "windows-1255"; "ar", "fa", "ur" -> "windows-1256"; "et", "lv", "lt" -> "windows-1257"; "vi" -> "windows-1258"
            "th" -> "windows-874"; "ja" -> "Shift_JIS"; "ko" -> "EUC-KR"; "zh" -> "GB18030"
            else -> "windows-1252"
        }

        private fun strict(b: ByteArray, from: Int, c: Charset): String? = runCatching { c.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b, from, b.size - from)).toString() }.getOrNull()

        private val LATIN = setOf("windows-1252", "windows-1250", "windows-1254", "windows-1257", "windows-1258")
        /** What [b], which is not UTF-8 and does not say, may be written in, on a phone with these [languages]. */
        private fun maybe(b: ByteArray, languages: List<String>): List<String> {
            val pages = languages.map { before(it) }.distinct()
            // where most letters are not those of English it is no Latin script; read as one it would be nonsense
            val high = b.count { it < 0 }; val low = b.count { it.toInt().toChar() in 'a'..'z' || it.toInt().toChar() in 'A'..'Z' }
            return if (high > low) pages.filter { it !in LATIN } else pages.filter { it in LATIN } + "windows-1252" + "ISO-8859-1"
        }

        /** The text [b] holds, whatever it was written in; null when it is none. [languages]: the phone's. */
        fun text(b: ByteArray, languages: List<String>): String? {
            fun at(i: Int) = if (i < b.size) b[i].toInt() and 0xff else -1
            val s = when {
                at(0) == 0xef && at(1) == 0xbb && at(2) == 0xbf -> strict(b, 3, Charsets.UTF_8) ?: String(b, 3, b.size - 3, Charsets.UTF_8)
                at(0) == 0xff && at(1) == 0xfe -> String(b, 2, b.size - 2, Charsets.UTF_16LE)
                at(0) == 0xfe && at(1) == 0xff -> String(b, 2, b.size - 2, Charsets.UTF_16BE)
                else -> {
                    val n = minOf(b.size, 4096) / 2 * 2
                    val even = (0 until n step 2).count { b[it].toInt() == 0 }; val odd = (1 until n step 2).count { b[it].toInt() == 0 }
                    // without a mark at the beginning: every other byte of Latin letters is 0
                    if (n >= 4 && odd > n / 5 && even * 20 < n) strict(b, 0, Charsets.UTF_16LE)
                    else if (n >= 4 && even > n / 5 && odd * 20 < n) strict(b, 0, Charsets.UTF_16BE)
                    else strict(b, 0, Charsets.UTF_8) ?: listOfNotNull(SAYS.find(String(b, 0, minOf(b.size, 1024), Charsets.ISO_8859_1))?.groupValues?.get(1)).plus(maybe(b, languages))
                        .firstNotNullOfOrNull { c -> runCatching { Charset.forName(c) }.getOrNull()?.takeIf { it != Charsets.UTF_8 }?.let { strict(b, 0, it) } }
                }
            } ?: return null
            val odd = s.count { it < ' ' && it !in "\t\n\r\u000c\u001b" }
            return if ('\u0000' in s || odd * 50 > s.length) null else s.replace("\r\n", "\n")
        }
    }
}

/** Why something can't be given to an agent. */
enum class Why { KIND, NO_PICTURES, BIG, EMPTY, PASSWORD, BROKEN, SCAN, NO_PDF, GONE, MANY, FULL }
