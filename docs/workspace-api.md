# The AI workspace, for the desktop

The AI workspace is one conversation in Etesian Messaging with one or more of the user's agents, and everything the user has put
there for them to use: apps with a [smart feature](smart-features.md), texts, files and pictures. The user turns it on in Messaging,
under Settings → Agents. The desktop of Etesian's home app fills it through this API. The code is in `ai/`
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
or a string `error`, both JSON. Call it off the main thread: a file is copied, and an app is asked, while you wait.

| Method | `arg` | `result` |
|---|---|---|
| `workspace/state` | | See below. The only call that works while the workspace is off |
| `workspace/agents` | | `agents`: every agent of the user: `agent` (its id), `name`, `in` (it is in the workspace), `ready` (it can answer), `runs` (a line on where it runs) |
| `workspace/apps` | | `apps`: every app that offers something: `package`, `title`, `reads` and `prepares` (lines for the user), `in` |
| `workspace/add` | one of `agent` (id), `app` (package), `text` with an optional `title`, `uri` (a content URI) | For an app its lines, for a text or file its item, for one that is there already `already` true |
| `workspace/remove` | one of `agent`, `app`, `item` (id) | Empty, also when it was not there |
| `workspace/ask` | `text` | Empty. The text stands in the conversation as the user's message, and the agents answer there |

Adding never replaces anything, and the same thing twice is one. There is room for 12 apps, and 40 things or 100 MB. An event is a text: its title,
and time, place and notes as the text.

### State

```json
{"on": true,
 "agents": [{"agent": "…", "name": "Anna", "in": true, "ready": true, "runs": "Runs on your own server, 192.168.1.10"}],
 "apps": [{"package": "org.lineageos.etar", "title": "Calendar", "reads": "…", "prepares": "…", "there": true}],
 "items": [{"item": "f9d38c5b3003", "name": "Dentist", "size": 58, "kind": "text"}],
 "writing": false, "asks": false}
```

- When it is off: `{"on": false, "can_be_on": true}`. `can_be_on` is false while the user has no agent.
- `there` false: the app was removed, or can't be used any more.
- An item can have `copying` (it is not ready yet) or `problem` (it can't be read, and no agent gets it): `kind`, `no_pictures`, `big`,
  `empty`, `password`, `broken`, `scan`, `no_pdf`, `gone`, `many` or `full`. A `kind` is there once it is copied.
- `writing`: an agent is answering. `asks`: a question waits for the user in the conversation. What the agents write is not
  given to the desktop.

### Errors

`code` and `message`: -32602 not understood, -32601 no such method, -32603 it did not work, -32001 the user does not allow it (the `Bundle`
has the extras of [access.md](access.md) then), -32002 the workspace is off. The messages are in English and for you, not for the user.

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
off, when something goes in or out, and when `writing` or `asks` changes. Android tells apps in the background later.

## Opening it

```kotlin
Intent("com.bompotis.etesian.messaging.AI_WORKSPACE").setPackage(messaging)
```

opens the conversation. While the workspace is off it opens the page where the user turns it on. Messaging looks at who starts it, as Android
tells it, so start it from the desktop's own screen. Any other app is turned away.

## Windows

A desktop that lets agents read a window offers that as a [smart feature](smart-features.md) of its own: its package is one
of those Messaging asks. The user puts it into the workspace as any app.
