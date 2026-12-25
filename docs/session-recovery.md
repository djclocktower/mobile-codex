# Session recovery

Only an absent `sessions.json` starts an empty store. An existing unreadable or
invalid file locks session writes, including runtime shutdown and message sends.
The state then carries `recovery: {copy, chats}`: the SHA-256 of the last good
copy (empty when there is none) and how many chats it holds. The screen shows one
notice across the chat area with one button.

`sessions.json.last-good` contains a validated snapshot and its SHA-256. It is a
recovery candidate, never an automatic fallback: an older snapshot can contain
conversations deleted after it was saved. A valid current file always wins,
including a deliberately empty array.

The button calls `sessions.recover` with that `copy`. The engine refuses while an
agent works, when nothing is damaged, or when the copy is no longer the one that
was shown. It checks the copy again, keeps the damaged file as
`sessions.json.recovery-<id>`, replaces the list atomically and saves again from
then on. Without a good copy the same button moves the damaged file aside and
starts an empty list. Keep the app's private storage intact when obtaining
support; deleting app data removes recovery files and account data.

Saving stages and syncs bytes in the same directory before atomic replacement.
The verified current is backed up before replacement; the successful new current
then refreshes the candidate. If that final refresh fails, current and the older
candidate remain available. A changed or corrupt current cannot overwrite a good
candidate.
