# Agents API

Etesian Messaging holds the AI assistant: its backends and their keys, its chats, and the tools a model may use. Other
Etesian apps use the assistant through Messaging instead of keeping keys of their own: they ask whether it is set up,
get an answer streamed to them, start or keep a chat, search the chats, and open one. The code is in `ai/`
(`AgentsProvider.kt`).

## Who may use it

Apps holding `com.bompotis.etesian.permission.AGENTS`. Messaging defines it with protection level `signature`, so
Android grants it only to apps signed with the key Messaging is signed with: the Etesian app key for the standalone
apps, the ROM's key in the Etesian ROM. Every other app gets a `SecurityException`, from the provider and from the
chat screen alike. Apps by other developers have an entry of their own, when the user turns it on: see
[access.md](access.md).

Holding the permission lets an app ask. Whether it may ask the assistant, start chats, search them and open them is the
user's choice, for each app. A caller must expect the extras `access`, `access_question` and `access_text` in the `Bundle`
of a call and in `Cursor.getExtras()`; [access.md](access.md) says how to show them. With them `enabled` is false,
`chat` is 0, and `answer` has an `error`.

A caller declares:

```xml
<uses-permission android:name="com.bompotis.etesian.permission.AGENTS" />
<queries>
    <provider android:authorities="com.bompotis.etesian.messaging.agents" />
    <provider android:authorities="com.android.messaging.agents" />
</queries>
```

Only Messaging defines the permission; a caller must not define it as well.

## Finding Messaging

The provider's authority is Messaging's application id followed by `.agents`: `com.bompotis.etesian.messaging.agents`
for the standalone app, `com.android.messaging.agents` in the ROM. Resolve each with
`PackageManager.resolveContentProvider` and use the one that is there. When neither is, or the permission was not
granted, there is no assistant: offer nothing.

## Calls

All are `ContentResolver.call(authority, method, arg, extras)` and return a `Bundle`.

| Method | In | Out |
|---|---|---|
| `enabled` | | `enabled` (boolean): a backend is set up. Then also `backend` (the default backend's id), `backend_label` (its name, for "Ask …" rows), `model`, and `on_phone` (boolean): that backend runs a model on the phone itself, which takes seconds to load: do not ask it at every pause in typing |
| `answer` | extras `text`; optional `backend`, `model` | `request` (an id), `stream` (a content URI, see below), `backend`, `backend_label`, `model`. Or `error` (words for a person) |
| `cancel` | arg: a `request` id | `cancelled` (boolean): false when it had ended already |
| `ask` | extras `text`; optional `backend`, `model` | `chat` (its id; 0 when it could not start) and `open` (below). A new chat is made and the model starts answering in it, with its tools |
| `save` | extras `question`, `answer`; optional `backend`, `model` | `chat` and `open`. A new chat holding that finished question and answer; nothing is sent to a model |

Without `backend` the default backend is used, without `model` that backend's model.

## A streamed answer

`answer` sends nothing yet. It returns the URI of a stream; opening it for reading
(`ContentResolver.openInputStream`) asks the model, and the answer arrives as UTF-8 text while it is written. The model
gets the one question, no earlier messages and no tools, and nothing is kept in Messaging.

- The end of the stream is the end of the answer.
- When the answer failed (no network, a wrong key, the server's error), the read that would have ended the stream
  throws an `IOException` whose message says why, in words for a person. Text read before it stays valid.
- To stop: call `cancel` with the request id, or close the stream. Either way the request to the model is dropped. An
  app that dies has closed its stream.
- When the user takes the access away meanwhile, the stream ends the same way, with an `IOException`.
- A stream is opened once, by the app that asked for it, within a minute of `answer`. A second open, or one after `cancel`, throws
  `FileNotFoundException`.

```kotlin
val a = resolver.call(authority, "answer", null, bundleOf("text" to question)) ?: return
a.getString("error")?.let { return show(it) }
try {
    resolver.openInputStream(Uri.parse(a.getString("stream")))!!.reader().use { r ->
        val buf = CharArray(1024)
        while (true) { val n = r.read(buf); if (n < 0) break; append(String(buf, 0, n)) }
    }
} catch (e: IOException) { show(e.message) }
```

Read it off the main thread. A multi-byte character can be split between two reads: decode with a `Reader`, as above.

Why a stream and not a query to observe: text read from a pipe arrives in order and whole, with nothing to poll and no
change notices that Android may merge or drop. A slow reader slows the writer instead of filling memory. Messaging
learns at once that the reader left, and stops paying for an answer nobody reads. An answer has no size limit, where
one call's result has.

## Searching the chats

Query `content://<authority>/chats/search?q=<text>&limit=<n>` (limit 1 to 50, 8 when left out). Every word must be in
the chat's title or in one message, as the start of a word; one row a chat, the chat changed last first. What was
written in a chat after a model had read messages there is found only by an app that may search those messages itself.

| Column | |
|---|---|
| `_id` | Row number |
| `chat` | The chat's id |
| `message` | The id of the message that matched; 0 when the title did |
| `title` | The chat's title |
| `snippet` | The text around the match, the matching words between `**` |
| `updated` | When the chat last changed (ms) |
| `backend_label` | The name of the chat's backend |
| `open` | An intent URI that opens the chat at that message |

## Opening a chat

Start the `open` value of a call or a row:

```kotlin
startActivity(Intent.parseUri(open, Intent.URI_INTENT_SCHEME))
```

Or build the intent: action `com.bompotis.etesian.messaging.AI_CHAT`, the package set to Messaging's, and extras:

| Extra | |
|---|---|
| `chat` (long) | The chat to open; a new chat when left out |
| `message` (long) | Scroll to this message |
| `prompt` (string) | Send this as the next message when the screen opens |
| `backend` (string) | The backend id for a new chat |

The caller needs the `AGENTS` permission to start it. When the user is to be asked first, Messaging does so and goes on
after a yes. In a chat an app started, a model gets no more of the user's messages than that app does.

## Opening the settings

Start action `com.bompotis.etesian.messaging.AI_SETTINGS` with the package set to Messaging's: its "AI assistants"
page (backends, keys, models, MCP servers). The caller needs the `AGENTS` permission. A caller declares the action in
its `<queries>`, with `AI_CHAT`, to be allowed to start them.

## What comes over from Etesian Glance

The assistant used to be in Etesian Glance. When Glance is installed and still holds chats or backends, Messaging
copies them once, the first time the assistant is used: the backends with their keys, the MCP servers, and every chat.
Nothing is removed from Glance. What was already copied is never copied again. Until the copy has completed once,
Messaging tries again whenever the assistant is used after Glance was installed or updated (so the order the two apps
are installed in does not matter); once it has, it never asks Glance again.

Backends for models that ran on the phone itself are left out: a model file cannot be moved from one app to another.
Add "On this phone" in Messaging's AI assistants and download the model there, or add its file.
