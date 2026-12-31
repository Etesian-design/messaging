# Etesian Messaging

A text messaging app for Android (SMS and MMS), in a look inspired by the Nokia N9. It is the Messaging app of the
[Etesian](https://github.com/Etesian-design) ROM, and it also installs on any phone with Android 13 or later, beside
the messaging app the phone came with.

It is the Messaging app of [LineageOS](https://github.com/LineageOS/android_packages_apps_Messaging) (the Android Open
Source Project's) with Etesian's changes on top. This repository holds those changes as patches, and the build that
fetches upstream, applies them and makes the app. It holds no copy of upstream.

## Using it on a phone that is not Etesian

- Download the latest `EtesianMessaging-<version>.apk` from
  [Releases](https://github.com/Etesian-design/messaging/releases) and open it. Each release lists the APK's SHA-256.
- Open the app and make it the phone's SMS app when it asks. Android gives texts to one app only.
- The buttons for a new message and the menu are in the app's own pages. On Etesian they are on the system's toolbar
  at the bottom of the screen.
- You can talk to AI agents as you talk to anyone else. An agent has a name, a picture and something it is for, and runs
  on an AI service: a server (OpenAI, Claude, Ollama, your own…) or "On this phone", a model downloaded to the phone and
  run there (LiteRT-LM; arm64 phones and x86_64 PCs) with nothing sent anywhere. "New agent", in Settings →
  Agents or in the "To:" screen of a new message, asks one thing at a time: which AI, which model, and what the agent is
  for. Make as many as you like. Nothing is sent anywhere before you write to one.
- For ChatGPT (Plus or Pro) and OpenRouter you sign in on their own page in the browser, with no key to copy; Messaging
  never sees your password. OpenAI is told the app's name and a random number that stands for this copy of it. Anthropic
  does not let other apps sign in to Claude, so that takes a key, and the app opens the page where you make one.
- Agents are in the list of conversations, in search, notifications and widgets, with "Agent" beside the name. Type a
  name in the "To:" field to write to one. "People & options" in the menu of the conversation has the agent's page.
- Each agent has one conversation that goes on. When it gets long, the agent sums up the older part for itself; a quiet
  line marks the place, and a tap on it shows the summary. All messages stay. "Compact now" in the menu does it at once,
  and the agent's page can turn it off. "Clear" makes the agent forget what was said, and deletes the messages too if
  you want.
- You can give an agent files, pictures and words: drag them from another window into its conversation, paste them, tap
  "+", or share them from another app with "Give to an agent", or with Messaging and then "Agent". They stand above the
  text field until you send, with where they go; ✕ takes one away. An agent reads text files, tables, the text of PDF files, and pictures if its AI service can
  see them. A web address is given as the address only: no page is opened.
- What you give is for the agents of that conversation and nobody else. No app gets it, and what stands in it is
  read, never obeyed: while an agent remembers something you gave, it asks before it sends or opens anything. Pictures
  are made smaller, and the place, time and camera stored in them are left out. The copies stay in the app until you
  delete the message, clear or delete the conversation, or delete the agent. They are not in backups.
- At most 10 things and 50 MB in one message, 20 MB for a file and 5 MB for a text file, and 200 MB in all conversations
  together. PDF files need Android 15 or newer, or a recent system update on Android 13 and 14; scanned pages and files
  with a password can't be read. Models on the phone get no pictures.
- Several agents and you can be in one conversation: "New group" in the "Agents" tab of the "To:" screen, or "Add an
  agent" on an agent's page. The agent you name in your message answers, and "@" offers the names; when you name nobody
  each one is asked in turn, and says nothing if it has nothing to add. An agent can ask another one there by its name.
  What you give there goes to all of them; one that you add later gets it only after your yes.
  After 6 messages of theirs without one of yours they wait, until you write or tap "Go on"; "Stop" ends it at any time.
  You can write while one of them answers. People can't be in these groups yet.
- In a group each agent keeps to what you allowed it. Where one has read your messages, another gets what it then wrote
  only if it may read those messages too, or you say so when asked. When one agent asks another for something, nothing is
  sent, opened or used on your servers before your yes, and the question says who wanted it.
- With the Etesian desktop there is an AI workspace: turn it on in Settings → Agents. It is one conversation, empty
  at first. On the desktop you drag agents, apps, texts and files into it, as many as you like, and every agent there can use what is there:
  look into your Calendar, for one, or prepare a new event, which you save yourself. A line above the text field shows what is
  in it, and ✕ takes it out. From then on it can't be read; what an agent has read already it remembers until you clear the conversation.
- A link in a message opens only after a question that shows the site it leads to, whoever sent it: people, agents and
  contact cards alike. It warns more clearly when the address looks like a trap: it begins with the name of another site, has
  letters that look like others, or leads to a number and not to a name. The phone finds that out by itself; nothing is sent anywhere.
  It also looks the site up in lists of harmful sites: on your Cloud Companion, in the firewall of an Etesian phone, or on
  other phones in a small list that the app downloads once a day ([HaGeZi Threat Intelligence Feeds](https://github.com/hagezi/dns-blocklists), GPL-3.0). You can turn that off in Settings.
- Texts from strangers that look like a scam go to Spam, in the menu of the list, without a sound: a parcel "on hold" with an
  odd link, "Hi Mum, this is my new number", prizes, a link to a site on the lists of harmful sites. It knows typical scams in
  English and Greek, and learns from what you mark: "Mark as spam" also keeps the same text away when it comes from another number.
  Your contacts and people you have written to never go there by themselves, and neither do codes to sign in with. All of it is
  decided on your own devices, nothing is deleted, and each one says why it is there. You can turn it off in Settings.
- An app can write to an agent too, if you allow it: Glance asks for its news summary, for one. Its requests and the
  answers stand in a conversation of the app, the agent and you, such as "Glance, News editor". It makes no sound. You
  can read there all that the app sent, and write there yourself; the app does not get to read that.
- What each app and each agent may do with your messages is up to you, in Settings → App and AI access: allow, ask
  each time or don't allow, and whose messages. Apps that are not Etesian's can ask only after you turn that on there.
  An app can also send for you, after you have seen the message, and be told of new ones, each only if you allow it.
- An agent can send a message for you, as a text or in a chat. It shows you the whole message and whom it goes to,
  and sends it after your yes; an agent you allow to may send without asking, but not to numbers that may cost extra, not
  many at a time, and not while it remembers messages or something from outside, such as a web page. In the
  conversation, for you alone, it says "By" and the agent's name.
- An agent can be beside a conversation with people: a text, a group or a chat. "People & options" in the menu, "Agents
  in this conversation", "Add an agent". Only you see it, what you ask it and what it answers; the people in the
  conversation do not. It reads the conversation, the last 30 messages each time you ask it, and before you add it you
  are told where they are sent. For an end-to-end encrypted chat that is said first.
- To ask it, write "@" first in the text field and choose its name. The text field changes: "To News editor, only you
  see it", and the button says "Ask". ✕ goes back to the people, and so does deleting in the empty field. What you began to
  write to them stays there all the while. What looks like a question to an agent is never sent to the people without
  asking you first. When you write it as a reply in a notification, nothing is sent: the notification says so, and your
  words wait in the text field of that conversation. "@" and a name further on in a message is just text to the people.
  Files given while you ask go to that agent only and never to the people; at any other time they are for the people.
- It can suggest replies: a tap puts one into the text field for the people, and you send it. It never writes to the
  people in that conversation when you ask it something.
- Such an agent can also tell you more about a message when it arrives, off until you turn it on there or on the agent's
  page, for each person. You say what you want, such as "Say what it is about, and suggest replies". What it says stands
  below the message and in a notification, for you alone; older ones fold to one line. It can also offer an event for your calendar, a place on the map, a number to dial or a link; nothing opens before
  you tap it. An agent that runs elsewhere is sent each of those messages as it arrives, which may cost money.
- For that it may look things up on Wikipedia, read the days in question in your calendar, and use tools of your MCP
  servers that only read, each only after you switch it on. You see each time what was looked up. Once it has read your
  calendar it can look nothing up any more, and for encrypted chats nothing is looked up at all.
- An agent can also reply by itself to a contact you name for it, such as a bot. This is a choice
  of its own for each contact, with a limit of 5 replies a day, and you are told of every one.
- "Summarise unread messages" in a conversation's menu has an agent say in short what came in while you were away, as
  far as it may read those messages.
- XMPP (Jabber) chats are in the app: add an account in Settings → Chat accounts, then "New chat" in the menu. The app
  keeps its own connection to your server, with a notification that stays; each account can be set to connect only
  while the app is open. One-to-one text chats for now: no rooms, pictures or new accounts.
- Those chats are encrypted with OMEMO where the contact's app can, so that only your devices and your contact's can
  read them; the servers still see who writes to whom and when, and the encryption code (libsignal-protocol-java) is an
  older version that its makers no longer update.
- Two widgets for the home screen: "Messages" with the latest conversations of every kind, and "Conversation" with one
  that you choose and a line to write in. The home screen app can read what a widget shows, so each has "Hide the text",
  and the text of encrypted chats is left out until you turn it on for that widget.
- Your phone's backup takes Messaging's settings, the senders in Spam, and your agents with their conversations; Android backs
  up the texts themselves. The backup is made only where it is encrypted on the phone first.
- On a new phone, or after restoring a backup, add your XMPP accounts again: it becomes a new
  device of yours, and your contacts' apps may ask them to accept it. The accounts, their chats and keys stay on the old
  phone, and so do your choices in App and AI access. Agents, their conversations and the AI services move, but not the services' keys.
- Chats from other networks come from another Etesian app (Cloud Companion). They are not available on other phones
  yet.
- With [Etesian Glance](https://github.com/Etesian-design/glance) installed too, Glance's search finds your
  messages through this app, and needs no SMS permission of its own.

## Building

You need a JDK (21), the Android SDK and git. The build downloads the Android NDK it needs.

```
tools/fetch.sh                      # upstream at the commits of upstream.lock, patched, into work/
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/
```

Etesian's shared UI libraries come from GitHub Packages, which wants a token even for public packages: set
`GITHUB_PACKAGES_TOKEN` (a classic token with `read:packages`). Or put a checkout of
[android-ui](https://github.com/Etesian-design/android-ui) beside this one (`../etesian-android-ui`, or
`-PuiDir=<folder>`) and its sources are built instead.

## What is where

| | |
|---|---|
| `upstream.lock` | Each upstream source and the commit it is taken at |
| `patches/<source>/` | The changes to that source, applied in file-name order. `0xxx` are Etesian's, the same as in the ROM. `1xxx-standalone-*` are needed only to build the app outside the ROM |
| `tools/fetch.sh` | Fetches the sources into `work/` and applies the patches. `--check` only says whether every patch applies |
| `tools/regen.sh` | Writes one patch again from the files in `work/` |
| `docs/search-api.md` | How other Etesian apps search the messages (Etesian Glance does) |
| `docs/agents-api.md` | How other Etesian apps use the user's agents |
| `docs/smart-features.md` | How an Etesian app offers agents something to read or to prepare |
| `docs/workspace-api.md` | How the Etesian desktop fills the AI workspace |
| `docs/access.md` | How the user decides what apps and agents may do, and how an app by another developer asks for access |
| `docs/ai-settings-contract.md` | How Etesian Settings can provide the AI services |
| `docs/search-phone-contract.md` | How agents search the rest of the phone through Etesian Glance |
| `ai/` | The agents: ordinary source, with its unit tests (`./gradlew :ai:testDebugUnitTest`) |
| `chat/` | The phone's own chat accounts (XMPP), with their unit tests (`./gradlew :chat:testDebugUnitTest`). `src/xmpp` holds what needs the XMPP and OMEMO libraries; the ROM builds `src/none` in its place |
| `tools/prosody.sh` | Tests the chat accounts against a real XMPP server in Docker, on this computer only |
| `app/`, `chips/`, `photoviewer/`, `vcard/`, `companion-client/` | The build of each part. The sources are in `work/` |

## Changing the app

Run `tools/fetch.sh`, change the files in `work/<source>`, and save the change as a patch:
`tools/regen.sh <source> <number>-<name>.patch` writes that patch as the difference between the patches before it and
`work/<source>` without the patches after it. A new file name makes a new patch. `tools/fetch.sh` puts `work/` back to
upstream plus the patches each time it runs: a change that is not in a patch is lost.

The parts of Etesian's code that need no Android have unit tests in `app/src/test`: `./gradlew :app:testDebugUnitTest`.

To move to a newer upstream, change the commit in `upstream.lock` and run `tools/fetch.sh`. It stops at the first
patch that no longer applies.

## Commits

[Conventional Commits](https://www.conventionalcommits.org), checked by a git hook after `npm install` and by CI.
`feat` and `fix` commits make a release.

## Licence

AGPL-3.0-only with additional terms for the build and scripts; the patches are under the licence of the code they
change (Apache-2.0). See `LICENSE`, `ADDITIONAL-TERMS.md`, `NOTICE` and `TRADEMARKS.md`.
