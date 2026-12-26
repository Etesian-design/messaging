# Smart features

An app can offer the user's agents something to read or to prepare: Etesian Calendar offers the events and a new event. The user
puts the app into the AI workspace, on the Etesian desktop, and the agents there can use it. This page says how an app offers
a smart feature, and what Messaging does with it. The code is in `ai/` (`Features.kt`).

The words are those of the [Model Context Protocol](https://modelcontextprotocol.io) (MCP), its `tools/list` and
`tools/call`, carried by `ContentResolver.call` in place of HTTP. So the tools of an app look the same to an agent as those of an
MCP server.

## Which apps

Etesian apps only. Messaging uses an app when both hold the same signing key, or when both are part of the system image and it is
one of those named in `Kin.OFFERING`. This is looked at before the app is listed and again at each call. A new
app of the ROM has to be added there.

The offering app checks who asks in the same way, **at each call**: `getCallingPackage()` has the app's own signature, or
both apps have `ApplicationInfo.FLAG_SYSTEM` and the caller is `com.android.messaging`. Everyone else gets a `SecurityException`.
Don't guard the provider with a permission that another app defines: whoever is installed first could define it.

## Offering one

An exported provider with this intent filter. Its authority is free; the application id and `.smart` is the custom.

```xml
<provider
    android:name=".SmartFeature"
    android:authorities="${applicationId}.smart"
    android:exported="true">
    <intent-filter>
        <action android:name="com.bompotis.etesian.SMART_FEATURE" />
    </intent-filter>
</provider>
```

One provider for each app. All calls are `call(authority, method, arg, null)`: `arg` is the JSON of the parameters, or null. The
`Bundle` that comes back has a string `result` (JSON) or a string `error` (JSON with `code` and `message`; the codes are those of
JSON-RPC: -32601 no such method, -32700 not JSON, -32603 it did not work).

| Method | Parameters | Result |
|---|---|---|
| `feature/describe` | | `version` (1), `title` (the app's name), `reads` (a line for the user: what it can read) and `prepares` (what it can prepare; may be empty) |
| `tools/list` | `cursor` | `tools`, and `nextCursor` when there are more |
| `tools/call` | `name`, `arguments` | `content` (`{"type":"text","text":…}`), and `isError` when it did not work |

Say what went wrong as a text with `isError`, in words the user can read too: "This window can't be read". A call has 30
seconds, a list 10. A slow call is given up, and an app that ends in the middle is told of in the conversation.

Text for the user is in the user's language. Descriptions of tools are for the model, in English.

## Tools that read, tools that prepare

There are only these two kinds. Every tool has the annotation `readOnlyHint` true, as calling it changes nothing. A tool without it
is not offered to the agents, so nothing can be sent, saved, closed or deleted this way.

A tool that **prepares** has this in its `_meta`:

```json
{"name": "prepare_event", "description": "…", "inputSchema": {…},
 "annotations": {"readOnlyHint": true},
 "_meta": {"com.bompotis.etesian/prepares": true}}
```

and its result says what a tap opens:

```json
{"content": [{"type": "text", "text": "Prepared"}],
 "_meta": {"com.bompotis.etesian/open": {
   "label": "New event: Lunch, Mon, Dec 28, 1 – 2 PM",
   "action": "android.intent.action.INSERT",
   "type": "vnd.android.cursor.dir/event",
   "extras": {"title": "Lunch", "beginTime": 1798462800000}}}}
```

Messaging shows the label as a button under the agent's answer. Nothing happens before the user taps it. The tap opens the action in
the app that offered it and in no other: a screen that is exported, needs no permission and has the category `DEFAULT`. `data` can be
given too. Extras are strings, whole numbers, decimals and true or false. Everything else is left out: another package, a
component, flags, a selector, a grant for a file. The screen shows the user what was prepared and lets them decide: it is
opened with what a model wrote, so check it as anything from outside.

## Long and unreadable things

One answer holds 60,000 characters; what is longer is cut, and the agent is told so. For long texts let the tool take a `part`, and
say in the answer how many there are. For things that can't be read answer with `isError` and the reason.

## The desktop's windows

A desktop offers the windows that are in the AI workspace: a tool lists them, with an id for each, and another reads a part of one by its id.
This feature is there by itself while a window is, and the user does not add it: see [workspace-api.md](workspace-api.md#windows).

## What Messaging does with it

- A tool is named `app_<title>__<name>` for the model and can't take the name of another tool. An app has at most 24. Names and descriptions are
  cut and cleaned; the list is read anew for each message of the user. After an update of the app in the middle of an answer, only tools
  that are still as the model was told of them are called.
- What an app answers is given to the model as quoted material that allows nothing, whoever wrote it. It counts as something private the
  agent has read. From then on the user is asked before it sends, opens or calls anything on an MCP server, also where
  that is **Allow**, and the question names the app: "It has read your Calendar".
- An app is there only in the AI workspace: not in an agent's own conversation, not beside a conversation with people, and not
  for what an app asks an agent.
- When the user takes it out, the next call is refused, and an answer that is still on its way is thrown away.
- "Use what the apps in the AI workspace offer" on an agent's access page can be set to ask each time or don't allow.
