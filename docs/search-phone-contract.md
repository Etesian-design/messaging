# Searching the phone for the assistant

The assistant in Etesian Messaging can search the user's messages by itself. With Etesian Glance installed it can also
search what Glance finds: apps, contacts, notifications, settings, files, news. Glance offers that through a content
provider; Messaging only asks. Without Glance, the model is not offered the `search_phone` tool at all.

Messaging's side is `ai/` (`GlancePhoneSearch.kt`).

## Who may use it

Apps holding `com.bompotis.etesian.glance.permission.SEARCH_PHONE`, which Glance defines with protection level
`signature`: apps signed with the key Glance is signed with.

## The provider

Authority `com.bompotis.etesian.glance.search.phone`.

- Call `available`: returns the boolean `available`. Messaging offers the tool only when this is true.
- Query `content://com.bompotis.etesian.glance.search.phone/search?q=<text>&kinds=<a,b>&limit=<n>`. `kinds` narrows
  the search to some of `apps`, `shortcuts`, `contacts`, `messages`, `notifications`, `settings`, `files`, `news`,
  `chats`; empty searches all. Rows, best first:

  | Column | |
  |---|---|
  | `ref` | A name for the result that `open_result` understands. It says nothing by itself and is valid until the next search |
  | `kind` | One of the kinds above |
  | `title` | The first line |
  | `detail` | The second line; may be empty |
  | `time` | When it is from (ms); 0 when it has no time |

- Call `open_result` with a row's `ref` as the argument: Glance opens that result, and returns the boolean `opened`.

The model never sees a `ref`: Messaging numbers the results it shows the model, and opening one asks the user first.
