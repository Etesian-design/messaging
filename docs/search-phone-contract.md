# Searching the phone for agents

The agents in Etesian Messaging can search the user's messages and their own conversations by themselves. With Etesian Glance
installed they can also search what Glance finds: apps, shortcuts, contacts, notifications, settings, files, news.
Glance offers that through a content provider; Messaging only asks. Glance gives no more than its own search shows the
user: each section only while it is switched on in Glance's settings and allowed. Without Glance, the model is not
offered the `search_phone` tool at all.

Messaging's side is `ai/` (`GlancePhoneSearch.kt`); Glance's is `search/PhoneSearch.kt` in its repository.

## Who may use it

Apps holding `com.bompotis.etesian.glance.permission.SEARCH_PHONE`, which Glance defines with protection level
`signature`: apps signed with the key Glance is signed with.

## The provider

Authority `com.bompotis.etesian.glance.search.phone`.

- Call `available`: returns the boolean `available`. Messaging offers the tool only when this is true.
- Query `content://com.bompotis.etesian.glance.search.phone/search?q=<text>&kinds=<a,b>&limit=<n>`. `kinds` narrows
  the search to some of `apps`, `shortcuts`, `contacts`, `notifications`, `settings`, `files`, `news`; empty searches
  all of them. Glance does not answer for `messages` and `chats` (Messaging has both itself): those names, and unknown
  ones, are ignored, and a search for only them gives no rows. `limit` is 1 to 50, 20 when left out. Rows, best first:

  | Column | |
  |---|---|
  | `ref` | A name for the result that `open_result` understands. It says nothing by itself and is valid at least until the next search |
  | `kind` | One of the kinds above |
  | `title` | The first line |
  | `detail` | The second line; may be empty |
  | `time` | When it is from (ms); 0 when it has no time |

- Call `open_result` with a row's `ref` as the argument: returns the boolean `opened` (false: Glance no longer knows
  the ref; search again) and, when true, `open`: the intent URI of Glance's opener for that result
  (action `com.bompotis.etesian.glance.OPEN_PHONE_RESULT`, extra `ref`). The asking app starts it with the package set
  to Glance's: Android lets only the app in front start a screen, and that is the app the user is in. Glance then
  opens the result as its own search does. Starting the opener needs the permission above.

The model never sees a `ref`: Messaging numbers the results it shows the model, and opening one asks the user first.
