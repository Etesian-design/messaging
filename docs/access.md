# App and AI access

The user decides what each app and each agent may do with Etesian Messaging: **Allow**, **Ask each time** or
**Don't allow**, in Settings → App and AI access. A change holds at once, also for an answer or a chat under way. This
page is for developers whose app calls Messaging's interfaces ([search-api.md](search-api.md),
[agents-api.md](agents-api.md)): how an app is told that the user must be asked, and how an app by another developer
gets in at all.

**Use this in place of Android's SMS and notification permissions.** An app that reads messages through Messaging needs
neither `READ_SMS` nor notification access, and should not ask for them. The user sees and changes what it gets in one
place, chat networks included, and can give it the messages of some people only. An app that holds `READ_SMS` anyway is
shown to the user as one that Android already lets read every text.

## What can be allowed

| Name | What it lets an app do |
|---|---|
| `texts` | Search the texts (SMS and MMS) |
| `chats` | Search the chats from other networks |
| `encrypted_chats` | Search the end-to-end encrypted chats |
| `send` | Send a message to one person in the user's name, as a text or in a chat |
| `new_messages` | Be told when a message arrives. **Allow** or **Don't allow** only: nobody is there to be asked |
| `conversations` | List the conversations: names and times, and the latest words of the kinds it may search |
| `open` | Open a conversation on the screen, an agent's too |
| `assistant` | Know the agents' names and ask one: `enabled`, `agents` and `answer` |
| `start_ai_chats` | Write to an agent, for the user to read in Messaging: `ask`, `save`, and `AI_CHAT` with a `prompt` |
| `ai_chats` | Search the conversations with agents |
| `workspace` | See what is in the AI workspace, put things in, take them out, ask there, and get the newest question with its answers. Etesian's desktop alone, which may from the start: [workspace-api.md](workspace-api.md) |

To begin with, Etesian Glance may do all of these, but asks for encrypted chats and to send; every other Etesian app asks
each time; an app by another developer may do nothing. No app is told of new messages until the user allows it.

For each kind of message the user also chooses whose: everyone, saved contacts, unknown senders only, or chosen
contacts; and in the same way whom an app may write to, and of whose new messages it is told. A group counts only when everyone in it does. Messages of other people are left out before the limit is
counted, and nothing tells that there are any: a conversation that is held back opens as one that no longer exists.

An answer an agent gave after it had read messages is found by `ai_chats` only for an app that may search those
messages itself. In a conversation with an app in it an agent gets no more than that app: the stricter rule of the two holds.

An app is a member of the conversation its requests stand in, and the user sees all of them there. The app gets only the
answers to its own requests, never what the user writes there: see [agents-api.md](agents-api.md).

## When the user must be asked

A call that is not allowed never fails with an error. It gives an empty result, or the "nothing" its method has
(`enabled` false, `chat` 0, `error` with words for a person), and says why in extras: `Cursor.getExtras()` for a query,
the returned `Bundle` for a call.

| Extra | |
|---|---|
| `access` (string) | `ask`: the user can allow it now. `denied`: not allowed, and there is nothing to ask. Missing: everything was allowed |
| `access_question` (`PendingIntent`) | With `ask`: Messaging's question to the user |
| `access_text` (string) | With `ask`: words for a row or a button that starts it |

A search over several kinds of messages can give the rows of the kinds that are allowed and still say `ask` for the
others.

Show a row with `access_text` and start `access_question` only when the user taps it, never by itself. Then query
again when your screen is back in front:

```kotlin
val c = resolver.query(uri, null, null, null, null) ?: return
val more = c.extras
if (more.getString("access") == "ask") {
    val question = more.getParcelable("access_question", PendingIntent::class.java)
    showRow(more.getString("access_text")) {
        val o = ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        question?.send(activity, 0, null, null, null, null, o.toBundle())
    }
}
```

- A yes holds for 5 minutes, or until the phone is locked, for that app and what was asked.
- A no holds for 10 minutes: until then calls say `denied`.
- The question is about what the call needed. It never shows the words that were searched. For a message to send it shows
  the whole message and whom it goes to, and the answer is for that message alone.
- One question is on the screen at a time, and one left unanswered for 2 minutes is a no.

Starting an activity (`OPEN_CONVERSATION`, `AI_CHAT`) needs none of this: Messaging asks by itself and goes on after a
yes.

## Sending a message

`send` is a call on the search provider ([search-api.md](search-api.md); other developers' apps use theirs, see below).
Call it off the main thread.

| Extra of the call | |
|---|---|
| `to` (string) | A phone number, or a chat's address (`anna@example.org`). Not a name |
| `conversation` (string) | In place of `to`: a `conversation_id` from the search API or from a new message |
| `text` (string) | The message, at most 4000 characters |

| Returned | |
|---|---|
| `state` (string) | `sent`: on its way. `waiting`: the user has to be asked. `denied`: not allowed, or not to this person. `failed`: it cannot be sent |
| `error` (string) | With `failed`: why, for a person |
| `id` (string) | With `waiting`: names the message for `send_state` |
| `access`, `access_question`, `access_text` | With `waiting` and `denied`, as above |

```kotlin
val r = resolver.call(Uri.parse("content://$authority"), "send", null, Bundle().apply {
    putString("to", "+302101234567"); putString("text", "The table is booked for nine")
})
```

After a yes Messaging sends the message itself: do not call `send` again for it. `call(uri, "send_state", id, null)`
gives its `state` as it is now. A question that was not opened within 2 minutes, or gave way to a newer message of the
same app, is `denied`.

Also where the rule is **Allow**, the user is asked

- for numbers that may cost extra, short numbers, and numbers of another country that were not written to before;
- after 3 messages in 10 minutes, or 5 to one conversation in a day, that were sent without asking;
- when the app may read messages, by any way: except for an answer to a conversation it was told of in the last hour.

The same holds for an agent that may send without asking, and there the user is asked also
once the agent has read anything that somebody else may have written, whoever the message goes to:

- the user's messages;
- whatever an MCP server's tool gave back, an error included;
- what a search of the phone found;
- what any other tool gave back, unless it is Messaging's own fixed words: the date and time, that a page, the dialer or
  a draft was opened, that a message is on its way, and that something was not allowed.

This stays so until the user clears the conversation, so that the agent no longer gets any of it. A summary of earlier
messages counts as what it was made from. In a chat that an app started the user is always asked.

A message to an emergency number or a group always fails. A chat that is encrypted gets it encrypted. The user sees in the
conversation that the message is by the app; the person who gets it does not.

## Groups of agents

The user can put several of their agents in one conversation. No app is told of these groups: no list, search or call has
them, and no app can write there.

The rules stay those of each agent. What one agent writes carries marks of all it was given for it: which kinds of messages,
whose, and whether a search of the phone, an MCP server or anything else from outside was among it. Before another agent gets
those words, they pass its own rules as if it had read the messages itself:

- **Allow** for the kind and the people: it gets them. **Ask each time**: the user is asked once, and the answer holds for the same
  messages in this group until it is cleared. **Don't allow**: they are left out, and a line in the group says so.
- An encrypted chat, a search of the phone and an MCP server count as well: words written after one of them are left out for an agent that may
  not use it. Where the agent has to ask before it uses MCP servers, the user is asked about such words too, unless both agents are at the
  same AI service, which has them already.
- The marks go on with every answer and with every summary, so a third agent gets nothing by way of the second.

Words of another agent are given to a model as quoted material with its name, never as the user's. While an agent has any of
them, or was asked by another one, the user is asked before it sends, opens or calls anything on an MCP server, also where that is
**Allow**, and the question names the agent that wanted it. In a group every message to a person is shown first, no agent replies to
people by itself, and nothing runs there when a message arrives.

## Agents beside a conversation

The user can add agents to a conversation with people. Adding one is a yes to a question: this agent, at the place it runs, may
read this conversation, 30 messages each time it is asked. That yes is for this conversation and changes no rule above.

- **Don't allow** for that kind of message, or people the agent may not read, comes first: it can't be added until the user
  changes that. Encrypted chats are the one exception to what holds from the start: the user can add an agent there after being
  told that it gets the messages without the encryption, unless they chose **Don't allow** themselves.
- A conversation that becomes encrypted later is no longer read until the user says yes again.
- No agent can be where the number is blocked, or belongs to a service or an emergency service.
- What the people write is given to the agent as quoted material and never as the user's words. Pictures and files are only named.
  Everything that sends, opens or calls something on an MCP server is asked about there, also where it is **Allow**, and a
  message to the people of that conversation can't be sent by the agent at all: it can only suggest one.
- What the user and the agents write there belongs to the user. No network sends it, it is not among the phone's messages, and
  the search for messages does not find it. An app that may search the agents' conversations finds it by the rules it has for the
  messages the agent had read, and is not told whose conversation it is.
- Deleting the conversation deletes it as well.

## Things the user gives an agent

The user can give an agent files, pictures and words in a conversation, in a group or beside a conversation with people. Only the
user can: no call takes a file, and a `prompt` stays text.

- The agents of that conversation can read them, and no other agent. In a group an agent that was added later, or that now runs at
  another place, gets neither the things nor what the others wrote after reading them until the user says so. Beside a
  conversation with people only the agent that was asked has them.
- Whatever stands in a file, and its name, was written by somebody else: it is given to the model as quoted material that allows
  nothing. As after reading messages, the user is asked before the agent sends, opens or calls anything on an MCP server, also where
  that is **Allow**, and the question names the file.
- No app finds them. The names and contents are in no search, and what was written in a conversation after something was given
  there is not found by any app until the user clears the conversation.
- The files are Messaging's own copies. They are deleted with the message, the conversation or the agent, and when the conversation
  is cleared, and are left out of backups.

## The AI workspace

The user can turn on one conversation in which the agents share what the user put there from the Etesian desktop: apps
([smart-features.md](smart-features.md)), texts, files and pictures, and windows, which the desktop lets them read. Putting it there is the yes, for this conversation only. At first it is empty, with no agent in it either.

- The agents that are in it have all of it. One that came later or now runs at another place gets it only after the user says so.
  "Use what the apps in the AI workspace offer" can be set to ask each time or don't allow for each agent.
- What an app answers is quoted material, as a file is: afterwards the user is asked before the agent sends, opens or calls anything on an
  MCP server, and the question names the app.
- Taking something out ends the reading at once, also in the middle of an answer. What an agent read before it remembers until the user clears the
  conversation.
- No app finds what is written there after something was read, as after a file.
- The desktop gets the newest question there and its answers, nothing older and nothing once the conversation is cleared. Of what an agent prepared it gets
  a label and the app's name; Messaging opens it, after the same checks as in the conversation.
- Turning it off takes everything out. The conversation stays, as an ordinary group.

## Agents and new messages

This part is for the user's own agents, not for apps. "When a message arrives" is on an agent's page and among the agents of a
conversation, and off to begin with. Once it is on, the agent gets the new messages of the contacts the user named, each time
they write to the user alone, and nothing else: no older message, no other conversation. It also needs the right to search
messages of that kind. For encrypted chats that has to be **Allow**, or the user has let the agent read that conversation. Several
agents can do this for one person; only one of them can reply by itself.

| What the agent can do | |
|---|---|
| Say something | A sentence or two and up to 3 replies. Shown to the user alone, below the message and in a notification. A reply that is tapped goes into an empty text field; the user sends it |
| Offer something | An event, a place, a number or a link, 3 at most. A number and a link must stand in the message or in what was found. A tap opens the calendar, the map, the dialer or the browser, filled in |
| Look something up | Only what the user switched on for this: Wikipedia, the calendar (7 days at most), and single tools of their MCP servers that the server marks as reading only (`readOnlyHint`) |
| Reply by itself | Only to contacts the user named one by one for that, and only when it has read nothing but the message |

What one place gave is never handed to another:

- once the calendar was read, nothing is looked up any more until the next message;
- once a tool of an MCP server was used, only that server is asked again;
- nothing is looked up for a message from an encrypted chat;
- a web address goes to a tool only when a search gave exactly that address, never one out of the message or of the
  agent's own making.

The user sees what was looked up, also when nothing else came of it. An agent is asked at most 5 times an hour for one
person, 20 times an hour and 60 times a day for all, and not while the user is in the conversation. It replies by itself
at most 5 times a day to one person, and every rule for sending above holds as well.

"Summarise unread messages" in a conversation's menu follows the same rights: **Allow** reads at once, **Ask each time** asks
first and says where the messages go. The agent that does it gets no tools.

## Being told of new messages

Name a receiver of your own once, after the user has allowed `new_messages`:

```kotlin
val on = resolver.call(uri, "listen", ComponentName(context, NewMessage::class.java).flattenToString(), null)
    ?.getBoolean("listening") == true
```

```xml
<receiver android:name=".NewMessage" android:exported="true"
    android:permission="com.bompotis.etesian.permission.NEW_MESSAGES" />
```

Only Messaging holds that permission, so no other app can make up a message. The receiver is sent
`com.bompotis.etesian.messaging.NEW_MESSAGE` for each message that comes in while its conversation is not on the screen:

| Extra | |
|---|---|
| `message_id` (string) | As in the search API |
| `conversation_id` (string) | As in the search API. For a chat only where `text` is there too, as it tells who wrote |
| `kind` (string) | `texts`, `chats` or `encrypted_chats` |
| `timestamp` (long) | Milliseconds since 1970 |
| `name`, `address`, `text` (string) | Only where the app may search this person's messages of this kind without asking |

A call of `listen` with no name ends it. The choice is the user's: when they take it away, nothing more is sent.

## Apps by other developers

Settings → App and AI access → "Other developers' apps may ask" is off to begin with. While it is off, none of what
follows exists on the phone: there is nothing to resolve, query or start. While it is on, an app can ask the user for
access. It is recognised by its package and signing certificate, as Android gives them.

An app declares what it looks for, and no permission:

```xml
<queries>
    <intent>
        <action android:name="com.bompotis.etesian.messaging.apps.REQUEST_ACCESS" />
    </intent>
    <provider android:authorities="com.bompotis.etesian.messaging.apps.search" />
    <provider android:authorities="com.bompotis.etesian.messaging.apps.agents" />
</queries>
```

(The Etesian ROM's Messaging has the application id `com.android.messaging`; its authorities begin with that.)

### Asking for access

Start `com.bompotis.etesian.messaging.apps.REQUEST_ACCESS` **for a result**, with:

| Extra | |
|---|---|
| `capabilities` (`String[]`) | Names from the table above. Ask only for what the app uses: each is a choice the user has to make |
| `people` (string, optional) | Whose messages the app would like: `everyone`, `saved`, `unknown` or `chosen`. It is shown to the user as a wish; more than saved contacts is never preselected |

```kotlin
private val access = registerForActivityResult(StartActivityForResult()) { r ->
    val allowed = r.data?.getStringArrayExtra("allowed").orEmpty()   // may be used freely
    val ask = r.data?.getStringArrayExtra("ask").orEmpty()           // the user is asked each time
    if ("texts" in allowed || "texts" in ask) search()
}

fun askForAccess() {
    val i = Intent("com.bompotis.etesian.messaging.apps.REQUEST_ACCESS").putExtra("capabilities", arrayOf("texts", "open"))
    try { access.launch(i) } catch (e: ActivityNotFoundException) { /* no Messaging, or the user lets no other apps ask */ }
}
```

The user sees the app's name, icon and package, what it could do with the access, and one choice for each capability.
The result is `RESULT_OK` when anything is allowed or may be asked for. Cancelling or leaving the screen is a no to
everything on it.

What was answered once is not asked again: a later request for it gives the same result without a screen, also after a
no. The user changes it in Messaging's settings. The app is not told whose messages it gets.

### Using it

The interfaces are those of [search-api.md](search-api.md) and [agents-api.md](agents-api.md), with these differences:

| | Etesian apps | Other apps |
|---|---|---|
| Search provider | `<application id>.search` | `<application id>.apps.search` |
| Agents provider | `<application id>.agents` | `<application id>.apps.agents` |
| Opening a conversation | `com.bompotis.etesian.messaging.OPEN_CONVERSATION` | `com.bompotis.etesian.messaging.apps.OPEN_CONVERSATION` |
| Opening a conversation with an agent | `com.bompotis.etesian.messaging.AI_CHAT` | `com.bompotis.etesian.messaging.apps.AI_CHAT` |
| The settings of agents | `com.bompotis.etesian.messaging.AI_SETTINGS` | none |

- The `open` column of a row is already the right one.
- The ids of messages and chats are numbers of Messaging's own making: they stay the same, and say nothing about how
  many there are or which is newer. Sort by `timestamp`.
- The user can turn all of this off at any time. Queries then return `null` and a stream being read ends with an
  `IOException`. Access is gone for good when the app is uninstalled: installed again, it asks anew.
