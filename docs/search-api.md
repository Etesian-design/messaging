# Search API

Other Etesian apps read messages through Etesian Messaging instead of holding the phone's SMS permissions. Etesian
Glance uses it for the messages in its search: a content provider with two read-only queries, and an intent that opens a
conversation. The same provider takes messages to send and tells of new ones: [access.md](access.md) has both. It comes from `patches/messaging/0005-search-api.patch`
(`src/com/android/messaging/etesian/search/`).

## Who may use it

Apps holding `com.bompotis.etesian.permission.SEARCH_MESSAGES`. Messaging defines it with protection level
`signature|preinstalled`, so Android grants it only to apps signed with the key Messaging is signed with, and to apps
that are part of the phone's system (in the Etesian ROM Glance has the ROM's key). Every other app gets a
`SecurityException`. A system app that is not Etesian's is treated as an app by another developer. Apps by other developers have an entry of their own, when the user turns it
on: see [access.md](access.md).

Holding the permission lets an app ask. What it gets is the user's choice, for each app: the texts, the chats from other
networks, the encrypted chats, the list of conversations and opening one are allowed, asked for each time or not
allowed. A caller must expect an empty result with the extras `access`, `access_question` and `access_text`:
[access.md](access.md) says how to show them.

A caller declares:

```xml
<uses-permission android:name="com.bompotis.etesian.permission.SEARCH_MESSAGES" />
<queries>
    <provider android:authorities="com.bompotis.etesian.messaging.search" />
    <provider android:authorities="com.android.messaging.search" />
</queries>
```

Only Messaging defines the permission. A caller must not define it as well: two apps signed with different keys that
define one permission cannot be installed together. Android grants the permission whichever of the two apps is
installed first.

## Finding Messaging

The provider's authority is Messaging's application id followed by `.search`:

| Messaging | Authority |
|---|---|
| The standalone app | `com.bompotis.etesian.messaging.search` |
| The Etesian ROM's | `com.android.messaging.search` |

Resolve both with `PackageManager.resolveContentProvider`; the one that resolves is installed. When both do, use the
phone's SMS app. A caller that shows the results should also check that the provider's package is signed as the
caller is (`PackageManager.checkSignatures`) or is part of the system.

## Queries

The caller gives the parameters below and nothing else: the projection, selection, selection arguments and sort order
of `ContentResolver.query` are ignored. Query off the main thread.

### `content://<authority>/search?q=<text>&limit=<n>&since=<ms>`

Messages that hold every word of `q` (words are split at spaces; at most 8) in their text, in the conversation's name
or in the other side's address, newest first. Case is ignored for ASCII letters. `%` and `_` are plain characters.
A `q` under two characters gives no rows.

| Parameter | |
|---|---|
| `q` | the text to find |
| `limit` | most rows wanted: 1 to 100, 20 when left out |
| `since` | only messages at or after this time, in milliseconds since 1970; all when left out |

| Column | |
|---|---|
| `_id` | the row's number in this result |
| `conversation_id` | the conversation, as text |
| `message_id` | the message in it, as text |
| `name` | the conversation's name: the contact, the group's members, or the address when it is no contact |
| `address` | the other side's normalised address (a phone number in international form); empty for a group |
| `snippet` | the message's text on one line, at most 140 characters, cut around the first word found |
| `timestamp` | when it was received or sent, milliseconds since 1970 |
| `direction` | `in` or `out` |
| `protocol` | `sms`, `mms`, or for a chat from another network through Cloud Companion the network: `irc`, `xmpp`, `matrix`, `signal`, `telegram`, `nctalk`, `sip` |
| `unread` | 1 for a received message not read yet, else 0. A chat's messages have no mark of their own: 1 for a received one while its conversation has unread messages |
| `can` | what Messaging does with this message when asked, separated by commas: `copy`, `share`, `delete`; empty for a chat, and for apps by other developers (see below) |
| `open` | an intent URI that opens the conversation at this message (see below) |

Drafts are not searched. Chats from other networks are searched only while they show in Messaging (Cloud Companion
connected and chats allowed), and those of the phone's own XMPP accounts always. End-to-end encrypted messages are a kind
of their own, which the user allows separately. Conversations with agents are not here: see [agents-api.md](agents-api.md).

### `content://<authority>/conversations?limit=<n>`

The conversations with the latest messages, newest first; archived ones are left out.

| Column | |
|---|---|
| `_id` | the row's number in this result |
| `conversation_id`, `name`, `address`, `protocol` | as above |
| `snippet` | the latest message's text; empty when the app may not search that kind of message |
| `timestamp` | the latest message's time |
| `direction` | the latest message's, `in` or `out` |
| `unread` | how many received messages are not read |
| `open` | an intent URI that opens the conversation |

## Opening a conversation

Start an activity with action `com.bompotis.etesian.messaging.OPEN_CONVERSATION`, the package set to Messaging's, and
the string extras `conversation_id` and, to scroll to a message, `message_id`. The starting app needs the permission.
A row's `open` column is that intent, ready for `Intent.parseUri(open, Intent.URI_INTENT_SCHEME)`:

```
intent:#Intent;action=com.bompotis.etesian.messaging.OPEN_CONVERSATION;package=com.bompotis.etesian.messaging;S.conversation_id=7;S.message_id=42;end
```

When the user is to be asked first, Messaging does so and goes on after a yes. A conversation that is gone, or of someone whose
messages the app does not get, opens the conversation list. A chat from another network opens at its end.

### Doing something with a message

For the menu of a message in its search, an Etesian app can put the string extra `do` in a row's `open` intent, with one
of the words in the row's `can`. In place of opening the conversation Messaging then copies the whole text (`copy`),
offers it to other apps (`share`), or deletes the message (`delete`), which it always asks the user first, with the
message in the question. The app that asked gets nothing back, and is held to the same rules as for opening the
conversation. Search again when your screen is back in front.
