# Account sync

Sync keeps a signed-in person's library, categories and chapter read state the same
on every device. This page covers the shared engine in `reading-core` and its SQL
store. Nothing in the apps calls them yet. Wiring the store into the app databases
(#504), the service client (#505) and sign-in are later slices of #442.

## Parts

```mermaid
flowchart LR
    App[Local change] --> Queue[SyncTransaction.queue]
    Queue --> Store[(SyncStore: SQLite)]
    Engine[SyncEngine.sync] --> Store
    Engine --> Remote[SyncRemote]
    Remote --> Service[Sync service]
```

| Part | Role |
| --- | --- |
| `SyncIds` | Novel and chapter ids derived from the source id and URLs, so two devices that add the same novel offline arrive at one record. The service derives them again and refuses a mismatch. Category and device ids are random. |
| `Hlc` | The stamp on every edit. The newest stamp wins: time, then counter, then device id. |
| `SyncEdit`, `SyncRecord` | An edit is "set this value". A record is what the service holds after it merged every edit. |
| `SyncStore` | Storage. It reads and writes inside transactions the engine composes, and decides nothing. |
| `SqlSyncStore` | The `SyncStore` both apps will use, in the SQLite tables of `SyncSchema`. A platform will give it a `SyncSqlDatabase`: Room on Android, JDBC on desktop. |
| `SyncRemote` | The service: register, push, pull. It retries nothing. |
| `SyncEngine` | The queue, the cursor and the push/pull loop. |

## Rules

- **The service decides.** A device stores each record as the service returned it.
  Devices never merge with each other, and they converge because every device takes
  the same answer.
- **A local change and its queued edit are saved together.** An adapter calls
  `SyncTransaction.queue` in the transaction that writes the local tables. It queues
  nothing until sync is set up on the device.
- **A push is fixed before it is sent.** Its edits get one client token, saved with
  them. If the answer is lost, the same token and edits go again and the service
  returns its first answer.
- **No pull runs while a push is unanswered,** so a repeated answer is never older
  than the service state the device has stored. An edit queued while the push was
  unanswered is not in that answer: the record shows the service's value until that
  edit goes in the next push, before the pull. An edit queued later, during the last
  pull of a sync, waits for the next sync.
- **A new stamp is above every change the device has seen,** even when its clock is
  behind another device's.
- **A stamp from a wrong clock is replaced.** The service refuses a stamp more than
  two minutes ahead of its own time. The engine then gives each such edit a new
  stamp, in queue order, one step above the later of two values: the stamp of the
  edit before it, and a bound saved when the edit was queued. The bound is the newer
  of the latest service time the device knew and the newest change it had seen, so
  the edit stays above every change it was made on top of. If the service still
  refuses the stamp after two tries, the edit is set aside.
- **One library choice per novel in a push.** The service compares the revision a
  choice was based on, so that a removal beats an add made without seeing it. A
  later choice for the same novel is sent after the earlier one was answered, based
  on the revision that answer gave.
- **An expired cursor means a full pull.** The service drops old deletions. A device
  that was away for longer pulls every record again, and removes each confirmed
  record the pull did not return. "Full pull under way" is saved with the cursor, so
  a restart continues it.
- **A refused edit is set aside.** It stays queued, does not block later edits, and
  is sent again only after `SyncEngine.retryRejected`. A refused library choice is
  dropped once the service accepts a later choice for the same novel.
- **A push the service cannot read is taken apart.** Its edits go one at a time,
  and after them the pushes that follow, until the service reads one. That shows
  the service can read, so the edits it refused alone are at fault and are set
  aside. If the queue runs out or 40 edits have gone alone, and the service has
  read none, nothing shows the fault is in the edits: none is set aside, the pull
  still runs, and the sync fails. What the service answers during the search is
  stored as always. Only setting edits aside waits for the search to end. A push
  that follows is one edit, with one exception: a push still waiting for its
  answer goes whole, as it was first sent. If the service refuses that push too,
  its edits go one at a time as well.

## Storage

`SqlSyncStore` keeps sync in tables of its own and does not touch the app's tables.

| Table | Holds |
| --- | --- |
| `sync_state` | One row: account, device id, cursor, "full pull under way", generation, and the stamps and times new edits are stamped from. |
| `sync_outbox` | The queue. One row for each edit: its position, its record, the edit as text, its stamp, the bound it can be re-stamped from (`notBefore`), the token of its push, and the reason if the service refused it. A position is never used twice. |
| `sync_novels`, `sync_categories`, `sync_chapter_states` | Each record as the service returned it, with the generation it was confirmed under. |

A queued edit and a stamp are stored as text. The text of an edit carries a format
number, and a version that does not know the number refuses to read it. The SQL
stays within SQLite 3.18, the oldest version the Android app runs on.

A platform runs `SyncSchema.statements` in the migration that adds sync, and when it
creates a new database. The statements create what is missing and change nothing
that exists.

## Not here yet

- Wiring `SqlSyncStore` into the Android and desktop databases: the migration, and
  keeping the app's own tables in step with the stored records (#504).
- The `SyncRemote` over the generated service client.
- A way past 40 unreadable edits in a row. The search above stops there, so that
  a service that reads nothing costs a device about 40 requests a sync and not
  its whole queue. Until the service reads one of them, the edits behind such a run
  wait. To be settled with the service client (#505).
- Sign-in, account switching and the first upload of an existing library.
- Reading positions and installed sources. The engine passes over records of a kind
  it does not keep.
