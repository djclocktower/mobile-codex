# Where chats are stored, and how damaged ones come back

`core/ChatStore` keeps them in `files/chats`:

| File | Holds |
|---|---|
| `chat-<id>.json` | One chat. |
| `chat-<id>.last-good` | The version it replaced. |
| `index.json` | What the list shows of each chat, and which checkpoints, runs, queued messages and files it has. |

Only the open chat and those with an agent at work are in memory. The others are
read when they are needed. `Engine.persist` writes just the chats that changed:
the new version is written beside the old one and synced, the old one becomes
`last-good`, and the new one takes its place in one step.

The index is only a shortcut. It notes the size and time of every chat file, and
whatever does not fit the files is read again at the next start. So it may be
missing, old or damaged.

## A damaged chat

It leaves the list, and everything else goes on. The state then carries
`recovery: {reason: 'chats', copy, chats, damaged}`: the titles, how many of them
have a good copy, and a checksum of what is offered. The button in the notice
calls `sessions.recover` with that `copy`, which is refused when the offer is no
longer the same. The damaged file is kept as `chat-<id>.damaged-<uuid>`. A chat
without a good copy goes from the list. Nothing is ever brought back unasked,
because the user would not know that something is missing.

## From earlier versions

They had one file for everything, `sessions.json`. The first start takes the chats
over one by one into `chats.new`, which becomes `chats` in one step, so being
ended half-way only means to begin again. `sessions.json` is only read and stays
as a backup. An earlier version that is started afterwards goes on with that file
and does not touch `chats`; what it writes is not taken over again.

If `sessions.json` cannot be read, nothing can be saved until the user decides
(`reason: 'list'`): its own copy `sessions.json.last-good`, whose SHA-256 is
checked, or an empty list. With too little space (`reason: 'space'`) the button
tries again.
