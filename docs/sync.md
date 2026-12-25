# Account sync

Sync keeps a signed-in person's library, categories and chapter read state the same
on every device, and records how far they read. This page covers the shared engine in `reading-core`, its SQL
store, how it reaches the service, and how the Android app's database and HTTP client
carry it. Every build syncs for the account signed in under Settings > Account & sync
(see [Sign-in](#sign-in)). A debug build can also sync with a service on the
developer's computer; see [Local sync from a debug build](#local-sync-from-a-debug-build).

## Parts

```mermaid
flowchart LR
    App[Local change] --> Queue[SyncTransaction.queue]
    Queue --> Store[(SyncStore: SQLite)]
    Engine[SyncEngine.sync] --> Store
    Engine --> Remote[SyncRemote]
    Remote --> Transport[SyncTransport]
    Transport --> Service[Sync service]
```

| Part | Role |
| --- | --- |
| `SyncIds` | Novel and chapter ids derived from the source id and URLs (including canonical EPUB SHA-256 novel URLs and normalized TOC `href`s), so two devices that add the same novel offline arrive at one record. The service derives them again and refuses a mismatch. Category and device ids are random. |
| `Hlc`, `SyncClock` | The stamp on every edit and the injectable wall + monotonic clock (`(S, W, M)` anchor). The newest stamp wins: time, then counter, then device id. |
| `SyncEdit`, `SyncRecord` | An edit is "set this value". A record is what the service holds after it merged every edit. |
| `SyncStore` | Storage. It reads and writes inside transactions the engine composes, clears all sync tables atomically on reset (`clear()`), and supports chunked initial seeding (`seedInChunks` / `queueChunked`). |
| `SqlSyncStore` | The `SyncStore` both apps will use, in the SQLite tables of `SyncSchema`. A platform will give it a `SyncSqlDatabase`: Room on Android, JDBC on desktop. |
| `SyncMirror` | A platform's hook into `SqlSyncStore`: it queues the app's changes when a transaction starts, and writes each stored record to the app's own tables. |
| `SyncRecords` | Reads the stored records, for a mirror. |
| `SyncSession`, `SyncSessionProvider` | Immutable session metadata (`accountId`, `endpoint`, `email`, `displayName`) and Cognito **ID token** accessor with `forceRefresh: Boolean`. |
| `SyncRemote` | The service as the engine uses it: register, push, pull. |
| `HttpSyncRemote` | The `SyncRemote` both apps use: the service's HTTP API, with optional 1-shot forced token refresh when backed by a `SyncSession`. |
| `AccountRemote`, `HttpAccountRemote` | Account summary, registered device list/delete, and account deletion over `SyncTransport`, sharing endpoint validation, headers, 1-shot refresh, and error mapping with `HttpSyncRemote`. |
| `AccountExport`, `exportAccount` | Shared deterministic v1 client-side JSON export paginating `SyncRemote.pull`. |
| `SyncTransport` | Carries one HTTP request and returns status, body, and optional response headers. A platform gives `HttpSyncRemote` and `HttpAccountRemote` the HTTP client it already has. |
| `SyncLimits` | The longest text, the longest address and the chapter numbers the service takes. A mirror fits what it reads to them. |
| `SyncEngine` | The queue, the cursor, the dual-clock anchor, and the push/pull loop. |
| `HiddenPin`, `HiddenLock` | The hidden-categories PIN's PBKDF2 hash, and the account's one lock: see [The hidden-categories lock](#the-hidden-categories-lock). |

## Rules

- **The service decides.** A device stores each record as the service returned it.
  Devices never merge with each other, and they converge because every device takes
  the same answer.
- **A local change is saved with what will send it.** An adapter calls
  `SyncTransaction.queue` in the transaction that writes the local tables, or it
  notes the change in that transaction and queues the edit from a `SyncMirror` when
  the next sync transaction starts. Android does the second. Nothing is queued until
  sync is set up on the device.
- **An edit carries the time of the change,** not the time it was sent. A first
  read is never later than its edit's stamp: the service refuses one that is, so a
  first read from a clock that ran ahead is brought down to the stamp.
- **A push is fixed before it is sent.** Its edits get one client token, saved with
  them. If the answer is lost, the same token and edits go again and the service
  returns its first answer.
- **A place waits for a pull.** When a reading place or a resume waits to be sent, the
  sync pulls first, pushes, and pulls again if it pushed: the store sees the place this
  device's own is about to replace (see [Reading places](#reading-places)). The first
  pull of all records is not moved ahead of the queue.
- **A push the service has no room for gets smaller.** The wait it names is the time until
  *that* push fits, up to 58 minutes for 40 edits and at most 144 seconds for one. So after
  such a refusal one edit goes at once, and each push that is taken doubles the next, up to
  40. Until then the reading places and resumes that wait go first, the newest before the
  others, except one whose novel has an earlier edit in the queue. When the single edit has
  to wait as long as the full push, the limit is one of pushes and the size stays. Only a
  push that was answered is made smaller: an unanswered one goes again whole, wherever its
  edits are in the queue (`SyncTransaction.unanswered`). One that holds a place goes before
  anything else also after a restart, when nobody remembers that there was little room.
- **No pull runs while a push is unanswered,** so a repeated answer is never older
  than the service state the device has stored. There are two exceptions: a sync in which the
  hidden-categories lock was turned away at a rate limit, and one in which that happened to an edit
  queued before the push that waits, after a search was cut off.
  So an answer never replaces a newer record, and one that comes in the middle of a pull of all
  records is stored as from before that pull (`keepAnswer`). `sync` settles that push first, and
  `fetch`, which only pulls, does nothing and answers null. A push the service turned
  away at a rate limit (`SyncRemoteException.throttled`) is answered: nothing of it was
  applied, the pull still runs, and its edits go again as a new push. An edit queued while the push was
  unanswered is not in that answer: the record shows the service's value until that
  edit goes in the next push, before the pull. An edit queued later, during the last
  pull of a sync, waits for the next sync.
- **Dual-clock anchor `(S, W, M)` and clock rules.**
  1. Each server response persists `S` (`serverTime`) and `W` (`wallAtServerTime`) in `sync_state`, and keeps the paired monotonic reading `M` (`MonotonicAnchor`) via `SyncClock`. Android's is `SystemClock.elapsedRealtime` with `BOOT_COUNT` for its generation: it counts across processes, so the app keeps `M` and gives it to its next engine (`initialAnchor`). Desktop's is `System.nanoTime`, which means nothing in another JVM, so there `M` stays in memory. While `M` is valid for the persisted `(S, W)` and generation, new edits stamp from `max(S + (wallNow - W), S + (monotonicNow - M))`.
  2. Across reboots, and on desktop process restarts (`M` absent or of another `(S, W)`, generation changed, or monotonic reading moved backward), a stale `M` is never reused: edits stamp from `S + (wallNow - W)` until the next server response establishes a fresh anchor.
  3. **Accepted-stamp-only floor:** `SyncState.floor` rises only from server-accepted stamps (`ListChanges` records and `applied`, `alreadyApplied`, or `superseded` push results) — never from the device's own unaccepted or rejected edits.
  4. **Stamp and immutable `notBefore`:** A new edit is stamped with `max(clockDerived, floor + 1, lastQueued + 1)` and persists `notBefore = max(S, floor)` in `sync_outbox`. Later responses update the anchor `(S, W, M)` without ever overwriting `notBefore` on already-queued edits.
  5. **`clock_ahead` re-stamping:** When the service refuses a stamp more than two minutes ahead of its `serverTime`, the engine re-stamps in outbox order every queued edit more than two minutes past that `serverTime` (both in the rejected batch and queued behind it) to `max(edit.notBefore, finalStampOfPreviousQueuedEdit) + 1 counter` — never using the current anchor. If the service still refuses the stamp after two tries, the edit is set aside.
- **One library choice per novel in a push.** The service compares the revision a
  choice was based on, so that a removal beats an add made without seeing it. A
  later choice for the same novel is sent after the earlier one was answered, based
  on the revision that answer gave.
- **An expired cursor means a full pull.** The service drops old deletions. A device
  that was away for longer pulls every record again, and removes each confirmed
  record the pull did not return. "Full pull under way" is saved with the first page and
  its cursor, so a restart continues it.
- **An old answer does not undo a pull.** A push whose answer was lost is repeated, and
  answered as it was the first time. A pull can have gone past that answer: it still runs
  when the service takes nothing at its limit. A stored record with a higher `seq` than the
  answer stays, and so does the deletion of one the cursor is past.
- **A refused edit is set aside.** It stays queued, does not block later edits, and
  is sent again only after `SyncEngine.retryRejected`. A refused library choice is
  dropped once the service accepts a later choice for the same novel.
- **An edit the service names as unreadable is set aside at once.** The service
  refuses the whole push and says which of its edits are at fault. Those are set
  aside, and the rest go again as a new push.
- **A push the service cannot read, with no edit named, is taken apart.** Each of
  its edits goes alone. If the service reads none of them, the edits that follow go
  alone too, until it reads one: it accepts an edit, or it names the edits at
  fault in a push. Once it has read one and every edit of the refused push has
  gone alone, the search is over. The service can read, so the edits it refused
  alone and did not name are at fault and are set aside. If the queue runs out or
  40 edits have gone alone, and the service has read none, nothing shows the fault
  is in the edits: none is set aside, the pull still runs, and the sync fails.
  What the service answers during the search is stored as always, and an edit it
  names is set aside at once. Only the edits refused alone with no name wait for
  the search to end. A push that follows is one edit, with one exception: a push
  still waiting for its answer goes whole, as it was first sent. If the service
  refuses that push too and names no edit, its edits go one at a time as well.

## Chapter labels and where to resume

A chapter's **label** is its title and its number, as the source gives them, so that a
device or a web page without the source can still name the chapter. Both parts are
optional, and were added to the API without a new version: an older service or app
passes them over.

| Field | Sent as | Left out |
| --- | --- | --- |
| `chapterTitle` | Trimmed text of 1 to 500 characters; a longer one is cut between code points | When blank |
| `chapterNumber` | A JSON number from 0 to 1,000,000,000. A fraction (12.5) stays | When absent, below 0, above the limit, or not finite |

The app keeps `-1` for "no number". It is **never sent**: one value out of range makes
the service refuse the whole push. `SyncLimits.chapterTitle` and `chapterNumber` apply
these rules, and both the queue's text and the request are built through them.

`PutChapterState` sets the read flag, first read, progress and label of a chapter. The
label is one group with one stamp: the newest label wins whole, so a title with no
number clears an older number. An edit with neither leaves the label alone, and an edit
may hold nothing but a label.

`PutResume` sets the chapter to resume a novel at: one `SyncRecord.Resume` for each
novel. Here the label is part of the value, so a newer resume without one clears it.

## Reading places

### What a place means

**The text at the top of the page, measured in the chapter's text.** It opens with that
same text at the top, on a screen of any size. `TextPlaces` in `reading-core` does the
arithmetic for every app; an app only finds its top line and scrolls to it.

- **Counting.** Letters count: every UTF-16 unit that is not white space
  (`Char.isWhitespace()`; a no-break space is white space, U+200B is a letter). An image
  counts 500, separators and the chapter's title nothing.
- **Place** = what comes before the first whole line below the top edge, and below
  anything that always covers the page, divided by the total. An image that reaches over
  the edge counts by the share of its height above it. Always below 1.
- **1 is a finished chapter**, and nothing else is: the end of the text came on screen by
  a move of the reader, read-aloud spoke the last sentence, the reader went on to the next
  chapter, or left one that was wholly on the screen for at least 3 s.
- **Opening** puts the line that holds the letter at the top: never later than the text
  that was there, at most a line earlier.
- **Opening writes nothing**, and neither does another font size, a turned screen, or a
  bar that comes and goes. Only a move of the reader or read-aloud does.
- **Going to an offered place** stores that place, also when the page ends before it is at
  the top. The end that shows then was not read.
- **Only the number travels**, never a paragraph's: two apps may split a chapter
  differently.

Chapter: 100 letters, 300 letters, an image, a separator, 100 letters; 1000 in all.

| At the top | Place |
| --- | --- |
| The title, or the first line | 0 |
| The line 50 letters into the second paragraph | 0.15 |
| The image, and half of it scrolled past | 0.4, 0.65 |
| The separator | 0.9 |
| 40 letters into the last paragraph | 0.94 |

The rest of the examples are `TextPlacesTest`, and with lines on a page `ReaderPageTest`.

On Android `ReaderPage` reads the page. The reader's own position (`readAnchorItemIndex`,
`reading_checkpoints`) still chooses the paragraph on this device, which also works when
the text changed, and the place the line in it. Without one, the place chooses both: that
is a place from another device, or from read-aloud, which empties the position. Marking a
chapter as read by itself looks at the bottom of the screen, as before, and not at the
place. Shown percentages are the place rounded down.

Versions before this wrote another number under the same name: Android the share of
paragraphs down to the *bottom* of the screen, Desktop the scrolled share of the window's
own pixels. Their places open up to a screen too far, until both devices are updated.

### Which place counts

**The newest place wins, and a clearly further one is never dropped silently.** The
service keeps the newest place in a chapter, so that going back to re-read works.
`PlaceRule` in `reading-core` is the other half, the same for every app: which place a
device keeps to offer (`arrived`), when it forgets it (`moved`), and what a chapter that
is being opened does with a place that arrives (`opensAt`, `openWait`). "Clearly further"
is at least 5 percentage points in the same chapter, not marked read.
`ContinueRule` chooses the chapter Continue names (`select`) and where to jump when the
open chapter was finished on another device (`afterFinishedElsewhere`). `ResumeRule`
resolves diverging resumes made while two devices read apart so Continue never rolls back
to an already-finished chapter without blocking intentional rereads. All three are pure:
they store, wait for and send nothing.

| Case | What happens |
| --- | --- |
| The second device opens the chapter before its fetch ended | It waits up to 1.5 s and opens at the newer place, and says so. If the answer comes later the page stays, and a clearly further place is offered. |
| Both devices have the chapter open | Neither page moves by itself. The last one to move sets the place. The device behind gets the offer once. |
| One was offline | It fetches before it sends. The later place wins; a clearly further one that loses, or was not taken, is kept and offered. When an offline device opened an earlier chapter without knowing the other device had finished it and read further on, `ResumeRule.resolve` (run in `SyncMirror.pulled` before pushing) drops the stale waiting resume (Case 1) or re-stamps the further resume once (Case 2) so both devices converge on the further chapter while keeping local reading history intact. |
| Someone goes back to re-read | The lower place wins everywhere. That device offers nothing. Another one offers at most once, and not at all when the same device had set both places. A chapter already known as read when opened (`PutResume.knownRead`) keeps newest-wins so rereading works. |
| The chapter is finished on another device | It is read here too, and a kept place in it is forgotten. If it is open here and unfinished, the reader offers to move on once: looking up fresh chapters and the newest resume at the tap (`ContinueRule.afterFinishedElsewhere`), going to the newest unread resume after this chapter (at its place), else the next unread unlocked chapter, else the plain next chapter. The button says "Next chapter" only when jumping to the immediately following chapter, and "Continue" otherwise, without setting a resume on skipped chapters. It never jumps to the end of the open chapter. |
| The app closes, or is offline, before an answer | This device's place is sent as always. The offer comes back when the chapter is next opened, for 30 days. |
| Marked unread | Only the mark changes. A stored place of 1 (finished) counts as 0 (`effectivePlace`) for opening, Continue, read-aloud and shown percentages; any place below 1 stays. Opening an unread-finished chapter and leaving immediately without moving leaves it unread and sends nothing. While a chapter is still unread, reaching the end stores `TextPlaces.UNFINISHED_END` (`0.9999`, via `storedPlace`) until the read mark lands so stopping at the bottom without marking read never resets to 0 on pause or reopen. Local saved anchors do not bring the end back, and no stale "finished" or 100% further place is offered. |
| Chapter fails to load or is empty | Reading history and resumes are written only once text or an image of the chapter is shown (or read-aloud starts speaking it), never on error, browser check, empty chapter, loading screen, or download. Reloading after "Try again" counts once content is shown. |
| Incognito | Nothing is sent, moves the page, is kept or is offered. |

An offer goes away when the reader answers it, reads up to its place or to the end, or
marks the chapter read. Going there is an ordinary move, saved and sent as one.

**On Android** two tables hold what `sync_*` cannot. They belong to this device: they are
never sent, not in the app's own backup, and emptied on sign-out.

| Table | A row |
| --- | --- |
| `kept_places` | The further place of a chapter (`fraction`), or that it was finished elsewhere (`fraction` null), and since when. The mirror writes it in the transaction of the record that arrives; a trigger removes it when the reader gets there. |
| `read_requests` | What someone asked for with "mark read" or "mark unread" on this device, and when, for a chapter that already looked that way. Without it, chapters another device had read, which this one had not heard of yet, came back as read after "Mark all as unread". When an older mark arrives that says the opposite, the mirror answers it with an edit and forgets the request. It also forgets one from a time that has not come yet, made while the clock was wrong. |

A restore wins over every request made before it. On the website it gives the records it
writes its own, later time. When the service puts the whole account back, the records keep
their old times and the cursor gets a new epoch: `SyncMirror.accountReset` then forgets the
requests, before the first record is stored. A cursor that is only too old keeps them.

"Continue" records the chapter it opens, which other devices then follow, only once the
chapter's text or image is shown (`ReaderContent.hasShownContent`) and the account was asked
(`ContinuedOpening`). If a newer chapter was opened elsewhere, that one stays the last until
the reader dismisses the offer or reads on in this chapter with the offer in sight. Closed
before the answer, the chapter counts when it was shown and they had moved in it. Offline,
and for a chapter picked from the list, it is recorded once its content is shown; for
read-aloud, once speech starts.

The reader asks for the newest places when a chapter opens (`SyncRunner.latest`), tells
the mirror a chapter is open only once its page shows, and shows an offer at the bottom,
above its bar (`ReaderOffers.kt`). The page makes room for it, so no text is covered.

`PlaceRuleTest`, `ReadingPlacesTest` and `ReaderOffersTest` hold every row of the table.

### What is read in incognito

Nothing of it is sent, also not after incognito ends: not the places, not the marks. A
mark stays on the device it was made on. In `read_requests` such a row has `onlyHere`
set, with no time and nothing about where it came from. With 2 instead of 1 the time of the
chapter's first read belongs to it, and stays here too. Triggers that work with nobody
signed in write it (`LibraryMirror.watchPrivately`).

- The mirror leaves the mark out of what it compares and sends: after incognito, in the
  first sync of an account, and when the queue is made again. It follows the chapter to
  another address, and to another source when the novel is moved there.
- News of the chapter from another device keeps the mark here, and does not send it.
- Marking the chapter outside incognito, or reading it to its end again, sends it with
  the time of that, also as its first read, and removes the row. So does a mark back to what it was before, and
  the chapter being removed. The 30 days do not apply.
- Signing out keeps these rows and no other.
- A backup says which marks and places are private (`privateMark`, `privatePlace` of
  `BackupChapter`), and restoring writes those as if in incognito. A version without the two
  fields ignores them and restores ordinary ones.
- One row, in `sync_incognito`, says whether what is written now is private, and only
  `IncognitoWrites` sets it: as the first statement of every transaction, to what the switch says
  then. So the switch counts from the next write on, however busy the database is, and after a
  start incognito is off, also for a process that ended with it on. What was on its way to the
  database in the moment incognito is switched off counts as written after it.
- What is private is read in the transaction that reads the marks themselves. A backup says it, and
  a restore follows the backup, whatever the switch says meanwhile (`SyncIncognito.marking`).

`PrivateMarksTest`, `SyncIncognitoTest`, `BackupRestoreMergeTest` and `ReadingStateTest` cover these.

## The hidden-categories lock

The PIN that locks hidden categories is one value for the account: `HiddenLock`,
`{ enabled, pin? }`, with `pin` there exactly when `enabled` is. The newest stamp wins it
whole. Which categories are hidden is synced with each category, as before. Whether a
device is unlocked, and whether it unlocks with biometrics, never leave the device.

**The PIN.** 4 to 8 ASCII digits, never stored or sent. `HiddenPin` derives what checks
it, the same on every platform: PBKDF2-HMAC-SHA256 over the UTF-8 of
`"grimoire-hidden-pin:v1:" + pin`, a random salt of 16 bytes, a key of 32 bytes, and
310,000 iterations for a new hash. A stored hash is checked with its own count (100,000
to 1,000,000), in constant time. `salt` (22 characters) and `verifier` (43) are base64url
without padding. `HiddenPinTest` holds the vector every platform checks: PIN `2468`, salt
`AAECAwQFBgcICQoLDA0ODw`, 310,000 iterations, verifier
`PWr8NDWg72tfA6E2UezL_2M2K2tHBpG-5K5iGYNJb5M`.

**On the wire.** A push may carry `hiddenLock: { hlc, enabled, pin? }`, with
`mutations: []` when it carries nothing else; the answer then has `results: []` and a
`hiddenLock` union: `applied`, `alreadyApplied` or `superseded`, each `{ record }`, or
`rejected` (`{ reason: "clock_ahead", serverTime }`). A record is
`{ enabled, pin?, seq, hlc }`. A pull carries `hiddenLock` when the record's `seq` is past
the cursor, so a page may have no changes and still move the cursor. A lock the service
cannot take (on with no PIN, off with one, a PIN out of bounds) refuses the whole push,
so `queueHiddenLock` and the request builder refuse it first. A record whose PIN uses an
algorithm this version does not know is passed over.

**In the engine.** A device holds at most one pending lock (`sync_hidden_lock_outbox`): a
newer one takes its place. It goes first in a sync, in a push of its own, with its token
saved before it goes, as for edits. The answer is stored (`sync_hidden_lock`) whichever
stamp won, and the pending lock leaves unless the device set another meanwhile.
`clock_ahead` re-stamps it from its `notBefore`, at most twice; any other refusal sets it
aside until `retryRejected`. A pull takes the record on any page when its stamp is newer
than the one stored. `SyncMirror.hiddenLockStored` hears of each stored record, and
`hiddenLockView` reads the record, the pending lock and whether the first full pull has
ended.

**On Android.** `HiddenCategoriesAuthManager` keeps the PIN's hash in preferences and
reconciles it with `hiddenLockView` after every sync and every change here:

- Another device's lock, newer than the one the PIN here last agreed with, is taken,
  unless this device's own lock is still on its way. A different one locks an unlocked
  session.
- A PIN set or removed here is queued at once, before it is saved here, stamped above
  any lock sync holds: a lock another device set earlier cannot replace it. Should the
  save here not land, the pending lock (or this device's own lock, once answered) is
  written here. Should queueing fail, the change is marked unsent and queued by the next
  reconcile before anything sync holds is taken.
- Otherwise a PIN here that differs from sync's is this device's change and is queued,
  with a sync at once. With no lock in sync, a PIN is sent only after the first full pull
  ends without one: a first sign-in takes the account's lock over the device's. A device
  without a PIN sends nothing; `enabled: false` goes only when someone removes a PIN.
- Removing the PIN keeps hidden categories hidden. A new PIN shows them again.
- A PIN from before (SHA-256) is checked as before, re-hashed with PBKDF2 at its next
  unlock and sent. A lock that sync brings first replaces it.
- Signing out clears the store's lock with the rest; which lock the PIN agreed with is
  kept per account, so the next account starts from its own.

There is no lockout or cooldown after wrong PINs.

## Storage

`SqlSyncStore` keeps sync in tables of its own and does not touch the app's tables.

| Table | Holds |
| --- | --- |
| `sync_state` | One row: account, device id, cursor, "full pull under way", generation, and the stamps and times new edits are stamped from. |
| `sync_outbox` | The queue. One row for each edit: its position, its record, the edit as text, its stamp, the bound it can be re-stamped from (`notBefore`), the token of its push, and the reason if the service refused it. A position is never used twice. |
| `sync_novels`, `sync_categories`, `sync_chapter_states`, `sync_resumes` | Each record as the service returned it, with the generation it was confirmed under. |
| `sync_hidden_lock`, `sync_hidden_lock_outbox` | One row each: the account's hidden-categories lock as the service returned it, and this device's pending lock with its token, `notBefore` and refusal. |

A queued edit and a stamp are stored as text. The text of an edit carries a format
number, and a version that does not know the number refuses to read it. The SQL
stays within SQLite 3.18, the oldest version the Android app runs on.

A platform runs `SyncSchema.statements` in the migration that adds sync, and when it
creates a new database. The statements create what is missing and change nothing
that exists. A database that has sync from an older version runs `SyncSchema.upgrade`
in its migration. It creates `sync_resumes` and the lock's tables, adds the label
columns to `sync_chapter_states` and the file columns to `sync_novels`, and keeps
every row and queued edit. The engine passed
over the resumes, labels, lock and files it pulled before, so the store then pulls every record
again (a full pull, as after an expired cursor). It may run again.

On a complete account reset, `SyncStore.clear()` deletes all eight `SyncSchema`
tables (`sync_state`, `sync_outbox`, `sync_novels`, `sync_categories`,
`sync_chapter_states`, `sync_resumes`, `sync_hidden_lock`, `sync_hidden_lock_outbox`) atomically in one transaction without invoking `SyncMirror`
hooks. For initial seeding of large libraries, `SyncStore.queueChunked` /
`SyncStore.seedInChunks` and `SqlSyncStore.seedInChunks` split seeding across bounded
transactions (default 200 edits per chunk) so SQLite write locks stay short.

## Canonical EPUB IDs and TOC `href` normalization

Local EPUB books derive deterministic sync identities from their SHA-256 content
digest and container-relative chapter `href`s so Android and Desktop arrive at the
same `nvl_` and `chp_` records without server coordination:

- `SyncIds.epubNovelUrl(sha256Hex)` validates exactly 64 hexadecimal characters and
  returns `"epub:sha256:<64 lowercase hex>"`.
- `SyncIds.normalizeEpubChapterHref(opfPath, rawHref)` normalizes a chapter `href`:
  1. Trim whitespace from `rawHref` and split on the first `#` into `rawPath` and
     optional `rawFragment`. Reject if `rawPath` is empty.
  2. Replace `\` with `/` in both `opfPath` and `rawPath`.
  3. Compute the OPF directory from `opfPath` (percent-decoding each segment,
     collapsing `.` and `..`, dropping the trailing filename when `opfPath` does not
     end with `/`).
  4. If `rawPath` starts with `/`, resolve from the container root (stripping the
     leading `/`); otherwise resolve relative to the OPF directory.
  5. For each `/`-separated segment, percent-decode valid `%XX` hex pairs into raw
     bytes (leaving `+` and malformed `%` literal), skip empty and `.` segments, pop
     on `..` (clamped at root), and reject if the resulting path is empty.
  6. Re-encode every byte outside RFC 3986 unreserved (`[A-Za-z0-9-._~]`) as
     uppercase `%XX` per segment and join segments with `/`.
  7. Omit `#` when `rawFragment` is absent or empty (`ch01.xhtml#` -> `ch01.xhtml`);
     otherwise apply the same decode + uppercase `%XX` unreserved normalization to
     `rawFragment` and append `#<fragment>`.
- `SyncIds.epubChapterUrl(epubNovelUrl, opfPath, rawHref)` validates `epubNovelUrl`
  and returns `"<epubNovelUrl>/<normalizedHref>"`.
- `SyncIds.epubNovelId(localSourceId, sha256Hex)` and
  `SyncIds.epubChapterId(novelId, epubNovelUrl, opfPath, rawHref)` delegate directly
  to `grimoire.novel.v1` and `grimoire.chapter.v1`.

**Which `href` is a chapter's.** A chapter is a document of the spine. Its `href` is
the target of the first table-of-contents entry that opens that document, with the
fragment, read against the document that holds the table of contents. The table of
contents is the EPUB 3 nav marked `toc`, or any nav when none is marked, or else the
EPUB 2 NCX. A document no entry opens has its own path. A document the spine lists
twice is one chapter.

**The Android importer** (`BookImporter`) keys a local EPUB this way, under source id
0, and keeps the file as `files/books/<sha256>.epub` (`BookFileStore`). The same file
imported again is the same book: it is refreshed, comes back to the library if it had
left, and keeps its reading state. The file is not in Android's backup. It stays
when the book leaves the library, as the book's text does, and the Data screen counts
it. An EPUB a
source delivers is the source's novel and keeps the URLs it had, and so does a text
file.

A book imported before this has `epub:<random UUID>` and numbered chapters, and no
original. It works as before. When the user imports its file again, and the title, the
author, the chapter titles and the words of each chapter are the same, the book takes
the new key with everything the user set on it, and its file is kept from then on.
When more than one old book matches, none is changed and a new one is added. An app
backup made before that names the old key, so restoring it does not find the book.

A text file is keyed the same way by its hash, as `txt:sha256:<64 lowercase hex>`,
and kept as `files/books/<sha256>.txt`. Its chapters are `<novelUrl>/<n>`, numbered
from 1 in the order the importer splits the file. Local books keyed this way sync with
the account (see [Book Locker](#book-locker)); an older key does not.

Shared deterministic test vectors (using `localSourceId = -1` and
`sha256Hex = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`):

- `epubNovelUrl`: `epub:sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`
- `epubNovelId`: `nvl_gzyozwdbposdtd37cx6mhn3hth`

| `opfPath` | `rawHref` | `normalizeEpubChapterHref` | `epubChapterId` |
| --- | --- | --- | --- |
| `OEBPS/content.opf` | `Text/ch01.xhtml` | `OEBPS/Text/ch01.xhtml` | `chp_ibtsis5awhpasygpy46soypboz` |
| `OEBPS/content.opf` | `../Text/ch 01.xhtml#sec1` | `Text/ch%2001.xhtml#sec1` | `chp_s7irgbatuitvr4udlq2y4jqsxz` |
| `OEBPS/content.opf` | `Text/第1章.xhtml#` | `OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml` | `chp_njzj22g26gubqpcbanf6yxc3fr` |
| `OEBPS/content.opf` | `Text/第1章.xhtml#節 1` | `OEBPS/Text/%E7%AC%AC1%E7%AB%A0.xhtml#%E7%AF%80%201` | `chp_xu3xie7ip5thz4hpljmwcbbver` |

## Book Locker

The Book Locker keeps the original file of an imported book with the account, so another
device can download it. `LocalBooks`, `BookLocker.kt` and `HttpBookLocker` in
`reading-core` hold the rules; the Android app drives them from `BookLockerSync`.

**Identity.** A local book is synced under source id `-1` (Android stores it under 0
and maps it). Its URL is `<format>:sha256:<64 lowercase hex>`, with format `epub` or
`txt`, and its novel id is `SyncIds.novelId(-1, url)`. Only a book keyed this way is
synced; a book with an older key stays on the device.

**The file on the record.** A novel record may carry `file`: `sha256`, `size`
(1..100,000,000 bytes), `format`, `mediaType` and an optional `fileName` (folders,
control characters and runs of whitespace removed, at most 500 characters). The
record syncs like any other: title, category, chapter states and resumes need no
file. `LibraryMirror` never sends `file`. Only the uploader does, after the file is
stored, and it reads size and hash from the bytes again, so a device never restates
another size or format for a hash (the service refuses that as `invalid_file`).

**Upload.** For each favorite local book whose record has no file:

1. `GET /v1/account` says whether the locker is on.
2. `POST /v1/books/upload` with the novel id, hash, size, format, media type and name.
   The answer is `exists` (the account already has these bytes, even if the locker is at
   its limit), `402` if the file would exceed storage, or an upload address with the
   headers it requires.
3. The file is sent with exactly those headers in one `PUT`, without the account's
   token. The address must be HTTPS (plain HTTP only when the service itself is a
   local build).
4. A `putNovel` with `file` is queued and pushed in the same sync.

**Refusals.** The service refuses a file on its own: `rejected` with reason
`id_mismatch` and detail `invalid_file`, `file_missing`, `file_blocked` or
`book_locker_unavailable`, or `quota_exceeded` with detail `book_storage`. The engine
then drops `file` from the edit and sends the rest again, so a refused file holds back
nothing else, and reports it in `SyncReport.fileRefusals`. Typed errors of the upload
and download calls: `402` storage exceeded (`BookStorageExceededException`, `PlanLimitException` with `reason: book_storage`, `ServiceQuotaExceededException` with `quotaCode: book_storage`, or bare `402` on upload only), `403` blocked, `404` not found, `503`
locker unavailable.

**Download.** `GET /v1/books/{novelId}/download` returns an address, its expiry and
the file. The bytes stream to a temporary file beside the target; the length must not
pass the stated size, and size and hash must match before the file is moved into place.
The book is then imported from it as if the user had opened the file, keeping its
title and reading state.

**Remove from cloud.** `DELETE /v1/books/{novelId}/file` removes the stored file and
clears `file` on the record. The book and its copy on each device stay. `book_locker_files`
remembers, per account, which books this device saw with a file in the cloud: a device that
deleted the file, or that saw it in the cloud and later sees `file` cleared, marks it kept
local and does not upload it again until a person asks (`uploadAgain`). The wire contract
carries no server-side removal tombstone (deleting only clears `file` to `null`), so a
device that never observed the prior cloud copy — such as a new install or an offline device
that never synced while the file was in the cloud — cannot distinguish a removed file from
one that was never uploaded, and uploads its copy.

**On screen.** The novel page of a synced local book shows whether its file is in the
cloud, on this device, waiting or failing, and offers Download, Upload, Remove from cloud and
Try again.

| Call | Request |
| --- | --- |
| Prepare upload | `POST /v1/books/upload` -> `BookUpload.Exists` or `BookUpload.Required(uploadUrl, expiresAt, requiredHeaders)` |
| Prepare download | `GET /v1/books/{novelId}/download` -> `BookDownload(downloadUrl, expiresAt, file)` |
| Delete file | `DELETE /v1/books/{novelId}/file` -> `DeletedBookFile(novel, bookBytes)` |

## The service over HTTP

`HttpSyncRemote` and `HttpAccountRemote` share one HTTP client written by hand
against the service's API, version `2026-12-01`, with no HTTP-client dependency of
their own: they build and read JSON, and a `SyncTransport` sends it. Every request
carries the bearer **ID token** and the API version.

When constructed with a `SyncSession` (or `HttpSyncRemote.withRefresh`), a request
that fails with `RemoteFailure.SIGNED_OUT` (`403 unauthenticated` or `401`) calls
`idToken(forceRefresh = true)` once and retries the request once; if the refresh
returns null or the retry still fails with `SIGNED_OUT`, `SyncRemoteException` is
thrown without looping.

| Call | Request |
| --- | --- |
| Register | `PUT /v1/devices/{deviceId}` with the platform, app version and name |
| Push | `POST /v1/sync/push` with the client token, the device id and the edits |
| Pull | `GET /v1/sync/changes` with `deviceId`, `cursor` and `maxResults` |
| Account summary | `GET /v1/account` -> `AccountSummary(status, createdAt, usage)` |
| List devices | `GET /v1/devices` with `maxResults` (1..100) and optional `nextToken` -> `DeviceListPage` |
| Delete device | `DELETE /v1/devices/{deviceId}` (204, idempotent) |
| Delete account | `DELETE /v1/account` (2xx, idempotent) |
| Bootstrap | `GET /v1/bootstrap` -> `SyncBootstrap(homeRegion, apiUrl, wsUrl)` (`HttpCellRemote`) |
| WebSocket ticket | `POST /v1/ws-ticket` with `{"deviceId"}` -> `WsTicket(wsUrl, ticket, expiresAt)` (`HttpCellRemote`) |

`exportAccount(syncRemote, deviceId, pageSize = 500)` paginates `syncRemote.pull`
from `cursor = null` until `upToDate`, deduplicates and applies tombstones seen
mid-export, and serializes a deterministic v1 JSON bundle (`formatVersion`,
`exportedAt`, `records: { categories, novels, chapterStates, resumes }`) sorted by
record id. Chapter states and resumes have their labels.

An edit and a record are an object with one key, which names its kind. A time is
RFC 3339 text and a source id is decimal text. A field with no value is left out.

**The address is HTTPS,** or plain HTTP to the device itself for a service that
runs locally. Any other address is refused when the remote is made, so the token
never crosses a network in the clear.

### Home-region cell (`GET /v1/bootstrap`)

Every account lives in one home-region cell. A client asks `GET /v1/bootstrap` at the
default API (Bearer ID token, with the same single forced refresh) after sign-in, and
for a session saved before it kept cells:

```json
{"homeRegion":"us-east-1","apiUrl":"https://api.grimoireapp.org","wsUrl":"wss://ws.grimoireapp.org"}
```

It keeps the answer with the session and sends every later sync and account request
to `apiUrl` and opens its socket at `wsUrl`. **It never builds an address from
`homeRegion`.** `SyncBootstrap` refuses an `apiUrl` that is not `https://` and a
`wsUrl` that is not `wss://` (plain `http://` and `ws://` only to `localhost`,
`127.x.x.x` or `[::1]`); such an answer reads as `UNAVAILABLE`. `SyncUrls` holds these
rules for every address.

### Sync Nudge WebSocket (`POST /v1/ws-ticket`)

A dataless nudge brings a change from another open device in about a second. The pull
stays the one source of truth: a nudge only says "pull now".

- **Ticket.** `POST /v1/ws-ticket` with `{"deviceId":"dev_..."}`, this device's
  registered id, so its own pushes never nudge it back, and a new socket replaces the
  device's old one. The answer is
  `{"wsUrl":"wss://...","ticket":"<opaque>","expiresAt":"..."}`. A ticket lasts 30
  seconds and opens one socket, so the client asks for a new one before **every**
  connect and reconnect. `WsTicket.toString()` leaves the ticket out, and a failure
  of the call keeps the answer's words out of its message.
- **Connect** to `<wsUrl>?ticket=<ticket>`: the ticket's `wsUrl` when it is safe,
  else the session's. No token goes in the URL, and nothing logs the URL.
- **Keepalive.** API Gateway closes a socket idle for 10 minutes: the client sends
  `{"action":"ping"}` every 9 and expects `{"type":"pong"}` within 30 seconds, or
  closes the socket and reconnects.
- **Nudge** `{"type":"sync","seq":N}`: `N` is the account's new head. When `N` is past
  the sequence of the local cursor (`c1.<epoch>.<seq>`, read by `cursorSeq`), the
  client asks for one sync, once per burst within 250 ms. A nudge at or below it is
  ignored. Other and malformed frames are passed over.
- **Given up.** `{"type":"reconnect"}` in answer to a ping means that the service gave the
  socket up, for example to a sixth other device: the client asks for a fetch and opens
  another socket, both at once.
- **Refused** with HTTP 429: the account may hold no more sockets. The connector throws
  `NudgeRefusedException`, and the client asks again only after a minute, doubling to 15
  minutes with jitter.
- **Coming back to the app** cuts either wait short. Android ends `run` when the app is
  left and starts it again on return, which tries at once; an app that keeps it running
  calls `retry`.
- **Without a socket,** for whatever reason, the client asks for a fetch at the first
  failure and every 60 s (`NudgeTiming.fetch`), so nothing is missed for long while the
  app is open.
- **Reconnect** with jittered exponential backoff (1 s doubling to 5 minutes; a socket
  that stayed up a minute or answered a ping starts over), with a new ticket each
  time. API Gateway closes every socket after 2 hours. Each socket that opens asks for
  one catch-up sync, since a nudge sent while there was no socket is lost.
- **Never a sync error.** A missed nudge, a failed ticket and a dropped socket change
  nothing of the sync's status. A ticket refused for the account itself (`SIGNED_OUT`,
  `ACCOUNT_NOT_PROVISIONED`, `ACCOUNT_DELETING`, `ACCOUNT_UNAVAILABLE`) stops the
  client; anything else backs off.

`SyncNudgeClient` in `reading-core` runs this loop over a platform's `NudgeConnector`
(`SyncNudgeClientTest` drives it on a fake socket and virtual time).

**How a failure reads to the engine:**

| The service says | `RemoteFailure` |
| --- | --- |
| The cursor has expired | `CURSOR_EXPIRED` |
| A push with this token is still being processed | `REQUEST_IN_FLIGHT` |
| The token was used for another push | `TOKEN_MISMATCH` |
| The device is not registered | `DEVICE_NOT_REGISTERED` |
| Any other invalid request, with the edits it names | `INVALID` |
| No sign-in, or one it does not accept (`AccessDeniedException` `unauthenticated`) | `SIGNED_OUT` |
| Account not yet provisioned (`AccessDeniedException` `account_not_provisioned`) | `ACCOUNT_NOT_PROVISIONED` |
| Account being deleted (`AccessDeniedException` `account_deleting`) | `ACCOUNT_DELETING` |
| Any other `AccessDeniedException` reason | `ACCOUNT_UNAVAILABLE` |
| The account is at a limit (`ServiceQuotaExceededException`, `PlanLimitException`, or HTTP 402; populates `quotaCode` from `quotaCode` or `reason`) | `QUOTA_EXCEEDED` |
| It is busy (`ThrottlingException`, HTTP 429; populates `retryAfterSeconds` from body or `Retry-After` header), or it failed (`InternalServerException`) | `UNAVAILABLE` |

The service's name for the error decides these, not the status the answer came
with. Any other refusal is read by its status. That covers an error of the
service's that is not in the table, one a later service adds, and the answer of
something between the device and the service:

| Status | `RemoteFailure` |
| --- | --- |
| 401 | `SIGNED_OUT` |
| 402 | `QUOTA_EXCEEDED` |
| 400, 413, 414, 422, 431 | `INVALID` |
| Any other | `UNAVAILABLE` |

`INVALID` lets the engine send a push again one edit at a time, so only a status
that can be about what the request holds reads that way. A 403 or a 404 from
something in between says nothing about the edits, and is worth the same request
later.

No answer at all is `UNAVAILABLE`. So is a success that does not read as the API
says. It is not a refusal, because the service may have applied the push: the
engine sets no edit aside for it and sends the same push again later.

**What a later service may add is passed over,** so that an older app keeps
syncing: a record or a deletion of a kind this version does not know, and a field
it does not know. A reason for a refused edit that it does not know reads as
`Rejection.OTHER`. So does an outcome it does not know, because only a known
outcome can be read as accepted.

**Tests against the service.** `HttpSyncRemoteTest` checks every request and answer
against text recorded from the service. `SyncServiceTest` runs the engine, the SQL
store and `HttpSyncRemote` against the service itself: two devices that edit
offline and converge, a lost answer, an expired cursor, deletions, a forgotten
device, a wrong clock, refused and unreadable edits, and more than one push and
page. The service is not in this repository, so that test runs only where
`GRIMOIRE_SYNC_SERVICE` names the service's local build:

```sh
GRIMOIRE_SYNC_SERVICE=/path/to/the/service ./gradlew :reading-core:test --tests '*SyncServiceTest'
```

Without the variable the test is skipped. `LibrarySyncServiceTest` in the app does
the same with two whole installs; see [Android](#android).

## Android

The store lives in the app's Room database, so a sync transaction is a Room
transaction: the records, the queue and the app's rows change together or not at
all. `RoomSyncDatabase` is the `SyncSqlDatabase`. Version 37 of the database adds the
store's tables and two more (`LibrarySyncSchema`), and versions 38 (labels and resumes)
39 (the hidden-categories lock) and 40 (Book Locker file columns on `sync_novels`)
run `SyncSchema.upgrade`. They are not Room entities, and neither migration touches a
table the app had.

| Table | Holds |
| --- | --- |
| `sync_changes` | Notes of what the app changed: which row, which field, and when. |
| `sync_category_rows` | The sync id of each category row. A category's row id differs between devices. |

`LibraryMirror` is the `SyncMirror`. The app reads and writes `novels`, `categories`,
`chapters` and `reading_history` as before, and the mirror keeps them and the records in
step.

**What is synced.** Whether a novel is in the library, its category, the user's
rating, and the title and author the user gave it. Each category: name, order,
hidden. Each chapter's read flag, first read, progress and label. The chapter opened
last in each novel, as its resume. Only novels in the library are synced. A local
book syncs only when keyed by its file's hash, under source id `-1`, and without its
cover (see [Book Locker](#book-locker)). `book_locker_files` remembers, per account,
which files were in the cloud and which the user removed from it. The default category belongs to the device: a novel in it has no category
in sync. The hidden-categories PIN's hash, as the account's lock (see
[The hidden-categories lock](#the-hidden-categories-lock)).

**Progress and resumes sync two-way; labels go one way.** Incoming chapter progress
(`ChapterState.progress.fraction`, clamped to `0.0..1.0` and normalized to Float precision)
is written to `chapters.readProgress` on pull and when late-fetched chapters arrive
(`chapter_added`), resetting stale local viewport offsets (`readAnchorItemIndex`,
`readAnchorItemOffset`) and deleting stale `reading_checkpoints` rows so opening the
chapter goes straight to the synced place (without replacing fine-grained local
checkpoints when the fraction is unchanged, and without touching `read`/`firstReadAt`
when unchanged so guarded `reading_states` bindings stay intact). Chapters with a queued
local progress edit, chapters actively open in the reader (`ActiveReaderTracker`), and
chapters whose progress was saved in the current incognito session are never overwritten;
if remote progress is deferred while a chapter is active, it is reconciled once the reader
flushes and closes; a newer place set here meanwhile waits to be sent, and so stays. Incoming `Resume` records update
`reading_history` (when the source package is known) and `novels.lastReadAt` when the
resume's HLC timestamp is at least as new as the novel's latest local reading-history
entry (and never while incognito is on or while a local `PutResume` edit is queued),
recording provenance in `sync_mirrored_resumes` so removing a `Resume` reverts mirrored
projections without deleting genuine local history. Already-signed-in installs upgrading
to two-way apply run a one-shot local reconcile of previously stored `sync_chapter_states`
progress and `sync_resumes` without overwriting pending edits. "Continue" (Novel Detail
FAB) reads both `reading_history` and `sync_resumes` so picking up
a novel last read on another device opens the synced resume chapter at its synced
percentage. Chapter labels (`chapterTitle`, `chapterNumber`) remain one-way: local
chapters keep the names and numbers their source gave them. No anchor is sent, so a resume
names the chapter and not a paragraph anchor inside it.

- A label goes with every chapter edit. By itself it goes when the source renames a
  chapter somebody read here, and for a chapter sync holds without one.
- Progress is sent when it changes here, and for a chapter sync has no progress for.
- A resume comes from a new row in `reading_history`. While incognito is on, neither
  progress nor resumes are noted: `SyncIncognito` keeps one row in `sync_incognito`
  that the triggers check, and notes each chapter whose progress was saved then in
  `sync_incognito_progress`, so that progress never fills a gap later either. Each
  transaction that writes begins by setting that row (`IncognitoWrites`). A mark made in incognito stays
  on this device too (see [What is read in incognito](#what-is-read-in-incognito)). A novel that enters the library sends the last
  chapter in its history, unless sync has a resume for it.
- **A chapter whose address changes gets another id**, because the id is derived from the
  address. The row's read state, first read, progress and label go under the new id; the
  record under the old one stays, for devices that still have the old list. The note
  of the move names the old address. With it the resume follows, sent again under the new id
  with its own time, so that a chapter opened since on another device still wins, and so
  does a chapter that was opened just before it moved. If sync already has the new id
  as read, from a device that moved first, the chapter is read here too, and of two
  different places in it the further one counts for both.
- The first `install` after an update from a version without the triggers for these notes the
  chapters read by then, and the novels with a history, once.
- **Filling a gap waits for a full pull.** A label for a chapter sync holds without one,
  progress sync has none for, and a resume from this device's history (the backfill
  above, or a novel that enters the library) are sent only once sync holds all the
  account has: after the first full pull ends. Until then their notes (`backfill`)
  stay, and the runner syncs once more right after that pull. A newer label, progress
  or resume from another device is never replaced by one stamped at the time of the
  update.

**From the app to sync.** `LibraryMirror.install` adds triggers named
`sync_capture_*`. Each one appends a note to `sync_changes` when a synced value
changes, in the transaction of the change. The migration does not add them: a
device that does not sync has no triggers and pays nothing. The reader saves its
progress all the time, so a note of progress takes the place of the one before it, and
one waits for each chapter however long someone reads. When a sync
transaction starts, the mirror takes each noted row, compares it with what sync
knows (the stored record with every queued edit applied), and queues an edit for
what differs, stamped with the time of the note. A note holds the wall clock's time
only. Its monotonic time is reckoned back from now by its age, so a wall clock that
was set back does not date the edit too early. A first read noted in the same minute
as its change is dated by the service's time when the device's clock is more than two
minutes off, in the row too. A change made and undone between
two syncs queues nothing. A full-row write, which is how Room updates a row,
queues only the fields that changed.

**Text is read as the service takes it.** The service refuses a whole push that
holds a value outside its limits (`SyncLimits`), so the mirror fits each value as
it reads the row, before it compares it with sync:

| In the row | Read as |
| --- | --- |
| A title, author, override or category name of more than 500 characters | Its first 500 |
| An empty author, cover or override | None |
| An empty title | The novel's address, or its first 500 characters |
| An empty category name | A space |
| A chapter title of more than 500 characters | Its first 500 |
| A blank chapter title, or a chapter number below 0 or above 1,000,000,000 | None |
| A cover address of more than 2048 characters | None |
| A novel or a chapter with an empty address, or one of more than 2048 characters | Not synced |

A character is counted as the service counts it: once, also where it takes two
`Char`s. The row keeps what it holds until sync next writes it, and a change that
reads the same is not sent.

**From sync to the app.** Each record the store saves is written over its row, in
the same transaction. A value that a queued edit sets is left alone until the
service has answered that edit. A novel the service holds in the library gets a row
if the device has none; its chapters take their read state in the first sync
after the app loads the chapter list. Only chapters of a novel in the library on
this device are written. A category sync has not heard of is sent the moment a
novel needs its id.

**A refused edit holds nothing back.** A refusal is the service's answer, so the
row follows the record when it next arrives, and sync does not count the refused
value as known. The edit stays queued for `SyncEngine.retryRejected`. When its row
next changes, the edit is dropped and the row is compared with sync afresh, so a
retry cannot bring back a choice the user has since undone.

**A novel that enters the library,** on this device or on the service, keeps what
the user set on it here and takes the rest from sync. A rating set here is sent,
and so is one the user cleared on the way in; a novel with no rating here, and
none cleared, shows the rating in sync. The same holds for its chapters: one that
is read here is sent as read, and an unread one takes the read state sync has. A
row that sync puts in the library is weighed in the next transaction, and nothing
is written to it before that.

**A record the service no longer has** is taken back: the category is deleted, the
novel leaves the library and keeps its row, and a chapter of a novel in the library
here is unread with no first read. This happens when a category is deleted on
another device and when the account is restored to an earlier point. Deleting a
category is final on the service: an edit to it that still waited is answered with
the deletion. A novel that leaves keeps its chapters as they are, as any novel
outside the library does. If the user adds it again, what is read here is sent.

**The first sync** sends the library as it is, in short transactions: before every
sync the runner has the mirror work through its notes (`LibraryMirror.seed`, on
`SqlSyncStore.seedInChunks`), about 200 edits at a time. A note goes with the last edit
it led to, so a seed that was cut off is taken up again and queues nothing twice. No
pull runs before the notes are worked through. `install` notes every novel in the
library and every category the first time it runs. If the account already has
records, the two are merged by the rule for a novel that enters: this device's
values win where both have one. Two devices that each had a category of the same
name end with two categories.

**The service is reached with the app's HTTP client.** `OkHttpSyncTransport` is the
`SyncTransport`. It follows no redirect: the service sends none, and one would
take the library and the sign-in to an address nobody checked. It gives up on an
answer of more than 16 MiB.

**Two installs against the service.** `LibrarySyncServiceTest` runs two installs
against the service itself, with nothing standing in for a part: the app's
tables, the mirror, the SQL store, the engine, `HttpSyncRemote` and
`OkHttpSyncTransport`. Each install has a library before its first sync. Both then
change it offline and end with the same library. Like `SyncServiceTest`, it runs
only where `GRIMOIRE_SYNC_SERVICE` names the service's local build:

```sh
GRIMOIRE_SYNC_SERVICE=/path/to/the/service ./gradlew :app:testDebugUnitTest --tests '*LibrarySyncServiceTest'
```

Limits to know:

- All fields of a novel that changed between two syncs share one stamp, that of
  the last change.
- A first read is sent only when it is earlier than the one sync knows. A later one
  stays on the device until the record next arrives.
- A large change made while a sync runs is queued in one transaction.
- `LibraryMirror.uninstall` drops the triggers and the notes.
  `SyncRunner.leave` also clears the queue and device state.
- A first sync on a device whose clock is wrong sends the first reads by that clock:
  there is no service time to correct them with yet.

**When a sync runs.** `SyncRunner` runs `SyncEngine.sync` while sync is on, one at
a time:

| When | |
| --- | --- |
| `start` | At once. The first start on a device installs the mirror, so the whole library goes in that sync. |
| A change of `novels`, `categories`, `chapters` or `reading_history` | 5 s after the last one, and only if the mirror noted something. Not later than 60 s after the first one. When all it noted is progress, also not within 60 s of the last sync that sent. |
| `sendNow` | At once, if anything waits: the app was left, or read-aloud ended in the background. |
| `latest`, `nudge` | At once, and it only fetches. It does not put off the interval. |
| Every interval | 15 minutes by default, counted from the last sync. |
| `refresh` | At once, but not while a sync runs, within 30 s of the last one, or before the first one ended. |
| `syncNow` | At once, or after the sync under way. |

**While someone reads,** the reader saves its place to `chapters` half a second after
each scroll stops, and when it is left. The 5 s wait starts over with each save, so the
place is sent once the reader has rested for that long, and at least once a minute while
they do not rest. The reader has no timer of its
own for it, and nothing more is written to the database.

**When the app is left,** `SendOnLeave` asks the runner to send what waits, and never
holds up the screen. Android closes the network to an app soon after nobody looks at it,
so it also hands WorkManager one job (`SendOnLeaveWorker`: needs a network, expedited
from Android 12, at most 45 s a try) that sends whatever is still waiting then. Neither
runs in Incognito or with nobody signed in, and with nothing to send no job is made.

**When someone comes to look,** the app asks for what other devices changed with
`refresh`: when the process comes to the foreground (`SyncOnForeground`, on
`ProcessLifecycleOwner`), and when a novel's page opens (`NovelDetailViewModel`, not for
a local book with an older key). Both may ask as often as they like. A `refresh` is dropped rather than
kept for later, and cuts no backoff short and ends no halt. Coming to the foreground
(`returned`) does cut a backoff short, for the network may be back.

What the runner does after a failure depends on what failed. Nothing is lost
either way (see `SyncEngine.sync`).

| Failure | Next sync |
| --- | --- |
| `UNAVAILABLE`, `REQUEST_IN_FLIGHT` | After 30 s, then twice as long each time in a row, up to the interval. `syncNow` and `returned` cut the wait short; a change of the library or a `refresh` does not |
| The same, with a wait the service asked for (`retryAfterSeconds`) | After that wait, but at most an hour. `syncNow` always tries once, and `returned` after 15 minutes |
| A push turned away at a rate limit (`throttled`), when the account's allowance is used up | The fetch of the same sync still runs, and later ones go on as usual. Only sending waits: as long as the service asked, at most an hour, then one try. `syncNow` tries at once, `returned` after 15 minutes. `SyncStatus.Synced.sendsAt` holds the next try, and the account page says that changes wait to be sent. Every edit stays queued |
| `SIGNED_OUT`, `ACCOUNT_NOT_PROVISIONED`, `ACCOUNT_DELETING`, `ACCOUNT_UNAVAILABLE`, `QUOTA_EXCEEDED`, or the store belongs to another account | None until `syncNow` or `start`. The queue stays as it is. `SyncStatus.Failed.quotaCode` names the limit of a `QUOTA_EXCEEDED` |
| Anything else, also a failure on the device | After the interval |

`start` refuses an address `HttpSyncRemote` refuses, and an account other than
the one the store holds. In both cases it installs nothing. `stop` cancels the sync
under way and keeps the triggers, so changes made while sync is off go in the next
sync.

**Whose session.** `start` takes a `SyncConnection` with a `SyncSession`, or a
`SyncSessionProvider`, which is the one for sign-in: the runner then asks it before
every token whether the same account is still signed in, and sends no token when it is
not. A refused token is refreshed once for each request (`HttpSyncRemote.withRefresh`).

**Sign-out** is `leave`. It drops the triggers and clears the queue, notes and
device state in one transaction, then forgets the anchor. The library retains its
owner (`sync_owner`), category IDs and the last server values for novels, categories,
chapters and resumes. A returning account compares local values against these records so
unchanged fields do not overwrite newer remote edits. The signed-out snapshot holds generation-zero records and the account’s device
ID in separate tables so older debug builds see empty active tables. Returning to
the same account on the same install reuses its registration with a fresh cursor.
The snapshot records a random install id kept outside backups and device transfer;
a database restored onto another install registers as a new device instead. The next full pull starts at generation one and removes any
records the service no longer returns. A confirmed transfer clears the IDs and
server records first. The old queue is gone, but local values still in the
library can be sent as fresh edits when sync resumes.
A `start` for another account throws `LibraryOwnerException` and sends nothing, until
it is called with `takeLibrary = true`: whether this library goes to the new account is
the user's choice, and the sign-in screen has to ask. The library then goes as it is,
as a first sync. Keeping the two libraries apart is not possible yet.

The first sync after a `start` also lets edits the service refused go again, as
`SyncEngine.retryRejected` does. The runner runs only while the app's process does:
background syncs come with sign-in.

`appSyncRunner` makes the runner of the app's own database, the app's HTTP client
and Room's change notices. The app has one, a Hilt singleton (`AccountModule`); sign-in
and the debug build's commands both drive it.

### Sign-in

Settings → Account & sync opens `https://cloud.grimoireapp.org/connect` in a
Custom Tab. Manage account opens `https://cloud.grimoireapp.org` without passing
credentials. The app has no password form.

| Setting | Production value | Build override |
| --- | --- | --- |
| Sync and exchange service | `https://api.grimoireapp.org` | `GRIMOIRE_API_URL` |
| User pool | `us-east-1_QQIsYi1qe` | `GRIMOIRE_USER_POOL_ID` |
| Native client | `4c2vs4u56v4rim00egbce68j5d` | `GRIMOIRE_AUTH_CLIENT_ID` |
| Callback | `org.grimoireapp.app://auth/callback` | fixed |

The app generates independent 32-byte random values for state and the PKCE
verifier. It sends `platform=android`, `redirect_uri`, `state`, `code_challenge`
and `code_challenge_method=S256` to the portal. Cardea 0.1.0 provides the browser
contract and Keystore-backed attempt and session stores. The pending attempt
survives process death and expires after ten minutes. Cancellation clears it.

The callback must match the exact URI and contain one matching state and one
code. The app consumes the attempt before posting `code`, `codeVerifier` and
`redirectUri` as JSON to `/auth/exchange` without an Authorization header.
A failed exchange requires a new sign-in. Nimbus verifies the RS256 signature
using the pool’s JWKS, issuer, native client audience, expiry, ID token use and
matching subject before the app stores a session. It discards the access token.

`AccountSessions` supplies the ID token to sync. Near expiry the app calls
Cognito `InitiateAuth` with `REFRESH_TOKEN_AUTH` and verifies the new ID token
against the same subject. A temporary failure backs off. A refused refresh
token expires the session. Sync never resends an identical refused ID token.

| Account event | Runner |
| --- | --- |
| The saved session when the app starts, or a sign-in | `start` for the account |
| Another account signed in | `leave`, then `start` for the new one |
| Signed out | `leave`: the queue goes, the library stays |
| Expired (the refresh token stopped working) | `stop`: the queue stays for when the same account signs in again |

Before leaving, the app creates an empty marker in its no-backup directory.
Startup repeats an interrupted sign-out before sync can start.
If `leave` fails, the session stays signed in so sign-out can be retried.
Otherwise the app clears the local credentials even offline and attempts
Cognito `RevokeToken` for this device’s refresh token. Browser sessions and
other devices stay signed in.

A `start` that finds the store of another account (one that expired, before
someone else signed in) leaves it first, so its queue is never sent for the new
account. A `start` that finds the library was another account's
(`LibraryOwnerException`) waits: the screen asks whether this library goes to the
signed-in account, and "Sync this library" starts with `takeLibrary = true`. Signing
out instead keeps the library as it is.

The screen shows the number of rejected edits, including edits still waiting
from earlier attempts, in place of the success checkmark.
The screen reads the runner's `SyncStatus`: syncing, the time of the last sync, an
outage with the time of the next try, and its own line for `SIGNED_OUT`,
`ACCOUNT_NOT_PROVISIONED`, `ACCOUNT_DELETING`, `ACCOUNT_UNAVAILABLE` and
`QUOTA_EXCEEDED` (with dedicated device-limit and Book Locker storage messaging, the limit's translated name, and a direct Manage account link). "Sync now" also turns sync back on when it
is off for a signed-in account.

If Android ends the app while the person is in the browser, Cardea starts the app with
the answer, and `MainActivity` finishes the sign-in with it. Nothing logs an
authorization address, a redirect or a token.

**Cell.** After a sign-in, and at start for a session saved before cells were kept,
`AccountSync` asks `GET /v1/bootstrap` at the default API before it starts the runner,
and keeps the answer in `account-cell.json` in the no-backup directory, with the
account's id. `AccountSessions` then gives sessions at the cell's `apiUrl` with its
`wsUrl`. Offline, sync starts at the default API without a socket, and the cell is asked
for again when the app returns to the foreground or a sync goes through; once kept,
sync starts again at the cell. Sign-out forgets it.

**Nudge socket.** `SyncNudges` holds the Sync Nudge WebSocket **only while the app is
in the foreground** (the process lifecycle, next to the foreground refresh) and
`SyncRunner.live` names a session: signed in, a sync that went through so the device
is registered, and not halted on the account. A first sync that registers the device
opens the socket right after. Leaving the app, signing out, a halt or a store of
another account closes it at once and stops reconnecting. A nudge or a catch-up asks
`SyncRunner.nudge`, which only fetches, without the
foreground refresh's 30-second spacing, and not while the runner backs off or is
halted. The same `SyncNudgeClient` serves a session each time the app comes back, so
that a refused socket is not asked for again at once. A debug build's `adb` connection has no `wsUrl` and holds no socket.
`OkHttpNudgeConnector` follows no redirect and keeps the URL out of its failures.
Android in the background keeps its usual cadence; a push message for it is later work.

`AccountCellsTest` covers the cell after sign-in and for an upgraded session, online and
offline; `SyncNudgesTest` the socket's lifecycle against a real runner.
`AccountSyncTest` runs the account's events against a real runner and store;
`CardeaAccountIdentityTest` uses signed test tokens and intercepted HTTP requests; `AccountSessionsTest` covers the token rules with `HttpSyncRemote`.

### Local sync from a debug build

A debug build has a receiver for `adb shell am broadcast` commands, and allows plain
HTTP to `127.0.0.1` and `localhost` only. A release build has neither, and no code
of the debug build (`AccountReleaseIsolationTest`). The commands drive the app's one
runner, the one sign-in drives too. A command takes the runner over from a signed-in
account. While a debug connection is saved (`SyncHold`), account changes, sign-out
and session expiry leave its runner and pending edits alone. Account sign-in and
"Sync now" also leave it alone. After `SYNC_STOP` or `SYNC_LEAVE`,
"Sync now" in Settings hands the runner back to the signed-in account. The receiver is guarded by `android.permission.DUMP`, so only
`adb shell` and the system can send a command; no app can.

1. Start the service's local build on the computer. It prints its address and a
   bearer token.
2. Install a debug build and open the app once:
   `./gradlew :app:installDebug`.
3. Forward the device's port to the computer. Use the service's port on both sides:

   ```sh
   adb reverse tcp:8787 tcp:8787
   ```

4. Start sync. The device reaches the service at its own `127.0.0.1`:

   ```sh
   adb shell am broadcast -n io.grimoire.app/.debug.sync.DebugSyncReceiver \
     -a io.grimoire.app.debug.SYNC_START \
     --es endpoint http://127.0.0.1:8787 --es token "$TOKEN"
   ```

   Optional: `--es account <name>` (the account on this device, `local` by
   default) and `--es interval <seconds>` (at least 10; 15 minutes by default).

Other commands, with the same `-n`:

| Action | Does |
| --- | --- |
| `io.grimoire.app.debug.SYNC_NOW` | Syncs now, also after a refused token |
| `io.grimoire.app.debug.SYNC_STATUS` | Prints the connection and the last result |
| `io.grimoire.app.debug.SYNC_STOP` | Turns sync off; changes are still noted |
| `io.grimoire.app.debug.SYNC_LEAVE` | Turns sync off and discards the queue and saved baselines to seed a replacement service |

`am broadcast` prints what came of a command as its result data. Each status goes to
the log too: `adb logcat -s GrimoireSync`. The token is never logged. The debug
build keeps the connection, with the token, in a private preferences file, so sync
comes back on when the app starts again, until `SYNC_STOP`, `SYNC_LEAVE`, or a
`SYNC_START` with an address or an account that is refused: that one leaves sync off.
To sync with another account, or with a service that lost its store, send
`SYNC_LEAVE` first. `SYNC_START` then takes the library for the account it names.

`SyncRunnerTest` and `SyncRunnerAccountTest` cover the schedule, the account and each
failure with a stand-in service. `SyncRunnerServiceTest` runs runners against the
service itself: a first sign-in and a fresh install, offline edits, a clock that ran
ahead, and a sign-out with edits still queued before another account signs in. Like
`LibrarySyncServiceTest` runs only where `GRIMOIRE_SYNC_SERVICE` names the
service's local build.

## Not here yet

- Syncs while the app is not running, other than the send after it is left.
- The desktop app's database, in its own repository.
- A way past 40 edits in a row that the service refuses without naming one. The
  search above stops there, so that a service that reads nothing costs a device
  about 40 requests a sync and not its whole queue. Until the service reads one of
  them, the edits behind such a run wait. The service names an edit whenever a
  field of it is at fault, so this is left only for a push it cannot take apart.
- Keeping two accounts' libraries apart on one device: the question when another
  account signs in offers only to sync this library, or to sign out.
- Sign-in with Google or Apple, and the account's devices, usage and deletion on screen.
- Local books: the offer to upload books that were imported before their original was
  kept, and PDFs or other formats.
- Merging categories of the same name from two devices.
- Installed sources. The engine passes over records of a kind it does not keep.
