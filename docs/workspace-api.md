# The AI workspace, for the desktop

The AI workspace is one conversation in Etesian Messaging with the agents the user chose for it, and everything the user has put
there for them to use: apps with a [smart feature](smart-features.md), texts, files and pictures. The user turns it on in Messaging,
under Settings → Agents; it is empty then, with no agent in it either. The desktop of Etesian's home app fills it through this API. The code is in `ai/`
(`WorkspaceProvider.kt`).

## Who may use it

The app `com.bompotis.etesian.launcher`, and no other, when it holds Messaging's signing key or both are part of the system image. This is
looked at at each call; everyone else gets a `SecurityException`. No permission is needed. The user can take the access away in
"App and AI access".

**Everything the desktop adds is the user's own act**, a drag or a tap that says what it does. Messaging asks nothing more, and
the agents can read it from then on. Never add something by itself.

## Calls

The authority is Messaging's application id and `.workspace`: `com.android.messaging.workspace` in the ROM,
`com.bompotis.etesian.messaging.workspace` for the standalone app. Declare both in `<queries>`, and use the one that
`PackageManager.resolveContentProvider` finds. When there is none, there is no AI workspace: offer nothing.

All calls are `resolver.call(authority, method, arg, null)`, with `arg` a JSON object or null. The `Bundle` has a string `result`
or a string `error`, both JSON. Call it off the main thread: a file is copied, and an app is asked, while you wait. Better still, call it
through `acquireUnstableContentProviderClient`: when Messaging is ended in the middle, for an update or for memory, your process stays.

| Method | `arg` | `result` |
|---|---|---|
| `workspace/state` | | See below. The only call that works while the workspace is off |
| `workspace/agents` | | `agents`: every agent of the user: `agent` (its id), `name`, `in` (it is in the workspace), `ready` (it can answer), `runs` (a line on where it runs), `place` (`phone`, `own`: a server of the user's, or `service`) and `host` (the server or service, empty for the phone), `face` (the address of its [picture](#faces)) |
| `workspace/apps` | | `apps`: every app that offers something: `package`, `title`, `reads` and `prepares` (lines for the user), `in` |
| `workspace/add` | one of `agents` (a list of ids), `agent` (id), `app` (package), `text` with an optional `title`, `from` and `note`, `uri` (a content URI) | For an app its lines, for a text or file its item, for one that is there already `already` true |
| `workspace/remove` | one of `agents`, `agent`, `app`, `item` (id) | Empty, also when it was not there |
| `workspace/ask` | `text` | Empty. The text stands in the conversation as the user's message, and the agents answer there |
| `workspace/answer` | | The user's last words there and what was [answered](#the-answer) |
| `workspace/open` | `button` (its id in the answer) | Empty. The `Bundle` has a `PendingIntent` as `intent`: see [Buttons](#buttons) |
| `workspace/hide` | `at` | Empty. The answer is [not on the screen](#while-it-is-on-the-screen) any more |
| `workspace/stop` | | Empty. Whoever is answering stops, and nobody speaks after it. Nothing happens when nobody is |

Adding never replaces anything, and the same thing twice is one. There is room for 12 apps, and 40 things or 100 MB. An event is a text: its title,
and time, place and notes as the text.

`from` is the package of the app a text is of, and `note` a line about it of at most 80 characters: "Event, today 14:00". Messaging shows
the app's icon and the line, and tells the agents both with the text. An app that is not installed is left out. When the same text comes again
from the same app, the new `note` counts.

With `agents` either all of them are added or, when one does not exist, none.

### State

```json
{"on": true,
 "agents": [{"agent": "…", "name": "Anna", "face": "content://…", "in": true, "ready": true, "runs": "Runs on your own server, 192.168.1.10", "place": "own", "host": "192.168.1.10"}],
 "apps": [{"package": "org.lineageos.etar", "title": "Calendar", "reads": "…", "prepares": "…", "there": true}],
 "items": [{"item": "f9d38c5b3003", "name": "Dentist", "size": 58, "kind": "text", "from": "org.lineageos.etar", "app": "Calendar", "note": "Event, today 14:00"}],
 "writing": false, "asks": false}
```

- When it is off: `{"on": false, "can_be_on": true}`. `can_be_on` is false while the user has no agent.
- `agents` can be empty: the workspace stays on when the last one is taken out. Asking is an error then.
- `there` false: the app was removed, or can't be used any more.
- `from`, `app` (the app's name) and `note` are there when they were given.
- An item can have `copying` (it is not ready yet) or `problem` (it can't be read, and no agent gets it): `kind`, `no_pictures`, `big`,
  `empty`, `password`, `broken`, `scan`, `no_pdf`, `gone`, `many` or `full`. A `kind` is there once it is copied.
- `writing`: an agent is answering. `asks`: a question waits for the user in the conversation.

### The answer

`workspace/answer` gives the newest exchange, and nothing before it: what the user wrote last in the workspace's conversation, on the desktop or in
Messaging, and what each agent answered, in the order they spoke.

```json
{"asked": "When is lunch?", "given": ["menu.pdf"], "state": "writing",
 "answers": [
  {"agent": "…", "name": "Anna", "text": "You are free from 13:00.", "state": "done",
   "buttons": [{"button": "214.0", "label": "New event: Lunch", "app": "Calendar", "package": "org.lineageos.etar"}]},
  {"agent": "…", "name": "Ben", "text": "Then I", "state": "writing", "buttons": []}]}
```

- It is `{}` before anything was asked and after the user cleared the conversation.
- `asked` has at most 1,000 characters and `asked_more` when there are more; `text` 4,000 and `more`. Of more than 12 answers the last 12
  are given, and `more` stands beside `answers`. The rest is in Messaging. `given`: the names of what the user gave with these words.
- `text` is plain text without Markdown. Show it as text: never as HTML, and never make its links open by themselves.
- `state` of an answer: `writing`, `asks` (it waits for the user's yes or no, which is given in the conversation), `stopped`, `failed` with
  `problem` (why, in the user's language), or `done`. `state` beside `answers` is about the whole exchange: `writing` until the last
  agent is done, `asks`, `stopped` or `done`.
- An agent that has nothing to add is not there. `waiting`: the names of agents that speak only once the user lets them go on, in the conversation.

### While it is on the screen

The user reads an answer where it stands. While the desktop shows it, Messaging gives no notification of it, makes no sound and does not count it as
unread, as for a conversation that is open. For that, give extras with every `workspace/answer` as long as the answer is in sight:

```kotlin
resolver.call(authority, "workspace/answer", null, Bundle().apply { putBinder("showing", token); putLong("since", since) })
```

`token` is any `Binder` of the desktop's, the same each time: when its process ends, so does the showing. `since` is when it came on the
screen, by `SystemClock.elapsedRealtime()`. When it is out of sight (the menu closes, another page opens, the screen goes off), call `workspace/hide` with
`at`, the time by the same clock. An answer that was asked for before that does not count any more. Asking without these extras ends it too.

A question that waits for the user still gives its notification: it is answered in the conversation alone.

### Buttons

A button is something an agent prepared in an app, such as a new event, which the user looks at and saves there. The desktop learns its label
and the app, not what is in it. At the user's tap ask for the `PendingIntent` and send it at once, from the desktop's own activity and to
its display:

```kotlin
val b = resolver.call(authority, "workspace/open", JSONObject().put("button", id).toString(), null)
val options = ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId)
    .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
b?.getParcelable("intent", PendingIntent::class.java)?.send(activity, 0, null, null, null, null, options.toBundle())
```

It works once, and only for a button of the newest exchange. Messaging makes it anew each time and looks at the app again: the error is
-32003 when the app is gone. Never send it without a tap.

### Faces

`face` is the address of the agent's picture as Messaging's list shows it: a PNG, 192 pixels wide, already cut to its shape, with the
letter tile for an agent that has no photo. Read it with `resolver.openInputStream`, off the main thread. The address changes when the
picture does, so it can be kept by its address.

### Errors

`code` and `message`: -32602 not understood, -32601 no such method, -32603 it did not work, -32001 the user does not allow it (the `Bundle`
has the extras of [access.md](access.md) then), -32002 the workspace is off,
-32003 what a button opened is not there any more. The messages are in English and for you, not for the user.

## Files

Messaging copies a file while `workspace/add` runs and needs the original no more. Let it read the URI for that time: for a file
that was dropped, ask for the drop's permissions (`Activity.requestDragAndDropPermissions`), and then

```kotlin
context.grantUriPermission(messaging, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
try { resolver.call(authority, "workspace/add", JSONObject().put("uri", uri.toString()).toString(), null) }
finally { context.revokeUriPermission(messaging, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
```

## Being told of changes

Register a `ContentObserver` for `content://<authority>/state`, and ask for the state when it is told. It is told when the workspace is turned on or
off, when something goes in or out, and when `writing` or `asks` changes.

For the answer register one for `content://<authority>/answer`, and ask for the answer when it is told. While an agent writes it is told at most
twice a second, and once more after the last change. Android tells apps in the background later.

Nothing is told when Messaging is ended in the middle of an answer. So ask again by yourself every few seconds while `state` is `writing` and you
hear nothing: it is `stopped` then.

## Opening it

```kotlin
Intent("com.bompotis.etesian.messaging.AI_WORKSPACE").setPackage(messaging)
```

opens the conversation. While the workspace is off it opens the page where the user turns it on. Messaging looks at who starts it, as Android
tells it, so start it from the desktop's own screen. Any other app is turned away.

## Windows

A desktop that lets agents read a window offers that as a [smart feature](smart-features.md) of its own. Unlike an app's it is not put in or
taken out: the user does that with the windows. So it is neither in `apps` nor in what `workspace/apps` gives, and can't be added.
Messaging asks the desktop for `feature/describe` each time an agent begins to answer. Answer with an error while there is no window in the
workspace: then the agents hear nothing of it. At each `tools/call` look at which windows are there now; one that was moved out can't be read.
