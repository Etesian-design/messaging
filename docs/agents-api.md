# Agents API

Etesian Messaging holds the user's AI agents: what each is for, the AI service and model it runs on, its conversations,
and what it may do. Other Etesian apps use them through Messaging instead of keeping keys of their own: they ask which
there are, get an answer streamed to them, write to one, search the conversations, and open one. The code is in `ai/`
(`AgentsProvider.kt`).

## The conversation of an app and an agent

An app that asks an agent is a member of a conversation, as a person is: Messaging has one for each app and agent, named
after both ("Glance, News editor"), with the user as its third member. Every request is a message from the app there,
with the app's name and icon, and the agent's answer stands below it. The user can open it, read all of it, and write
there too.

- **What an app sends is never hidden.** Give a long request a `title` of a few words ("Summarise 8 stories"): the bubble shows
  that, and the whole text at a tap. Without a title the text itself is shown.
- **Each request stands alone.** The model gets that one text with what the user wrote the agent is for, no earlier
  messages and no tools. Send all it needs to know, each time. Only a request that opens the conversation in front of the
  user (`AI_CHAT` with a `prompt`, from an app holding the permission) is answered with the agent's tools: it can look
  something up in the user's messages, as far as the user lets both the agent and the app, and what is to be asked about
  is asked there.
- **An app gets the answers to its own requests and nothing else** of that conversation. What the user writes there, and
  what the agent answers them, is not found by the app's search either.
- When the user writes there, the agent gets the conversation, the newest requests of the app included.
- Groups of several agents are the user's own: no call, search or link tells an app of one.
- **It is quiet.** What an app asks makes no sound, no notification and no unread mark, and does not bring an archived
  conversation back.
- The user can clear, archive or delete it. The next request then goes on in it, or begins a new one.

## Who may use it

Apps holding `com.bompotis.etesian.permission.AGENTS`. Messaging defines it with protection level `signature`, so
Android grants it only to apps signed with the key Messaging is signed with: the Etesian app key for the standalone
apps, the ROM's key in the Etesian ROM. Every other app gets a `SecurityException`, from the provider and from the
chat screen alike. Apps by other developers have an entry of their own, when the user turns it on: see
[access.md](access.md).

Holding the permission lets an app ask. Whether it may ask an agent, write to one, search the conversations and open them is the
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
granted, there is no agent: offer nothing.

## Calls

All are `ContentResolver.call(authority, method, arg, extras)` and return a `Bundle`.

| Method | In | Out |
|---|---|---|
| `enabled` | optional extra `backend` | `enabled` (boolean): an agent is set up, and the Cloud Companion it runs on, if it does, is too. Then also `agent` (the id of the agent that would answer: the one asked for, or the user's main agent), `agent_name` (its name, for "Ask …" rows), `model`, and `on_phone` (boolean): that agent runs on the phone itself, which takes seconds to load: do not ask it at every pause in typing |
| `agents` | | `agents` and `names` (two `String[]` of the same length): the id and the name of each agent that can be asked, for a choice in the app's settings. Nothing else is told about them. No `agents` in the result: an older Messaging, which has no such call |
| `answer` | extras `text`; optional `title`, `backend`, `model`, `typing` | `request` (an id), `stream` (a content URI, see below), `backend`, `backend_label`, `model`, and `chat` and `open` (below) for the conversation it stands in. Or `error` (words for a person) |
| `cancel` | arg: a `request` id | `cancelled` (boolean): false when it had ended already |
| `ask` | extras `text`; optional `title`, `backend`, `model` | `chat` (the conversation's id; 0 when it could not start) and `open`, which opens it at this request. The agent answers there; the app does not get the answer |
| `save` | extras `question`, `answer`; optional `title`, `backend`, `model` | `chat` and `open`, as for `ask`. The finished question and answer are put into the conversation, and nothing is sent to a model. If they already are among its newest, `open` leads to them |

A text has at most 32,000 characters, a `title` 80; a longer title is cut.

`backend` in an extra is the id of an agent; without it, or when that agent is gone, the user's main agent is asked. Compare
the `backend` of the result to tell. `backend` and `backend_label` in
a result are the same two values as `agent` and `agent_name`. The names are older than agents, and stay.

An agent always answers with its own model. `model` only helps to find one: with another model than that of the agent
named, the agent of the same service that has this model is asked, if there is one.

## A streamed answer

`answer` sends nothing yet. It returns the URI of a stream; opening it for reading
(`ContentResolver.openInputStream`) asks the model and puts the request into the conversation, and the answer arrives as
UTF-8 text while it is written, there and in the stream.

An app that answers while somebody still types says so with `typing` (boolean, true): such a request is not kept, and
there is no `chat` in the result. When the user then wants that answer, `save` it. Only Etesian apps can say this; every
request of another app is kept. Both kinds count in the "Recent uses" the user sees.

- The end of the stream is the end of the answer.
- When the answer failed (no network, a wrong key, the server's error), the read that would have ended the stream
  throws an `IOException` whose message says why, in words for a person. Text read before it stays valid.
- To stop: call `cancel` with the request id, or close the stream. Either way the request to the model is dropped. An
  app that dies has closed its stream.
- When the user takes the access away meanwhile, or deletes the conversation, the stream ends the same way, with an
  `IOException`.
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

## Searching the conversations

Query `content://<authority>/chats/search?q=<text>&limit=<n>` (limit 1 to 50, 8 when left out). Every word must be in
one message, as the start of a word; one row a conversation, the one changed last first. What was
written after an agent had read messages there, the answers to the app's own requests included, is found only by an app
that may search those messages itself. What was written after the user gave an agent a file, a picture or words there is found
by no app until the user clears the conversation.

| Column | |
|---|---|
| `_id` | Row number |
| `chat` | The conversation's id |
| `message` | The id of the message that matched |
| `title` | What the conversation begins with; for one with an app, its name |
| `snippet` | The text around the match, the matching words between `**` |
| `updated` | When the conversation last changed (ms) |
| `backend_label` | The name of its agent |
| `open` | An intent URI that opens the conversation at that message |

## Opening a conversation

Start the `open` value of a call or a row:

```kotlin
startActivity(Intent.parseUri(open, Intent.URI_INTENT_SCHEME))
```

Or build the intent: action `com.bompotis.etesian.messaging.AI_CHAT`, the package set to Messaging's, and extras:

| Extra | |
|---|---|
| `chat` (long) | The conversation to open; when left out, the one of the user and the agent |
| `message` (long) | Scroll to this message |
| `prompt` (string) | Without `chat`. A request of the app's, as with `ask`: it goes into the conversation of the app and the agent, which opens. The agent may use its tools for it |
| `title` (string) | With `prompt`: a few words for the bubble |
| `backend` (string) | The agent's id, when there is no `chat` |

The caller needs the `AGENTS` permission to start it. When the user is to be asked first, Messaging does so and goes on
after a yes. In a conversation with an app in it, an agent gets no more of the user's messages than that app does.

## Opening the settings

Start action `com.bompotis.etesian.messaging.AI_SETTINGS` with the package set to Messaging's: its "Agents"
page (agents, AI services and their keys, MCP servers). The caller needs the `AGENTS` permission. A caller declares the action in
its `<queries>`, with `AI_CHAT`, to be allowed to start them.

## What comes over from Etesian Glance

AI chats used to be in Etesian Glance. When Glance is installed and still holds chats or backends, Messaging
copies them once, the first time an agent is used: the backends with their keys, as AI services with an agent each, the
MCP servers, and every chat.
Nothing is removed from Glance. What was already copied is never copied again. Until the copy has completed once,
Messaging tries again whenever an agent is used after Glance was installed or updated (so the order the two apps
are installed in does not matter); once it has, it never asks Glance again.

Backends for models that ran on the phone itself are left out: a model file cannot be moved from one app to another.
Add "On this phone" in Messaging's settings, under Agents, and download the model there, or add its file.
