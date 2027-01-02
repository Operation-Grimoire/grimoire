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
| `SyncIds` | Novel, chapter, and custom extension repository ids derived deterministically from source/URL/locator inputs (including canonical EPUB SHA-256 novel URLs and normalized TOC `href`s), so devices offline arrive at one record. The service derives them again and refuses a mismatch. Category and device ids are random. |
| `SyncRepoUrls` | Standalone ASCII classifier for extension repository URLs (`Official`, `Eligible`, `LocalOnly`), canonical `DesktopPublicKey` (32-byte padded base64) validator, `sourceIdForPackage`, and `safeHostForLog` (host-only formatting so full repository URLs never enter logs or exceptions). |
| `ExtensionSyncReconciler` | Pure two-stage offer planner for synced extension repositories and installed extensions shared by Android and Desktop. |
| `Hlc`, `SyncClock` | The stamp on every edit and the injectable wall + monotonic clock (`(S, W, M)` anchor). The newest stamp wins: time, then counter, then device id. |
| `SyncEdit`, `SyncRecord` | An edit is "set this value". A record is what the service holds after it merged every edit. |
| `SyncStore` | Storage. It reads and writes inside transactions the engine composes, clears all sync tables atomically on reset (`clear()`), and supports chunked initial seeding (`seedInChunks` / `queueChunked`). |
| `SqlSyncStore` | The `SyncStore` both apps will use, in the SQLite tables of `SyncSchema`. A platform will give it a `SyncSqlDatabase`: Room on Android, JDBC on desktop. |
| `SyncMirror` | A platform's hook into `SqlSyncStore`: it queues the app's changes when a transaction starts, and writes each stored record to the app's own tables. |
| `SyncRecords` | Reads the stored records, for a mirror. |
| `SyncSession`, `SyncSessionProvider` | Immutable session metadata (`accountId`, `endpoint`, `email`, `displayName`) and Cognito **ID token** accessor with `forceRefresh: Boolean`. |
| `SyncRemote` | The service as the engine uses it: register, push, pull. |
| `HttpSyncRemote` | The `SyncRemote` both apps use: the service's HTTP API, with optional 1-shot forced token refresh when backed by a `SyncSession`. |
| `AccountRemote`, `HttpAccountRemote` | Account summary (including optional `usage.repos`), registered device list/delete, extension listing (`GET /v1/extensions`), and account deletion over `SyncTransport`, sharing endpoint validation, headers, 1-shot refresh, and error mapping with `HttpSyncRemote`. |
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
- **An unanswered library push or hidden lock prevents a fetch.** An unanswered
  extension upload permits a fetch and further library pushes. The extension request
  stays frozen and a sequence check prevents a late receipt from replacing a newer record.
  During `sync`, a pull can precede a repeat when the service rate-limits the hidden-categories
  lock or an earlier edit after an interrupted search. It must precede a repeat carrying
  unchanged mark requests. An answer never replaces a newer record, and one that comes in the
  middle of a pull of all records is stored as from before that pull (`keepAnswer`).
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

**Which place Continue follows.** The same on every app. If a device has no unsent opening
for a book, Continue follows the account's place, whatever the clocks say. Opening a
chapter other than the account's place makes a new claim and is sent. In a book that is in
the library of a signed-in device, opening the account's own chapter sends nothing, unless that chapter is finished and the account's
place is older than the finish (a reread, by `ContinueRule.isBeingReread`).

Reopening the account's own chapter sends nothing by itself. But it counts as an opening of
this device that waits: if a place arrives that was made before this reopening and points to
another chapter, `ResumeRule.resolve` decides as for two openings without knowledge of each
other. If this device wins, its reopening is sent now, with its own time. If the arriving
place wins, it is adopted, and the reopening is settled for good: no later sign-in, Undo or
restart brings it back.

On Android:

- A claim that waits, was refused, is held back or is in a frozen push counts as unsent.
  Every further opening replaces it, and `ResumeRule` decides as before.
- The account's place is followed only after a complete pull, for a book in the library,
  and only when the account's chapter is found here without doubt. A chapter that cannot
  be sent, such as one of a shared link, keeps the local place.
- Signing in, and a book coming into the library, weigh the openings that have not had
  their say: those made while signed out or while the book was outside the library. The
  newest is sent with its own time when the account's place is older, also when it is of
  the chapter the account is at, unless that chapter is finished: nothing holds it back as a
  reopening, because a place that arrives later can be older than it. Removing a book and Undo, with nothing opened in between, send nothing when the
  account has a place. So does a book that another device brings back.
  A claim that waits and is older than a place another device sent is dropped unsent: the
  service would not take it. An opening dated more than two minutes ahead of the clock, as
  by a wrong clock corrected since, does not stand over the account's place.
  An opening or reopening that had not been sent at sign-out counts too. Where the account
  has no place, an opening goes with its own time.
- An opening is a reread only if this device already showed the chapter as finished then.
  That is noted with each row of History (`sync_known_read`), also while signed out and for
  books outside the library. For an opening made signed out, a finish this device had heard
  of at sign-out counts too. A reread of the chapter the account is at is sent when the
  account's place is from before the chapter was finished, as inside the library.
- **A place from outside the library.** Sync says nothing of a book outside the library.
  When the book comes in, by hand, with Undo or from another device, the account's places are
  written over the ones here (`LibraryMirror.keepMoved` has its say first). An unfinished
  chapter keeps its place, and the place is sent with the time of the move, when the reader
  moved in it while the book was outside the library (`sync_places_outside`) and that came
  later than the account's last word on the chapter. Later counts, not further.
  - A chapter read to its end meanwhile goes as finished, with its first-read date, and with
    its place. That date has to be later than the account's last word too, and not one the
    account has of the chapter already: that is of an earlier finish. It goes by the
    service's clock like the time of the finish: a fast device wins over no later "unread". A
    mark by hand goes by its own request, and the place beside it. When the reader moved in the
    chapter again once the book was back, that place goes by itself, and the finish still goes
    with its own time.
  - A chapter another device finished that does not show as finished here keeps the account's
    place, the end if it was read to there: nobody read it again. That also holds when the
    finish arrives in the same sync as the book. Only when the book was added back here before
    this device heard of the finish is the place where the reader last was outside the library.
    The chapter stays finished either way.
  - A place that a backup brought is no move, and ends the note of one in that chapter
    (`placesRestored`).
  - When this device signed out after the noted move, and the chapter was opened again after
    the move, the place can be one from while it was signed out. Nobody knows when that was, so
    an unfinished chapter takes the account's place.
  - A move in the library that had not been collected when the book left counts as one made
    outside, with the time it was made.
  - Nothing made in Incognito: no move in it is noted, and a place whose last move was in it
    stays on the device, also when an earlier move was noted.
  - Nothing of a book the account does not know. It goes with the book, as at a first sync.

  `continue-sync-vectors-outside.json` in the tests has these cases.
- **A chapter read again outside the library.** A finished chapter keeps its place, and the
  place is sent, when all of this holds:
  1. This device has pulled all the account has.
  2. The chapter was opened here, already shown as finished, and its place was moved while
     the book was outside the library (`sync_places_outside`; not in Incognito, not signed out).
  3. Both came later than the account's last word on the chapter: the newest time of its
     record, so a mark or a name counts too. When that word is from this device and the account
     has a place, the move alone is enough. To reach the end once more also counts alone.
  4. Neither is dated more than two minutes ahead of the clock.

  It goes with its own time: the earlier of opening and move, or the move where that alone
  counts. In every other case the account's place is taken.

  **"Finished" is never sent over an "unread".** The place goes out without a mark, so a
  chapter that was marked unread since stays unread, at the new place. That also holds when it
  was read to its end once more. Only where the account has nothing under the chapter's address
  and an old number says "finished" does that go along, because a place alone would say the
  chapter is unread. It carries the time it was first said, so an "unread" from after that
  still wins, also one this device hears of later.

  For an EPUB, what the account
  says under an old number is a word on the chapter it belongs to. While it is in doubt which
  one that is, nothing is kept or sent. `continue-sync-vectors-reread.json` in the tests has
  these cases for every app.
- History keeps its dates and lines, and an open page never moves. Nothing is rewritten,
  so places that an earlier version ignored are followed again without a repair run.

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
- **Reopening a finished chapter** starts at the title, ignoring any saved end anchor (`startsOver`). A
  partial place in a read chapter still resumes there, including for read-aloud.
  Continue and percentages keep using the stored place and read mark.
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

When every chapter is unread and has zero effective progress, a newer unread mark
takes Continue back to the first unlocked chapter. The timestamp is optional. Without
one, or after another opening, the last opened chapter still wins. Android keeps the
local reset time in `continue_resets` and includes it in backups. It compares the latest
local or accepted unread time with the chosen opening on the same clock. A reset never
deletes a history entry or changes the last opened record.

A chapter title or number can advance the record stamp without changing the read
flag or progress fraction. When both stay the same, the store keeps their previous
service time in the local `sync_chapter_states.readingAt` column, including on a full
pull. A null value uses the wall time of the stored record. This gives existing rows
a baseline without rewriting them. The first snapshot of a chapter has only one
stamp, so a device cannot recover the times of earlier edits it never saw.

Android 1.0.6 saved a line as an item and a pixel offset. Until the reader moves,
Android can share the opening but has no percentage for that line. It compares the
local opening of this chapter with the stamp of the first record it saw with the
current percentage. A read or unread mark, first-read date, title or number can
change while that stamp stays the same. The store keeps it in
`sync_chapter_states.progressHlc` across pulls and restarts. Null uses the record stamp.
A changed percentage, including a return to zero, gets the new record stamp.
The book’s latest opening alone says nothing about movement within a chapter.
A move away and back to the same percentage between pulls is invisible.
Only a separate timestamp from the service could date that move or the percentage
on first sign-in exactly. Without a local opening time the account place wins.
Once the phone saves a new text place, the ordinary rules apply.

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

**On Android** two tables hold choices that belong to this device. Sign-out clears offers
and public requests. Legacy private marks stay on the device and in its backups.

| Table | A row |
| --- | --- |
| `kept_places` | The further place of a chapter (`fraction`), or that it was finished elsewhere (`fraction` null), and since when. The mirror writes it in the transaction of the record that arrives; a trigger removes it when the reader gets there. |
| `read_requests` | What someone asked for with "mark read" or "mark unread" on this device, and when, for a chapter that already looked that way. Without it, chapters another device had read, which this one had not heard of yet, came back as read after "Mark all as unread". When a mark arrives that says the opposite, the mirror answers once at the saved tap time and forgets the request. Only the service knows whether the other mark was later. The chapter timestamp can also be that of a scroll. It also forgets one from a time that has not come yet, made while the clock was wrong. |

A website restore writes fresh stamps in the same epoch. It wins over any mark
stamped at or before the restore. A request to keep a mark as it already looked
keeps the time of the tap through collection, splitting and retries. Only
`clock_ahead` can change its stamp. Sync pulls before sending such requests and
checks again after a failed push, even before trying a smaller batch. A push
whose answer was lost repeats with its original edits and token.

An epoch change requires a service recovery. The engine drops earlier unchanged
requests outside a frozen push and calls `SyncMirror.accountReset` before storing
the first record. Genuine edits stay. A cursor that is only too old keeps the
requests. Only a sync spanning the service interruption can have its check and
push on opposite sides of that recovery.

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

The reader and read-aloud use `ReadingPeriod` to decide whether input can be recorded.
Each change of the switch starts a new period. An accepted public write can finish.
A private scroll, a private speech callback or a stale callback from an earlier period
cannot start a write. The first new public input resumes recording. A private page
can use an existing place but does not register a writer, mark a chapter automatically
or change History, Last read, Continue or statistics. The database triggers in
`LibraryMirror.watchPrivately` also keep private progress and openings out of sync.

What the reader does on purpose by hand — including marking chapters read or unread (single or
bulk) — is saved and synced as always, even while Incognito is on. No new `onlyHere` marks are
created.

#### Private records from earlier versions

Legacy private marks left in `read_requests` (`onlyHere = 1`, or `2` when the chapter's first
read time is also private) by older versions or restored from older backups stay protected on
this device:

- The mirror leaves legacy `onlyHere` marks out of what it compares and sends: in normal sync,
  whole-list chapter marks, entering novels, first sync of an account, and queue rebuilds. They
  follow the chapter to another address, and to another source when the novel is moved there.
- News of the chapter from another device keeps a legacy private mark here and does not send it.
- Marking the chapter by hand (outside or inside Incognito), or reading it to its end outside
  Incognito, sends it with the time of that, replaces any legacy private `firstReadAt`, and
  removes the `onlyHere` row. The 30 days do not apply.
- Signing out keeps legacy `onlyHere` rows and no other `read_requests`.
- A backup still exports legacy `privateMark` and `privatePlace` fields (`BackupChapter`), and
  restoring an older backup restores those legacy private marks (`SyncIncognito.keepMark`) and
  places (`SyncIncognito.marking`) regardless of the current Incognito switch.
  A private first-read date stays private even if the chapter was already read here.
  A legacy private place stays on the device until normal reading changes that place.
  A pull can update the stored public place meanwhile without moving the reader.
- One row, in `sync_incognito`, tells the database triggers whether Incognito is on, and only
  `IncognitoWrites` sets it as the first statement of every transaction.

Incognito stays on until the reader turns it off, also when the app is closed, killed, updated or
crashes and when the phone restarts. The switch is a file in `noBackupFilesDir` (`IncognitoFile`):
on while it is there. `IncognitoManager` reads it while it is constructed, so everything that asks,
with or without a screen, gets the saved answer from the first moment; it never starts as "off" and
is corrected later. A file that cannot be looked at counts as on. Turning Incognito on takes effect
at once and is saved right after; if that fails it stays on for this process and is saved again
whenever the app is left. Turning it off is saved first and takes effect then; if that fails it
stays on. The file is written in the background only, and the last tap wins. The switch is in no
backup, does not sync, and signing out leaves it. Versions up to 418 ended Incognito at every
restart, so an update from one of them starts with it off. A screen that was open in Incognito lives
in the process only (`PrivateScreenMemory`), so a restart begins at the Library.

`IncognitoManagerTest`, `IncognitoRestartTest` (over a killed process), `PrivateMarksTest`, `SyncIncognitoTest`, `BackupRestoreMergeTest` and `ReadingStateTest` cover these.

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
- After another device changed or removed the PIN here, the PIN prompt and the setup say
  that it changed, until a PIN is set or accepted on this device. The flag is kept on the
  device, so it is said offline too. It says nothing else, and tries are not limited.
- A PIN from before (SHA-256) is checked as before, re-hashed with PBKDF2 at its next
  unlock and sent. A lock that sync brings first replaces it.
- Signing out clears the store's lock with the rest; which lock the PIN agreed with is
  kept per account, so the next account starts from its own.

Android backup format 2 includes optional shelf references (`ref` and `categoryRef`).
They distinguish same-name shelves within a file, even across devices. Without
references, ambiguous names go to a hidden shelf if present. Older readers ignore
the extra fields and still match by name alone, so update before restoring hidden
shelves whose names also occur on public shelves.

Android backups omit the PIN, biometric setting, account binding and pending changes.
An older backup can initialize an unset PIN with a complete lock. A PIN already on
the device wins. Without a PIN the restored hidden categories stay hidden. Set a PIN
in Hidden categories in Settings to reach them.

There is no lockout or cooldown after wrong PINs.

## Whole-list chapter marks, push cursor, and pull blocks

Optional protocol features are advertised by the service in `features` on every push and
pull response (`chapterMarks`, `pushCursor`, `blocks`, `actions`, `extensions`), stored per
account in `sync_state`, and cleared on sign-out. Features may appear or disappear at any
time. With no features, the engine uses the earlier single-edit protocol. One deliberate
ordering change protects another device's further place. A place or resume saved while a
push is in flight waits for a pull before it goes out, even on a service without features.
If a pull already finished after the save in this sync, the engine reuses that check.

- **Whole-list chapter marks (`chapterMarks`).** Call `SyncTransaction.queueChapterMarks`
  (or `SyncEngine.markChapters`) to mark chapters of one novel read or unread. Fewer than
  10 chapters (or whenever `features.chapterMarks` is false) queue single
  `PutChapterState` edits. Ten or more chapters split into `PutChapterMarks` outbox entries
  of at most 2,000 chapters and 900 KB per push body (trailing slices under 10 become single
  edits). Private (Incognito) marks never enter a list. Each list keeps queue order with
  single edits, survives restarts, and is dequeued only when the push answer contains
  `chapterMarks`. Large list answers settle in bounded 200-chapter transactions (using
  `withSettlingOutboxPosition` on intermediate chunks, dequeuing and advancing the cursor
  atomically with the final chunk). Differing `records`, `absent` positions (calling
  `SyncMirror.chapterAbsent` when no stored row exists), per-chapter `refused` entries,
  `pullNeeded` (recording unreturned affected chapters durably in `sync_pending_reconcile`
  and reconciling any empty-delta chapters strictly after the required follow-up pull
  completes via `SyncMirror.reconcileChapter`, so pre-pull cached rows never release a
  private Incognito mark), `"only if newer than what you hold"`, and `clock_ahead`
  re-stamping are handled without losing `firstReadAt` or action boundaries. Each sync round
  enforces an outbox high-water mark captured at `look()` so a place or resume arriving
  during settlement waits for the next round's pre-pull before pushing. On a validation
  error (`INVALID`) or when `features.chapterMarks` disappears, remaining chapters fall back
  to single `PutChapterState` edits in the list's place with its stamp. Android captures
  a bulk command and its chapters in the transaction that writes the marks. Each
  chapter belongs to at most one pending action. A later hand mark takes it out of
  the earlier one even when both asked for the same value. A repeated single taking
  over a list member keeps its own time and any real change still owed. An action
  shortened below ten still sends its remaining chapters as singles. Without
  `features.chapterMarks`, the original notes and requests drive the single edits.
  Unchanged-request outbox entries carry
  `requestEpoch` / `unchangedIndices` and are invalidated atomically on a real epoch reset
  (persisting the handled epoch on chunk 0 so retries never reset twice), while established
  devices carry `pullFirst` across interrupted forced full pulls.
- **Push cursor (`pushCursor`).** When a pull has already reached `upToDate`,
  `features.pushCursor` is true, and the store is not in a full pull, pushes carry the
  current `cursor`. A valid returned `cursor` in the same epoch that does not move backward
  advances the stored cursor and lets the engine skip the follow-up pull when the push had
  no repeats or refusals.
- **Pull blocks (`blocks`).** When `features.blocks` is true, pulls send `blocks=true` and
  unpack each returned `ChapterBlock` into `SyncRecord.ChapterState` and `SyncRecord.Deleted`
  records, writing large pages in bounded transactions and saving the cursor only on the
  final transaction so an interrupted page repeats safely. Multi-chunk full scans from a
  null cursor mark `scanDirty` on the first chunk so a retry after interruption bumps
  `generation` before storing the new snapshot and never leaves deleted rows behind.

## Extension repositories and installed extensions

Syncing extension repositories (`SyncRecord.Repo`) and installed extensions
(`SyncRecord.Source`) is an offer system controlled by a per-device switch
(`extensionsEnabled` on `SyncEngine` / `SyncRunner`). Nothing is fetched, added, trusted,
installed, or removed on any device without explicit user action.

- **Identity and URL screening (`SyncRepoUrls`).** A standalone ASCII parser classifies
  raw repository URLs without delegating to platform URI parsers: official Grimoire
  repositories map to `"official"` (never stored as a `RepoRecord`), public HTTPS `.json`
  URLs derive deterministic `rep_...` ids (exact lowercase `index.json` and `jar-index.json`
  in the same directory share one folder locator up to 2,000 bytes; every other filename is
  its own address), and non-public, non-ASCII, or malformed URLs stay local-only. Desktop
  Ed25519 keys are checked as canonical 44-character padded base64 decoding to 32 bytes.
- **Explicit `onlyIfMissing` and stripped removals.** `PutRepo` and `PutSource` always
  serialize `onlyIfMissing` (`true` for automatic first upload and missing-slot fills,
  `false` for reader actions including removals/uninstalls). A `PutRepo` never sends a name
  without a platform part (`android` or `desktop`). Removed repositories (`added = false`)
  and uninstalled extensions (`installed = false`) strip URLs, names, keys, `repoId`, and
  `lang`, keeping only identity and stamp. Cached rows in `sync_repos` and `sync_sources`
  replace on a newer server `seq` even when `hlc` is unchanged and never roll back from an
  older receipt. Both a stripped inactive record and a legacy tombstone prevent
  automatic first upload and offers. The latter keeps just identity, sequence and
  clock in `sync_extension_tombstones` until a newer record or a new snapshot replaces it.
- **Separate queues and retries.** The library reads only `sync_outbox`. Extension
  positions in `sync_extension_outbox` are local to that table. `sync_extension_attempt`
  stores the frozen cursor, split progress, failure, retry deadline and server hold. A reader
  action can interrupt a local delay. A wall-clock setback expires an impossible local
  deadline and restarts any explicit server hold from the corrected time. Ordinary network or
  response failures in that lane leave the request frozen, allow the incoming pull and
  return `SyncReport.extensionFailure` and `extensionRetryAtMillis`. Schedule a wake at
  the deadline while still accepting library changes. An adapter that writes its own
  transactions calls `signalLibraryWork()` after committing library or hidden-lock work.
  A stalled optional request can then yield while its frozen token survives. Account halts and service throttles
  are shared. `rejected` and `retryRejected()` apply to the library and lock. Terminal
  extension errors have their own `extensionRejected` count. A limit is a completed
  answer, available via `extensionLimitRefusals` on the report and after restart via
  `store.transaction { extensionLimitRefusals() }`. A new reader action or a confirmed
  live record clears the target's notice. Show it only inside Repositories.
- **Separate pushes, parent-live gate, and isolation.** Library edits always flush first.
  `PutRepo` and `PutSource` go in separate pushes of their own. Custom-repo extension
  installs wait until `sync_repos` confirms the parent repository live (`added = true`);
  `"official"` installs and orphan uninstalls need no live parent. Outbox coalescing keeps
  only the newest whole unsent action per source and, per repository, the newest removal
  ahead of the newest write per part after it (preserving original stamps and never
  creating a name-only write). An earlier reader name can require its original slot
  carrier. An optional automatic label on a superseded slot cannot become a later rename.
  In-flight requests stay frozen across `features.extensions`
  disappearing and returning; sign-out, account change, and turning the switch off
  invalidate the upload session, discard waiting extension edits, and ignore late replies.
  Persist the preference and await `onExtensionsSwitchChanged(false)` before completing
  OFF. Use `store.transaction { resetExtensionLane() }` when no engine is running.
  Call `engine.captureExtensionAction()` before a local transaction waits. A saved
  account works immediately on restart, including offline. In
  `store.transactionWithSql { sql, sync -> ... }`, write the local change through
  `sql` and call `ticket?.queue(sync) { queueRepoRemove(oldUrl) }` or the matching
  typed helper. Let `SessionAbortedException` and `SyncAccountException` roll back
  both writes. A first action initializes sync state offline in the same commit.
  For a compound action such as adding a repository and installing several extensions,
  use one ticket per edit in the same transaction. If a previously bound store was
  emptied, all these edits share a fresh device ID. The old engine refuses its next
  sync. Reopen for the same owner and send the saved work.
  A local-only address can return null and still commit the local change.
  Sign-out calls `invalidateExtensionSession()`, which ends the whole engine, then
  cancels and joins callers and clears the store. Use a new engine for the next account.
  Bind credentials to the owner. The engine checks the device and owner at each transaction,
  chunk, registration and dispatch, including after HTTP token refresh.
  A disconnected device can receive 403 `unauthenticated`. After at most one forced
  refresh, stop on `SIGNED_OUT` and keep the frozen queue while reauthenticating the
  same owner. An actual account change or explicit sign-out still requires cleanup.
  Per-mutation refusals (`quota_exceeded` for 50 repos / 500 sources, `not_found`,
  `extensions_disabled`, and extension `clock_ahead` estimation ticking against
  `extensionsAccepted`) never block library sync. Local stamp generation reserves
  counters 64,512 through 65,535 for extension clock corrections so an old library stamp
  cannot be reused. Ordinary counters roll over to the next millisecond at this boundary.
  The engine reserves corrected ticks in `extensionsAccepted` before sending in case a
  reply is lost. Retain the clock floor if reusing a device ID for the same account and
  installation after sign-out. Forced full pulls (`cursor_expired`) drop
  only never-sent automatic writes (`onlyIfMissing = true`) and keep reader actions and a
  completed `extensionsSeeded` flag intact.
- **First upload, missing-slot fills, and offers.** `SyncEngine.seedExtensionsAfterPull`
  runs after `SyncReport.completedPull` when enabled and `features.extensions` is true.
  An empty completed pull sets this flag. A cursor-only push leaves it false. First upload
  never sends removals or uninstalls and stays due until every queued automatic edit has an answer
  (limit refusals count as answers). The durable queue and `sync_extension_answers`
  resume the attempt across restart. A forced scan can rebuild never-sent work while
  retaining the answers. A skipped or completed seed never initiates a sync. First
  upload is suppressed along with
  `fillMissingPlatformSlots` after `suppressAutomaticExtensionUploads` (Desktop Replace)
  until the local switch is turned off and on again. Replace retires any frozen automatic
  upload. Reader edits from a mixed request keep their stamps and receive a fresh token.
  Both automatic paths skip conflicting or malformed Desktop pins across local aliases.
  A clock pause with queued work sets `unsent` and `hasPending()`. Schedule a later pull
  and use `hasActionableExtensionEdits(now)` for an immediate extension send.
  `ExtensionSyncReconciler.plan`
  computes deterministic two-stage offers (un-enrolled live custom repos as zero-fetch
  `Review` rows; already-enrolled enabled repos with exact URL and Desktop key match as
  `Direct` rows; official-before-foreign resolution against the enabled official catalog
  without altering installed origins).

- **Consent and account listings.** Use `AccountRemote.listAllExtensions()` to read
  every page before publishing a snapshot. On Android, extension and repository names,
  offers, reviews and dismissals are independent of hidden categories and their PIN.
  Pass `hiddenLocked = false` to the planner and `HiddenAccessState.UNLOCKED` to the
  consent checks. This does not unlock any book or category. Only a single extension
  from the enabled official repository can skip Review. Installation always needs a tap.
  Only include a catalog in the package map once it has loaded. Use
  `ExtensionConsentSnapshot.capture` and then `verifyFetch` before the first request.
  At confirmation
  freeze the approved package set with `forSelection`. Call `verify` against fresh
  inputs, the actual request address and the package set at dispatch. Advance the app's generation
  on account, switch and trust transitions. Supply the built-in address and pin
  for Official. A null snapshot or failed check ends the flow. Use `displayLabel()`
  for fallback names and `desktopKeyFingerprint(key)` for display. Always verify the
  signature with the full key and obtain local trust before installation.
- **Dismissed offers (Android).** `ExtensionSyncPreferences` keeps what the reader turned down
  with "Not on this device" (`local_extension_turned_down`) apart from what they removed on this
  device (`local_extension_removed`). Neither is offered again by itself. Account & sync lists only
  the first, with "Show again" for each one (`DismissedOffers.kt`), and under the same conditions as
  the offers. An entry is in the list only while "Show again" would bring an offer on the screen, so
  not while the catalogue of its repository is missing or the repository itself is dismissed; it stays
  stored and comes back to the list. "Show again" takes back that one dismissal, for the session it was
  shown in, and never a removal made since. Versions up to 418 kept both in one set: `AndroidExtensionLane.sortDismissals` sorts it
  once, after a complete pull with the switch on. What is still in the account was turned down, the
  rest was removed. Something removed here while the switch was off, or added again by another device
  before the update, is therefore listed as well.
- **Recent apps (Android 13 and later).** Opening hidden categories disables
  Android’s saved task screenshot for Grimoire before the unlock reaches the
  screens. Opening Recents directly from Grimoire with a swipe can still show
  the live page, including hidden titles. When another activity such as the
  installer or share sheet pauses Grimoire, Android
  can still show that activity in the picture. Grimoire covers its own page and
  open dialogs underneath it until Grimoire resumes. Anything sent to the share
  sheet can appear in the sheet itself. After a background lock, Grimoire
  allows its own picture again only after drawing the public page. Ordinary
  screenshots and Incognito are independent of this rule.
- **Open books on Android.** When hidden categories lock, an open hidden
  book’s source page and its in-app website close back to the library. A
  website opened from a hidden chapter closes back to the reader’s PIN
  prompt, including chapters opened from Updates, History or Downloads. A
  public book stays open. Opening a catalog page while already locked still
  shows the public listing. Imported books and the chapter reader still ask
  for the PIN before showing hidden content. Pages linked from a book follow
  its category, including an imported book’s linked Novel Updates series,
  recommendations, searches and websites. A migration preview also checks
  the original book. Update problems associates a website with the book
  whose address was selected. Opening another book starts a new check.
  Independent searches and bookmarks remain available.
- **When hidden categories lock (Android).** At once when the screen turns off, whether the app is
  on screen or in the background. `MainActivity.onPause` and the screen-off broadcast both tell
  `HiddenRelock`, after the page saved its reading place; the window stays covered until the locked
  page is composed. Switching apps and Home have 30 s. Read aloud and downloads carry on.
- **On the way to Android's "Install unknown apps" (Android).** `HiddenRelock` locks hidden
  categories 30 s after the app was left. If Android does not let the app install yet, installing from
  an offer has up to 120 s from the moment the app opens the installer. That time ends early when the app is on screen again, the installer
  answers, or the reader goes to the home screen or the recent apps. The 30 s
  count from the first sign of leaving. The screen turning off ends it and locks. Leaving at second 105 still has the usual 30 s.

## Storage

`SqlSyncStore` keeps sync in tables of its own and does not touch the app's tables.

| Table | Holds |
| --- | --- |
| `sync_state` | One row: account, device id, cursor, "full pull under way", generation, upgrade/forced-scan `pullFirst`, `previousCursor`, and `scanDirty` tracking, advertised service `features`, extension seeding/suppression state (`extensionsSeeded`, `extensionsSeedInFlight`, `extensionsAccepted`, `extensionsSeedSuppressed`, `extensionsActive`), and the stamps and times new edits are stamped from. |
| `sync_outbox` | The library queue. One row for each edit: its position, its record, the edit as text, its stamp, the bound it can be re-stamped from (`notBefore`), its queued wall time (`queuedWallMillis`), unchanged-request origin tracking (`requestEpoch`, `unchangedIndices`), the token of its push, whole-list fallback slice state (`fallback`, `batchStart`, `batchSize`), and any refusal (`rejection`, `rejectionDetail`, `rejectionQuotaCode`). A position is never used twice. |
| `sync_pending_reconcile` | Chapters affected by a `pullNeeded` whole-list answer awaiting post-pull reconciliation via `SyncMirror.reconcileChapter` after the required pull completes. |
| `sync_extension_outbox`, `sync_extension_attempt`, `sync_extension_answers` | Optional uploads, current attempt and terminal responses. |
| `sync_extension_tombstones` | Legacy repo and source deletion markers in the account snapshot. |
| `sync_novels`, `sync_categories`, `sync_chapter_states`, `sync_resumes`, `sync_repos`, `sync_sources` | Each record as the service returned it, with the generation it was confirmed under. Non-identity columns on `sync_repos` and `sync_sources` allow `NULL` for stripped removed/uninstalled entries. |
| `sync_hidden_lock`, `sync_hidden_lock_outbox` | One row each: the account's hidden-categories lock as the service returned it, and this device's pending lock with its token, `notBefore` and refusal. |

A queued edit and a stamp are stored as text. The text of an edit carries a format
number, and a version that does not know the number refuses to read it. The SQL
stays within SQLite 3.18, the oldest version the Android app runs on.

A platform runs `SyncSchema.statements` in the migration that adds sync, and when it
creates a new database. The statements create what is missing and change nothing
that exists. A database that has sync from an older version runs `SyncSchema.upgrade`
in its migration. It creates any missing tables (`sync_resumes`, `sync_hidden_lock`,
`sync_hidden_lock_outbox`, `sync_repos`, `sync_sources` and the four `sync_extension_*` tables),
adds every missing column to
`sync_chapter_states`, `sync_novels`, `sync_state`, and `sync_outbox`, and keeps every
existing row and queued edit. Because older versions passed over records from newer
features, `SyncSchema.upgrade` schedules one full pull when upgrading from an earlier
schema (never repeating on subsequent calls), preserving `previousCursor` so an account
restore before the upgrade still triggers `accountReset` and marking previously settled
devices `pullFirst` so waiting places or resumes look before pushing after any unanswered
request settles. It is safe to run again after an interrupted migration or interrupted full pull.

Desktop must run `SyncSchema.upgrade(sql)` in a transaction on each existing sync
database before using the updated store, including databases already using the
0.9.0 schema. New files use `SyncSchema.statements`. Adding `readingAt` or `progressHlc`
alone does not schedule a full pull. Android runs the upgrade in Room migration
43 to 44 and adds `progressHlc` on open for databases already at 44 through 46.

**No downgrade compatibility:** once upgraded to Android database version 43 (or the
corresponding Desktop schema using `reading-core` 0.9.0), older versions of the apps cannot
open the upgraded database.

On a complete account reset, `SyncStore.clear()` clears every table listed in
`SyncSchema.TABLES` in one transaction without invoking `SyncMirror` hooks.
For initial seeding of large libraries, `SyncStore.queueChunked` /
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
author, the chapter titles and known word counts match, the app also compares
any text still on the device against the current or earlier parser output. If a
chapter differs, both books stay. Otherwise the book takes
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

The Book Locker can keep the original file of an import or a source EPUB so another
device can download it. `LocalBooks`, `BookLocker.kt` and `HttpBookLocker` in
`reading-core` hold the rules; the Android app drives them from `BookLockerSync`.

**Identity.** A local book is synced under source id `-1` (Android stores it under 0
and maps it). Its URL is `<format>:sha256:<64 lowercase hex>`, with format `epub` or
`txt`, and its novel id is `SyncIds.novelId(-1, url)`. An import with an older key stays on the device.

A source EPUB keeps its positive source id, source URL and existing chapter URLs.
An identical import remains a separate novel. Android stores the original under a
random name, `files/books/source-<uuid>.epub`, and only its row in `novel_files` knows the
name (`storedAs`): a source can change its id or a book its address, and the file stays where
it is. The clean-up deletes only names of this form that no row stores. The row also records
the edition and the automatic save choice at download time.
The switch defaults to off on each device. Changing it leaves earlier downloads
alone. Its row, and its place in the settings search, exist once the service sent
`features.sourceBookFiles`, and always while it is on (`showSaveSourceBooks`). Turning it on needs a
known usage and a library that syncs; turning it off needs nothing. Signed-out downloads stay local. Pending uploads belong to one account.
The download uses the locally signed-in account even while sync is finding its server.
Once the reader confirms sign-out, new downloads stay local, including while sign-out
waits for discovery or needs to finish on restart. If the sign-out marker cannot be
created, the app reports the failure and offers another attempt. Discovery waits for
the write result so that sync can continue for the active session if the write failed.
Only then can new downloads use that account again.
A locked hidden shelf and books outside the library are skipped. The Android
adapter checks account, per-book permission, shelf, membership, local edition,
removal receipt and feature at preparation, immediately before PUT and again
before queuing and dispatching the edit. Use `BookLockerRemote.uploadIfAllowed`:
it asks before the preparation request, which already names the book, and again before
the bytes. A null result means stop without queuing an edit.
The details of a file go in a push of their own, because taking them back releases the token of that push.
Another edit in it could have arrived already, and sent again it would lift an old choice made after it. An
app must queue them as an edit with nothing else in it.
The optional `SyncEngine.sourceFileConsent` constructor argument answers for the file of
a push, also on replay and after token refresh. Its answer, a `SourceFileConsent`,
has a check that does not suspend (`holds`), which runs directly before the request leaves: when
the shelf was locked, the book removed, its permission taken back or the account left since the look,
the app is asked again. On Android the same look, in a transaction that blocks (`SyncSqlDatabase.transactionNow`),
answers for all of these. One permission is good for one request: `SyncHttpRequest.once` tells the
transport that the HTTP client may not repeat it. After five changes the file waits for the next sync. A refusal strips only the
file and releases its batch token. Other fields of the edit remain queued. An eligible book can
be offered again after the shelf is unlocked. Download and removal requests name only what the
cloud has already, so they need no consent.

The latest sync response must include `features.sourceBookFiles = true` to start
a source upload or send its attachment. A missing flag turns off both. Existing
files can still be downloaded and removed. An older download without its original
stays readable and can be exported or downloaded again from its source.

**The file on the record.** A novel record may carry `file`: `sha256`, `size`
(1..100,000,000 bytes), `format`, `mediaType` and an optional `fileName` (folders,
control characters and runs of whitespace removed, at most 500 characters). The
record syncs like any other: title, category, chapter states and resumes need no
file. `LibraryMirror` never sends `file`. Only the uploader does, after the file is
stored, and it reads size and hash from the bytes again, so a device never restates
another size or format for a hash (the service refuses that as `invalid_file`).

**Upload.** For each eligible import or chosen source EPUB in the library whose record has no file:

1. `GET /v1/account` says whether the locker is on.
2. `POST /v1/books/upload` with the novel id, hash, size, format, media type and name.
   Only source uploads also send `sourceId` and `novelUrl` together.
   The answer is `exists` (the account already has these bytes, even if the locker is at
   its limit), `402` if the file would exceed storage, or an upload address with the
   headers it requires.
3. The file is sent with exactly those headers in one `PUT`, without the account's
   token. The address must be HTTPS (plain HTTP only when the service itself is a
   local build).
4. A `putNovel` with `file` is queued and pushed in the same sync.

A refused upload with `bookStorageLimitBytes = 0` pauses sync. The file stays here
and the upload choice stays with its account. If automatic saving is on, new downloads
during the pause also wait for that account's next successful sync after renewal.
Only books waiting for upload
show the pause on their card. A book kept on this device by choice keeps its
usual actions. A positive limit still gives the usual storage-full message.
An old storage refusal stops blocking attempts when the plan or allowance changes.
A pause does not block reading local books, downloading existing files or
removing them from the locker.

**Competing editions.** Even an applied edit may have won only on other fields.
Compare the returned hash, size and format. For a different edition the engine
reports a `BookFileConflict` and refreshes the mirror. Keep the local edition and
stop uploading it. Only after the reader deletes this download can Continue fetch
the cloud edition, as described under "Another edition".

**Refusals.** Retry a missing source object once across restarts. A refusal leaves the device
copy intact. An answer of the store that is no success, whichever it is, takes back no choice: a
source file goes again with the next sync, and nothing repeats the request before that. An import still waits for a manual retry or restart. Even with no
remaining capacity an enabled locker may already have an import’s bytes.
`SyncRemoteException.report` carries settled file answers when the subsequent
pull fails. Consume these just as on a successful sync. Transfer errors identify
only the host and never echo the signed address or a response message.
The service refuses a file on its own: `rejected` with reason
`id_mismatch` and detail `invalid_file`, `file_missing`, `file_blocked` or
`book_locker_unavailable`, or `quota_exceeded` with detail `book_storage`. The engine
then drops `file` from the edit and sends the rest again, so a refused file holds back
nothing else, and reports it in `SyncReport.fileRefusals`. The same transaction calls
`SyncMirror.fileRefused`, where Android remembers the answer: the app can be closed before the report arrives. Typed errors of the upload
and download calls: `402` storage exceeded (`BookStorageExceededException`, `PlanLimitException` with `reason: book_storage`, `ServiceQuotaExceededException` with `quotaCode: book_storage`, or bare `402` on upload only), `403` blocked, `404` not found, `503`
locker unavailable.

**Download.** `GET /v1/books/{novelId}/download` returns an address, its expiry and
the file. The bytes stream to a temporary file beside the target; the length must not
pass the stated size, and size and hash must match before the file is moved into place.
The book is then imported from it as if the user had opened the file, keeping its
title and reading state.

**By itself.** With "Download Book Locker books automatically" on, which it is unless somebody turns it off on this
device, every book of the library whose file the Book Locker holds comes by itself when this device has nothing of it:
no file, no chapter's text, no mark of a deletion. A book that is here in any way is never repaired, replaced or changed;
that takes a tap. Chapters of web novels never come. `BookFetchRule` and `BookFetchQueue` in `:reading-core` say which book is next, when there is room and
how long something waits after a failure, for Android and Desktop; both apps check the rule against
`book-fetch-cases.json` in its resources. An app gives the queue a `BookFetchShelf`, which needs nothing of Android. Here
that is `LockerShelf` (the tables), and `LockerDownloads` runs it with WorkManager.

One question decides, `MissingBook.find`: the same account with its complete library, this very file in the record, in the
library on both sides, no deletion, nothing here, and a category that is known. It chooses the book, comes again before the
request, and a last time in the transaction that stores the book (`BookImporter.importByItself`), under the lock of the files.
If the answer changed, the download is thrown away and the queue chooses again. The last time is also for a transfer that a
tap took over, and for one whose run was stopped: reading a book can be cancelled, only the short storing step cannot. The
chapters of an import are stored before its file takes its place: closed in between, the app has a book that opens, and its original comes with a tap.

- *Order*: newest first, by the later of when the book was read last on any device and the stamp of its record; then by sync id. It is
  worked out again before each book. One automatic transfer at a time, at least 250 ms apart.
- *When*: after each sync, also one that failed if the library was complete before, on an unmetered network, with the
  battery neither low nor in battery saver. The network is looked at again right before each of the two requests, and a run
  ends with its call when Wi-Fi goes. About every 12 hours the
  system wakes a closed app to look; a new process begins with its ordinary sync, which can also send what waits. A run
  begins nothing new after 4 minutes, and the next run goes on, because the system ends a run after 10. Without a Book
  Locker in the account nothing is scheduled.
- *Start*: after a wait at random of up to a minute on a new device, and of up to an hour after the update that brought this.
- *Space*: 1 GB and three times the size of the file have to be free. Otherwise all automatic downloads stop until a
  later sync or start finds room, and the switch says so. While hidden categories are locked, it says so only if a book that can
  be seen waits.
- *Hidden and locked*: these books come too. No screen, notification or log names one. A book whose category a later page
  of the pull can still bring waits for that page, as it could be a hidden one.
- *By hand*: a tap always works at once, on any network. Is that very book on its way by itself, the tap takes the
  transfer over (`BookLockerSync.takeOver`). If the record of a source book names another file by the end, that one is fetched.
  If the Book Locker answers with another file than the one asked for, the tap fails like any download by hand, and the next one gets it.
- *Several books at once*: the list is that of the tap. At its turn, a book that can be read by now, or that was deleted here
  since the tap, is left alone (`CloudBooks`). Text that can be read is replaced only from the page of that one book.
- *Stopping*: the switch and a sign-out end the running automatic transfer and all that wait. What came stays. A transfer that
  a tap took over is one by hand: the switch does not end it, a sign-out does.
- *Left alone*: `lastUpdated` of the book, History and Updates. A title stays, unless none was known: then the book takes that
  of its file. The library keeps its order, but sorting by chapter counts follows the real counts once they are here. Where the account was
  reading before the file came is for Continue only (`LockerMarks.isOldNews`); what is read after that counts as ever.

`locker_marks` is a table outside Room, made when the database opens (`LockerMarks`). It remembers what the reader deleted here with
"Delete download", by the sync id of the book and the hash of the file, without the account: the file that was here and the one the Book
Locker had, also when the question before the deletion named another one. It is written in the transaction that deletes the
text. The original of an import goes after it: if the app is closed in between, the next start deletes it
(`BookFileStore.reclaim`). When the record was not known to be fresh, the next pull that runs to its end names the file. If
the account has no file of the book, the mark waits for one that has. The mark outlives the switch, a sign-out, another account and the book leaving the library. It
ends with a download or an import by hand, also when that fails, and says nothing of another file. A new database begins
with the table. One without it is from before automatic downloads: its source books with chapters, and with neither file nor
text, in the library or not, were deleted there and stay away: for the file of the record if that is known, and for the one
that the first complete pull names, as the record can be older than the deletion. The same table holds the waits, which end in the transaction that signs out:

| What happened | What waits |
| --- | --- |
| No network | Nothing: the next run begins when one is back |
| 429, 5xx, no answer | All: `Retry-After`, or 2 seconds, doubled up to 5 minutes, varied at random |
| 503, no Book Locker storage | All, for 15 minutes at least |
| 401, the account or the device refused | All, until a sync succeeds |
| 404, blocked | This book, until its record changes |
| Not the file of the record | This book: once more after a sync, then after 1 hour, 1 day and 7 days |
| Ended by the system's time limit | This book: 1 hour, 1 day, 7 days |
| The right file, and no book that can be read | This book, until there is another file |

Only a file that was wrong twice, or that cannot be read, is told on the page of the book.

"Delete download" of an import is offered while the Book Locker gives a fresh answer that it holds the same file. Chapters,
marks and the place stay, and the text is filled in again when the file comes back. If it is not deleted, the app says so, with
the reason when the Book Locker lacks the file, holds another one, or cannot be reached.

The page of an import without text here says in one sentence that the book is not on this device (`bookNotHere`). Signed
out it offers to sign in or to import the file; signed in, and with the account's whole library here, a record without a
file asks for the file. Before that, the page waits for the rest of the library. Why a download or an import failed takes the
place of the sentence, with "Download" where the same file can still come and "Import file" where it cannot. The file of this
very book is stored without a question and keeps its marks and places; any other file is an import as from the library
(`BookImportFlow`). Its preview closes when hidden categories lock, whatever the file is, there and in the library.

**One call is one request.** A `BookFileTransport` sends exactly one request for each call, whatever
the store answers: no connecting again, no following of `Retry-After`, no body sent twice. An upload
is not repeated before the next sync. A download is asked for once more, with a new address, after a 403 of the store
only, and only when everything that was checked before the first request still holds. One that a person asked for is
also repeated after a connection fault.

**Remove from cloud.** `DELETE /v1/books/{novelId}/file` removes the stored file and
clears `file` on the record. The book and its copy on each device stay. `book_locker_files`
remembers, per account, which books this device saw with a file in the cloud: a device that
deleted the file, or that saw it in the cloud and later sees `file` cleared, marks it kept
local and does not upload it again until a person asks (`uploadAgain`). The wire contract
carries no server-side removal tombstone (deleting only clears `file` to `null`), so a
device that never observed the prior cloud copy — such as a new install or an offline device
that never synced while the file was in the cloud — cannot distinguish a removed file from
one that was never uploaded, and uploads its copy.

Source removal includes `expectedSha256` from the displayed edition. On HTTP 409
`file_changed`, dismiss the question and refresh. Deleting a download keeps the
chapter rows, read marks, history and any cloud copy. After cloud removal,
a new download stays local even with automatic saving enabled until a manual
upload. A deletion receipt supersedes an older mirror for both the library
badge and the book page. Asking to upload again keeps that receipt until
a newer attachment arrives. A device download can be deleted without the last-copy
warning only after a fresh download authorization for the identical edition and
a second check of the account, revision and local edition at commit time.

**Another edition.** A chapter of a source EPUB has the address `epub:sha256:<hash of the file>/<href>`, as a
chapter of an import has, from the shared list in `:reading-core` ([epub-chapters.md](epub-chapters.md)). Another
file of the book has other addresses, so two editions share where the book is resumed, by title, and no marks.

Up to beta 425 the address was `<novel>/<index>`, the position in the file, and Android and Desktop counted
differently. See "Old chapter numbers" below. A book whose file is damaged, too large or gone keeps these numbers, and
what is said below about one address for two chapters is about such books and such devices.

A reader gets the file of the source again with "Download EPUB again" in the menu of the book page,
offered while the source is installed and the original is here. The old file goes only once the new one
is stored with its chapters: a download that fails or is left changes nothing. The Book Locker keeps the
file it has, also with automatic saving on. The card then offers to remove that one, and after it to
upload this one.

*When a device takes another file*, what was read moves once, in the transaction of the import, to
the same chapters of the new file (`matchEdition`, `SourceEdition`). A chapter is the same one

1. with the same address, or the same text: its letters and digits, without case, spaces and punctuation, and where these
   do not tell, its pictures by their bytes;
2. or with a title, in full length, that only it has on both sides. A title that only counts
   ("Chapter 7", "7", "VII") proves nothing, and neither do two titles that disagree. The same text
   outweighs a title;
3. or where it was, when no chapter was found at another position and every title still stands where it
   stood. The file is the same list then, perhaps corrected and longer at the end. When a title is gone,
   this holds only for the chapters before one that was found where it was.

A chapter in doubt, or gone from the file, keeps its row, mark and place on this device only: its
address becomes `absent:<uuid>`, it has `listed = 0`, no list, count, "next chapter" or Continue has
it, and it is never sent. Its history entry opens the book page. It comes back when a later file has the
chapter. One that nobody read is deleted. `source_chapter_identities` holds what a chapter is known by,
also once its text is deleted.

What moved is sent once, as complete records (read mark, place, title, number). Addresses that now
belong to another chapter get no reset. Edits that wait under the old address of such a chapter and belong to no
push yet are taken back in the same transaction (`LibraryMirror.withdraw`): a chapter that is still listed goes
out under its new address, one that is not stays here. An opening that waits takes the new address, title and number
of its chapter. A push that was made already stays as it is, with its token
and all of its edits, and is repeated like that, because it may have arrived. A mark in it arrives at the old
address with the title of its chapter, and devices with another chapter there leave it alone. What counts now
follows, at the new address. A long list that goes out in parts is one edit: once a part of it was sent, the rest
goes out as it was too, also for a chapter the file does not have any more.

*The last thing a reader did counts*, whichever edition it was done in. That a mark moved is no decision, so
a moved mark keeps the time of the reader's own action (the `decided` line in `source_chapter_identities`)
and is sent with it (`SyncTransaction.queueAt`). Before that, the pull that comes first also looks at the
record at the old address: a later decision there about this chapter is taken. The same goes for a later one
at the new address. One from here that is later stays and is sent. "Unread" is a decision only where somebody
once read the chapter.

*Receiving.* Records carry the chapter's title. Android does not apply a chapter mark, place or resume
whose title is not one of the chapter at that address, and it does not count for Continue. Titles are
compared cut as sync cuts them, with both names the file gives (the one from the contents and the one
of the present rule); for a download from an earlier version also with the headings in its stored text.
What was stored of an address before another chapter took it is known by its stamp and does not count
either, even with the same title. A record without a title counts by its address, as before. Continue
alone may still follow such a resume: when exactly one chapter here has its title, and the title is more
than a number, it opens that chapter, and the button says the number the chapter has here.

*Sending.* Before an edit of such a chapter goes out, the engine pulls (`SyncMirror.looksFirst`), also
when nothing was pulled yet. When the record at the address is of another chapter, the edit states read
mark, place, title and number together, with a stamp after that record, so nothing of the other chapter
stays under its title. With the same title it says what changed, as for any other chapter: a complete edit
would take back what another device finished in between.

Nothing is sent only because another device has another edition. But its record can have replaced one
from here. Once that chapter has a newer record at the address it has in the file here, the old record says
nothing any more, and what was read here at its address is sent again: once for a chapter and edition, so
devices never answer each other for ever. A device that takes a file does the same for a chapter that stays
where it is.

*Old chapter numbers.* `SourceBookMover` gives the chapters of each source EPUB their lasting addresses once, soon
after the start of the app or when the book is opened before that, and a file that comes back does it too. All of a book
moves in one transaction, or nothing does. `epub_numbers` keeps what the numbers of both apps mean; a book with a row there
has moved. Its marks, places and openings go out at the new addresses with the times they were made. A later record of
another device that this one has not followed yet lends its time to nothing that waits here: it is read after the move and wins. That a chapter is
unread, or has no place, goes out only when the reader did that: another device can have said more under the old number.

What the account holds under a number is read by `Pass.readNumbers` after each pull that brings some, after the move, and when
the book comes into the library: `SourceChapters.chapterAt` says which chapter is meant, and a later mark or place there
goes to it and to its own record. A number is never written. When two chapters can be meant, only the app that made
the record says which: the sync asks the account's list of devices for it once (`NumberWriters`, `sync_devices`). Until
then nothing is changed. Continue is read the same way (`SourceChapters.here`). While the account's place is in doubt, this device
passes on no place of its own for the book: what it had from the account stays there under its number (`resumesFollow`),
and an opening made here waits as a reopening does (`reconcileResumes`). Until that sync Continue shows what it showed
before the move, or what was opened here since. History gets the right chapter with the answer.
A line of History that was cleared stays cleared: the account's place is listed again only when it
is newer than the one that was listed.

A mark that is on this device already and may have come from another chapter of the other app is in doubt:
`numbered_marks` has it, it stays on the device, and is neither sent nor in a backup until the reader marks or reads the
chapter, also when the book is stored again or comes in another edition. A backup answers it with another mark or place, or
with any public one under the lasting address of the chapter, since a backup has nothing that is in doubt. The same mark or
place under an old number is no answer (`keepingDoubt`). The same table holds that a backup of this app brought a mark while the book has not moved. A page that the old list
did not have counts as read when the reader was past it. It is marked like a page read in Incognito, with the time -1, for this
device alone, and in no backup. Once nothing else of the book is read, it is not read any more either (a trigger on
`chapters`), so that it never makes a book count as begun.

*Backup.* A mark from a backup goes onto a downloaded chapter by the same comparison, or by its old number and the app
the backup is from (`appVersionName`), or onto the only listed one with its title when that is more than a number: one row,
with the later mark and the further place. What does not fit is kept beside the list. While the book is still at its old
numbers, a chapter that the computer numbered has the address `absent:computer/<number>/<uuid>`: it is never sent, and goes to
its chapter once the file says which one that is. It is listed only when nothing else of the book is here. Chapters of a website
can end in a number too: they are left as they are, by what the installed source has, or without it unless they are numbered
exactly as the apps did it (`isNumberedEpub`).

Known limits: two editions with the same title at the same number cannot be told apart by a record; a
mark that a device with another edition overwrote in the cloud stays only on the device that made it while
that device keeps its edition, and for good when the chapter that replaced it is not in the new file or its
title only counts; a chapter whose title and text both changed is a new one, unless the device saw them
change one after the other; between the pull and the push another device can still get in between. A push that
got lost on its way is repeated later without another look. When a device with another edition wrote something at
the same address meanwhile, the record can then have the title of one chapter and a place or mark of both.

Where the records cannot tell which decision was the last (`SourceEditionDevicesTest` leaves out exactly these):

- A mark that goes to an address with a later record of another chapter needs a time after that record. It can
  then look newer than a decision another device made before that time.
- A record has one time for mark and place together. When somebody read on in a chapter after it was marked,
  the mark counts from then once it moves. The same when the mark is said again with a new place, at an address
  that had a record of another chapter.
- The service keeps the earliest first read date of an address, whichever chapter that was of. "Unread" there
  can look like a decision although nobody read the chapter that is there now.

Where a book is resumed is found by address and title. When a chapter whose opening was sent already gets another
address and another title in one new file, that opening keeps the old ones. A device that has only the new file then
offers no Continue from it until a chapter is opened again.

A device that goes back to an earlier file, in which a chapter has both another title and another text, lists
the row it kept of that one again, with the mark it had then.

Clearing files does not make a
partially read novel eligible for browse pruning. Startup discards abandoned
transfers and unowned originals only after reading the database successfully,
excluding destinations already reserved in this run.

**On screen.** A source EPUB in the locker opens with Start or Continue. The page
can be left during a download without opening the reader later. If the opening
was already finished and the next chapter is unknown, the button says Continue
until the book arrives. A missing cloud copy releases the source download action.
The novel page of a synced local book shows whether its file is in the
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
| Push | `POST /v1/sync/push` with the client token, the device id, optional `cursor`, and edits, `hiddenLock`, or `chapterMarks` |
| Pull | `GET /v1/sync/changes` with `deviceId`, `cursor`, `maxResults`, and optional `blocks=true` |
| Account summary | `GET /v1/account` -> `AccountSummary` (including optional `usage.repos`, Book Locker storage and `entitlements.devices`) |
| List extensions | `GET /v1/extensions` with optional `nextToken` and `maxResults` across both kinds -> `AccountExtensions(repos, sources, hasHiddenContent, nextToken)` |
| List devices | `GET /v1/devices` with `maxResults` (1..100) and optional `nextToken` -> `DeviceListPage` |
| Delete device | `DELETE /v1/devices/{deviceId}` (204, idempotent) |
| Delete account | `DELETE /v1/account` (2xx, idempotent) |
| Bootstrap | `GET /v1/bootstrap` -> `SyncBootstrap(homeRegion, apiUrl, wsUrl)` (`HttpCellRemote`) |
| WebSocket ticket | `POST /v1/ws-ticket` with `{"deviceId"}` -> `WsTicket(wsUrl, ticket, expiresAt)` (`HttpCellRemote`) |

`exportAccount(syncRemote, deviceId, pageSize = 500)` paginates `syncRemote.pull`
from `cursor = null` until `upToDate`, deduplicates and applies tombstones seen
mid-export, and serializes a deterministic v1 JSON bundle (`formatVersion`,
`exportedAt`, `records: { categories, novels, chapterStates, resumes, repos?, sources? }`)
sorted by record id. Chapter states and resumes have their labels; `repos` and `sources`
are included when present.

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
store's tables and two more (`LibrarySyncSchema`), and versions 38 (labels and resumes),
39 (the hidden-categories lock), 40 (Book Locker file columns on `sync_novels`), and 43
(whole-list chapter marks, service features, and extension repository/source sync tables
`sync_repos` and `sync_sources`) run `SyncSchema.upgrade`. These tables are outside
Room's entities. Version 43 also renews installed capture triggers in the migration
transaction. Version 44 adds the Room entity `novel_files` and changes
`book_locker_files` to use (account, novelId), deriving each sync id from the
old import URL even when signed out. Older versions cannot open a version 44 database.

| Table | Holds |
| --- | --- |
| `sync_changes` | Notes of what the app changed: which row, which field, and when. A source of 0 in the note of a place: a backup brought it. |
| `sync_category_rows` | The sync id of each category row. A category's row id differs between devices. |
| `sync_mark_actions`, `sync_mark_action_chapters` | Pending command, time, epoch, range of covered notes and the chapters it still owns. Each chapter records whether it really changed. |
| `sync_removed_novels` | The local and sync ids of previously mirrored books that left the library. |
| `sync_known_read` | For each row of `reading_history`, whether the chapter showed as finished when it was opened. Its triggers (`sync_known_read_noted`, and `sync_known_read_gone` for a deleted row) stay when the device signs out. |
| `sync_open_moves` | The queued edits that move a book into the open at a sign-in to the same account, by their place in the queue, each with the hidden category the account was last known to have the book in. Empty once the first pull is complete; the table goes at sign-out. |
| `sync_places_outside` | When the reader last moved in a chapter while its book was outside the library, or in the library when the book left before that was collected. Emptied for a book once it came in, and when the library goes to another account. |
| `sync_taken_back` | For chapters of source EPUBs, when the record of one went from finished to unread without a first-read date, and when from a place in it to its start. Emptied when the library goes to another account. |
| `sync_unread_here` | When the reader marked a chapter unread that is unread since. Its trigger (`sync_known_read_over`) stays when the device signs out. What sync writes is not in it. Emptied when the library goes to another account. |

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
  `sync_incognito_progress` as a second lock so that progress never fills a gap later either. Each
  transaction that writes begins by setting that row (`IncognitoWrites`). Manual read/unread marks
  made in incognito are sent like any other, while legacy `onlyHere` marks from older versions stay
  on this device (see [What is read in incognito](#what-is-read-in-incognito)). A novel that enters
  the library sends the last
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
  and a resume from this device's history (the backfill above, or a novel that enters the
  library) are sent only once sync holds all the account has: after the first full pull
  ends. Until then their notes (`backfill`) stay, and the runner syncs once more right
  after that pull. Places do not wait: they go with their own time, see the first sync.

**From the app to sync.** `LibraryMirror.install` adds triggers named
`sync_capture_*`. Each one appends a note to `sync_changes` when a synced value
changes, in the transaction of the change. Migration renews these triggers only
where capture was already installed. A device that has never synced keeps none. The reader saves its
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
after they arrive. When a previously mirrored novel leaves the library, `LibraryMirror`
records `(novelId, syncId)` in `sync_removed_novels` so that re-adding it locally or
bringing it back via an account restore replays stored category, rating, overrides,
chapter states (applying accepted places in either direction with `PlaceRule` offers,
checkpoint cleanup only on change, active-reader deferral, and private guards), and
resume instead of treating stale pre-removal local values as fresh choices (while explicit
edits made on the way in, first-time imports, and chapter-address moves keep their own
rules). When the account has no record for a chapter, the places and marks the reader
saved on this phone before removing the book come back with it.
Both upgrade from beta 416 and sign-in to the same account on the same
installation recover this history from the saved removed membership. A new account
starts without that history. Only chapters of a novel in the library on
this device are written. A category sync has not heard of is sent the moment a
novel needs its id.

**Before a removal**, sync queues explicit changes to category, rating and custom
title or author at their own times, then queues the removal. A new category goes
first. A receiving device applies the category even while the book is out of the
library, so Undo and History respect the lock. If the category is missing, a new
or returning book waits for it until the end of the pull. A category still
absent then counts as deleted. A choice made between two removals goes even
when the account still has the book as removed. A private category chosen on
this device before its first sync also protects History outside the library.
When a removed book has no local row, Browse and file imports check for a
known hidden category in the transaction that creates the row. This includes
a missing row after clearing browse data while signed out, even if the saved
account still lists the book. Undo checks every book before restoring membership.
A backup keeps a book hidden if it was private in the backup, locally or in
the account. A missing category rolls back the whole restore before waiting
for the next page, so even the first committed rows respect the lock.

**A refused edit** stays out of the values sync counts as known. The row follows
the next record, except that a refused move into hiding protects the private
category until retry. An incoming hidden category takes effect at once, even if
a move out still awaits its answer. A category accepted without the initial add
can leave a record at membership revision zero. It cannot undo that add here
or clear choices waiting with it. The edit stays queued for
`SyncEngine.retryRejected`. When its row
next changes, the edit is dropped and the row is compared with sync afresh, so a
retry cannot bring back a choice the user has since undone.

**A novel that enters the library,** on this device or on the service, keeps what
the user set on it here and takes the rest from sync. A rating set here is sent,
and so is one the user cleared on the way in; a novel with no rating here, and
none cleared, shows the rating in sync. The same holds for its chapters: one that
is read here is sent as read, and an unread one takes the read state sync has. A
row that sync puts in the library is weighed in the next transaction. A hidden
category can be applied immediately to keep the book private.

**A record the service no longer has** is taken back: the category is deleted, the
novel leaves the library and keeps its row, and a chapter of a novel in the library
here is unread with no first read. This happens when a category is deleted on
another device and when the account is restored to an earlier point. Deleting a
category is final on the service: an edit to it that still waited is answered with
the deletion. A novel that leaves keeps its chapters as they are, as any novel
outside the library does. Re-adding it follows the return rule above.

**Collecting local changes.** Startup and changes arriving during sync use the same
`SyncMirror.collection` steps. Each commit rereads pending notes and action membership,
then queues about 200 singles or a list of up to 2,000 chapters. Only page positions
carry over. A note goes with the last edit it led to, so a restart can weigh it again
against the durable queue. The final step and the caller's operation share a transaction.
A new place saved between pages keeps its own time, even on a returning book or the
last chapter of a split list.

**The first sync** sends the library as it is. `install` notes every novel in the
library and every category the first time it runs. If the account already has
records, the two are merged by the rule for a novel that enters: this device's
rating and overrides win where both have one. An open category with no known time
goes separately at T0, even for a book that enters later with a category of
its own. For a change from a saved membership, including clearing a
category, it goes at sign-out. Such a move into the open waits for the first complete pull
(`checkOpenMoves`, `sync_open_moves`). If the account now has the book in a hidden category, the
move is withdrawn unsent, whatever the times say, and the book shows in that category. Only a move
out of the very category that was hidden when this device last knew the book stands: that was
the reader's choice. A hidden category goes at sign-in. Equal times and
counters are resolved by device ID. A removal while signed out stays local. If the account
brings the book back, a hidden category here or there keeps it private. Two devices that each had a
category of the same name end with two categories.

What was read goes out as after a long time offline: with the time it was done, never
with that of the sign-in (`queueAsDone`). So the newest wins in either order of sign-in.
The same holds for a novel that enters the library later.

| | Its time | When that is not known |
| --- | --- | --- |
| Opening (Continue, History) | When the chapter was opened | T0 |
| Place in a chapter | When the chapter was last opened; at the end of a finished one its first-read date | T0 |
| "Finished" | The tap, else the first-read date | T0 |
| "Unread" | The tap | At a first sign-in not sent: a "finished" of the account stands |

- **T0** is the earliest first-read date the service takes (`EARLIEST_FIRST_READ`). All that
  has a time stands over it, whichever arrives first. A time more than two minutes ahead of
  the clock counts as not known. An opening at T0 is no line of History.
- **A time that is not known stays so.** The opening does not date the end of a finished
  chapter, and a first-read date ahead of the clock is not sent, also not brought down to
  the stamp.
- **What is done between the sign-in and the first collection** is a change like any other,
  with its own time. What that change did not touch, the mark of a chapter that was only
  moved in or the place in one that was only marked, still goes as above.
- A mark and a place with different times are two edits. A list of chapters has one time:
  chapters with another one go by themselves. So do those with another place than sync has.
- The end of a finished chapter is sent with its mark. Left out, an older place of the account
  in the middle of the chapter would stand. A book of 10,000 finished chapters is 10,000
  edits, 250 pushes.
- Signing in again to the same account starts from what this device last heard of it
  (`BASELINES`). A chapter with another mark or place than that was marked or read on after the
  sign-out, so the time is not earlier. When it is not known, without a line in History or by
  a clock that ran ahead, the sign-out is the time and not T0 (`afterSignOut`). "Unread" goes with the
  tap (`sync_unread_here`); a chapter with neither that nor a first-read date may only have a
  new row, and takes what the account says.
- A place of 0 is sent at a sign-in only when the account had another one at the sign-out and the
  chapter was opened since. Any other 0 says nothing: a chapter that was only opened looks the same.
- For another account it is a first sync: openings, sign-out times, moves outside the
  library and the times kept with the chapters of source EPUBs (`SourceChapters.Decision`)
  from the last account are forgotten (`forgetAccount`).
- An EPUB that moves to lasting addresses before its chapters were all collected keeps the
  times too: a mark and an older place are two edits there as well.
- "Unread" without a first-read date, and the start as the place, are also in the record of a chapter nobody read. In a
  source EPUB they count as done by the reader when the record said "finished" or had another place before
  (`SourceChapters.heard`): then they go along from an old number to the lasting address, and stand over an older finish
  there. A device that did not sync in between does not know that, and its own "finished" can stand.
- What an earlier version sent with the time of its sign-in counts as it stands.
- `continue-sync-vectors-first.json` has the cases, shared with the desktop app.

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
- A first sync on a device whose clock is wrong sends first reads, marks and places by that
  clock: there is no service time to correct them with yet.
- A sign-out noted by a clock that ran ahead is no time either. What was marked or read on after
  it, with no time of its own, then goes at T0.
- A place has the time its chapter was opened, not that of the last move in it. Who opened
  the chapter later wins, also if another device read on in it for longer.

**When a sync runs.** `SyncRunner` runs `SyncEngine.sync` while sync is on, one at
a time:

| When | |
| --- | --- |
| `start` | At once. The first start on a device installs the mirror, so the whole library goes in that sync. |
| A change of `novels`, `categories`, `chapters` or `reading_history` | 5 s after the last one, and only if the mirror noted something. Not later than 60 s after the first one. When all it noted is progress, also not within 60 s of the last sync that sent, but the first place in a chapter whose opening was just sent does not wait for that. |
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
The runner asks for the same job when the network goes while something waits
(`onOfflineWait`), and once when a book upload is asked for offline (`changed`). It must
not ask with nothing to send: Android opens the network for the job and closes it again a
few seconds after, so each job would lead to the next. For the same reason it does not ask
in Incognito, where the job ends at once with everything still waiting. What cannot be
sent, as at the daily limit, makes the job try again after a wait that doubles. An upload
that the closed network cut off gets no job: the file of a book from a source goes with the
next sync, that of an imported book after a tap or at the next start of the app.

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
Repeated confirmations share one sign-out until it finishes. The button shows progress
during the attempt and becomes available again if the reader needs to retry.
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
`QUOTA_EXCEEDED`. A limit offers "Manage account". "Sync now" also turns sync back
on when it is off for a signed-in account.

**When sync pauses.** HTTP 402 with `quotaCode: devices` can mean the plan ended
or this device cannot sync. The shared HTTP client reads `GET /v1/account` once
with the same token. It keeps the original refusal even if that read fails.
`AccountSummary.entitledDevices` comes from `account.entitlements.devices`.
The registered count in `usage.devices` cannot explain the refusal.

| Entitled devices | `SyncRemoteException.pause` | What the reader sees |
| --- | --- | --- |
| Zero | `PLAN_ENDED` | Sync is paused. Choose a plan to sync again. |
| Any other number | `DEVICE` | This device isn't syncing. Choose devices in the account. |
| Missing or unreadable | `UNKNOWN` | Sync is paused, with only the Manage account button. |

The explanation belongs to this answer. Android shows it in Account & sync,
during setup and on the Book Locker card. More and Settings show the headline.
The runner closes the live connection and stops automatic attempts, including
send-on-leave work. The account stays signed in. The mirror keeps recording
changes, including reading progress, and pending extension pushes keep their
tokens. After renewal, tap "Sync now" or reopen the app in a new process.
A successful sync replaces the failure. No reason is saved across restarts.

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
   Books of the Book Locker download by themselves for this connection too.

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
