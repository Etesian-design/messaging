# App and AI access

The user decides what each app and each AI model may do with Etesian Messaging: **Allow**, **Ask each time** or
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
| `conversations` | List the conversations: names and times, and the latest words of the kinds it may search |
| `open` | Open a conversation or an AI chat on the screen |
| `assistant` | Ask the AI assistant: `enabled` and `answer` |
| `start_ai_chats` | Start and keep AI chats: `ask`, `save`, and `AI_CHAT` with a `prompt` |
| `ai_chats` | Search the AI chats |

To begin with, Etesian Glance may do all of these, but asks for encrypted chats; every other Etesian app asks each time;
an app by another developer may do nothing.

For each kind of message the user also chooses whose: everyone, saved contacts, unknown senders only, or chosen
contacts. A group counts only when everyone in it does. Messages of other people are left out before the limit is
counted, and nothing tells that there are any: a conversation that is held back opens as one that no longer exists.

An answer the assistant gave after it had read messages is found by `ai_chats` only for an app that may search those
messages itself. A model that an app starts gets no more than that app: the stricter rule of the two holds.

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
- The question is about what the call needed. It never shows the words that were searched.
- One question is on the screen at a time, and one left unanswered for 2 minutes is a no.

Starting an activity (`OPEN_CONVERSATION`, `AI_CHAT`) needs none of this: Messaging asks by itself and goes on after a
yes.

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
| Assistant's provider | `<application id>.agents` | `<application id>.apps.agents` |
| Opening a conversation | `com.bompotis.etesian.messaging.OPEN_CONVERSATION` | `com.bompotis.etesian.messaging.apps.OPEN_CONVERSATION` |
| Opening an AI chat | `com.bompotis.etesian.messaging.AI_CHAT` | `com.bompotis.etesian.messaging.apps.AI_CHAT` |
| The assistant's settings | `com.bompotis.etesian.messaging.AI_SETTINGS` | none |

- The `open` column of a row is already the right one.
- The ids of messages and chats are numbers of Messaging's own making: they stay the same, and say nothing about how
  many there are or which is newer. Sort by `timestamp`.
- The user can turn all of this off at any time. Queries then return `null` and a stream being read ends with an
  `IOException`. Access is gone for good when the app is uninstalled: installed again, it asks anew.
