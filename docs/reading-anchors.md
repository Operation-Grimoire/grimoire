# Portable reading anchors

The shared canonical document, resolver, projection, session/DAO protocol and
production capture/restore/flush workflow are implemented. Both readers save guarded
portable checkpoints and restore through their current projection at block
boundaries. Measured pixel hints, glyph/character-level restoration and conversion
of historical legacy fields remain separate. Legacy same-platform positions are a
labelled approximate fallback, never a certified portable anchor. Existing progress,
completion and history policy remains platform-owned. This does not define account
sync or complete physical-phone/native-window/process-death acceptance.

A reading anchor identifies a place in chapter content. A list index and pixel
offset identify a place in one rendered layout. Keep those values separate.

## Current behavior and preservation boundary

| Area | Current implementation | Required adoption boundary |
| --- | --- | --- |
| Android capture | `ReaderScreen` maps actual position input through its canonical projection. Title/footer and blank-item filtering remain explicit; legacy fraction/index/pixels stay compatibility metadata. | Map rendered items to original content before sharing an anchor. Do not reinterpret the percentage as a character offset. |
| Android persistence | `ReaderProgressWriter` debounces for 500 ms, retains failed/newer captures and drains with guarded checkpoint flushes. Save failures expose retry; Back waits for confirmation. `setReadAnchor` remains separate compatibility metadata. | Preserve captured positions, ordering and separate read/history fields. Portable restoration cannot itself mark read; pause/onCleared flushing remains best-effort under forced termination. |
| Desktop capture | `ReaderPane` recognizes user wheel/scrollbar/scroll input, captures through its projection and flushes after 350 ms. Portable restoration aligns to block boundaries. | Preserve local restore behavior while adding a content-relative position. |
| Desktop persistence | The shared coordinator persists per-chapter checkpoints through JDBC. `LocalLibrary` also retains one legacy resume position per book; failed autosave keeps accepting captures and failed close can be retried. | Import only the legacy position that exists. Other chapters have unknown positions, not inferred starts or completion. |
| Completion/history | Android has percentage, paragraphs-from-end and at-end policies, explicit read/unread commands and first-read history. Desktop has no equivalent completion policy. | Position resolution/migration must not set read/unread, invent completion/history or add Android policy to desktop. |

Sources: [Android screen](../app/src/main/java/io/grimoire/app/ui/screen/reader/ReaderScreen.kt),
[view model](../app/src/main/java/io/grimoire/app/ui/screen/reader/ReaderViewModel.kt),
[progress writer and predicates](../app/src/main/java/io/grimoire/app/ui/screen/reader/ReaderProgress.kt),
[chapter queries](../app/src/main/java/io/grimoire/app/data/local/dao/ChapterDao.kt),
[desktop screen](../desktop/src/main/kotlin/io/grimoire/desktop/Main.kt) and
[desktop store](../desktop/src/main/kotlin/io/grimoire/desktop/LocalLibrary.kt).

## Canonical document and identity

The canonical document is the ordered `NovelPage` sequence from
[ChapterLoader](../reading-core/src/main/kotlin/io/grimoire/reading/ChapterLoader.kt),
before platform filtering, HTML rendering or image-URI substitution. Decode saved
content through its explicit codec version first. Preserve empty/whitespace text,
images, separators and order. Do not use the source-supplied `NovelPage.index` as
identity: the canonical ordinal is the item's position in this sequence.

Each item is a typed block: text with its exact plain `PageContent.Text.text`,
image with its original source URL, or separator. HTML is a rendering input, not
another copy of the prose. Do not derive canonical text by stripping or rendering
HTML. Text/HTML disagreement requires a conservative renderer mapping, described
below. No trimming, Unicode normalization, whitespace folding, URL normalization
or network access is allowed while constructing this document.

The portable key remains `ChapterKey(sourceId, novelUrl, chapterUrl)`. A row ID,
chapter title/number, EPUB filename, DOM path or matching text in a different key
cannot substitute for it. URL aliasing and EPUB chapter-grouping fixes remain
separate work. A reader without a stored `ChapterKey` may keep an ephemeral local
position; it cannot persist a portable checkpoint under an invented identity.

### Logical revision, distinct from storage revision

A logical revision fingerprints this canonical sequence. It is independent of
codec1/codec2 storage bytes, HTML-only edits, source page indices and local image
paths. It changes when plain text, block order/type or an original image URL
changes. A download's `cacheRevision` remains an opaque storage-generation guard;
it is not the logical revision. Identical content can have a new storage revision.

Version1 uses SHA-256 with the following unambiguous framing. Integers are unsigned
big-endian. Lengths/counts must fit a nonnegative JVM `Int`; reject overflow.

```text
string(s) = u32(number of UTF-16 code units) || each code unit as u16
block(text)      = byte(0) || string(exact plain text)
block(separator) = byte(1)
block(image)     = byte(2) || string(original source URL)
document input  = ASCII("grimoire-reading-document") || byte(0) || u32(1)
                  || u32(block count) || block0 || block1 || ...
block input     = ASCII("grimoire-reading-block") || byte(0) || u32(1) || block
fingerprint     = lowercase hexadecimal SHA-256 of the corresponding input
```

UTF-16 code-unit framing preserves source controls and isolated surrogate units
without a lossy UTF-8 conversion. It does not modify stored chapter bytes. Feed
the digest incrementally; no concatenated copy of the whole chapter is required.
Block fingerprints exclude ordinal, so an unchanged block can be found after an
insertion. They are matching evidence within one key, not authentication tokens.
An image fingerprint covers its locator, not fetched asset bytes. Embedded-image
placeholders can repeat; they cannot disambiguate relocation of those images.
Storage generations and image-cache ownership remain separate guards.

## Portable position and local layout hint

A version1 anchor contains `modelVersion=1`, the chapter key, logical revision
and one position. A Block position includes an explicit `precision` field:

| Position | Meaning |
| --- | --- |
| Start | Before the first canonical block. A title/decorative heading can map here. |
| Block | Canonical ordinal, block fingerprint, text offset and precision (`TextOffset` or `BlockStart`). Text offsets use UTF-16 code units in the exact plain text. Images and separators require offset0 with BlockStart. |
| End | After the last canonical block. A navigation footer can map here; End does not mean read/completed. |

A block offset is in `0..text.length` and cannot split a valid high/low surrogate
pair. Reject invalid offsets instead of silently clamping a corrupt anchor. Do
not clamp an invalid canonical ordinal to the last block. Block-position precision
is explicit: `TextOffset` when layout can map to the plain text, otherwise
`BlockStart` with offset0. Images/separators use BlockStart; Start/End are boundaries
without a text-precision field. Block precision never promises restoration to the same
line or glyph. Preserve this precision in every resolver outcome.
These offsets count string units, not glyphs or grapheme clusters. A renderer may
place the viewport at the containing line without rewriting the logical offset.
TextOffset/BlockStart are contract labels; the Kotlin values are
`AnchorPrecision.TEXT_OFFSET` and `AnchorPrecision.BLOCK_START`. This model does
not define a persisted anchor encoding or wire representation for those labels.

A separate optional device-local hint holds the rendered item/pixel offset. Bind
it to the same capture, platform renderer, logical revision and layout token.
The token must change when layout changes: viewport geometry/density, font,
spacing, text rendering, projection or image measurement. A settings hash alone
does not prove identical measurements. Hints do not participate in fingerprints,
cross-platform anchors or future sync. Invalid/stale hints are discarded for
restoration without deleting the portable anchor.

Each renderer must retain a mapping from its rendered items and text ranges to
canonical ordinals and plain-text offsets. Capture the mapping before discarding
blank blocks or replacing image URLs. Headers/footers map to Start/End; they never
shift canonical ordinals. If rendered HTML cannot be mapped faithfully to the
plain text, capture BlockStart rather than estimating a character offset from
pixels, rendered-string length or percentage.

Android shows and speaks a paragraph supplied only as HTML if it contains
visible text. The original blank plain-text block keeps its ordinal and zero
letter count. A local checkpoint can return to the block. A synced fraction
cannot distinguish lines within it. A chapter with only such blocks still
requires an explicit read mark or Next for completion.

```mermaid
flowchart TB
    Load[Loaded original pages] --> Canon[Canonical blocks and logical revision]
    Canon --> Map[Platform projection with canonical mapping]
    Map --> Android[Android filtered list with title and footer]
    Map --> Desktop[Desktop page list]
    Android --> Capture[Shared anchor capture and resolution]
    Desktop --> Capture
    Capture --> Store[Platform DAO: portable checkpoint]
    Android --> Hint[Optional local layout hint]
    Desktop --> Hint
```

For example, canonical blocks are `0:text("")`, `1:text("   ")`,
`2:text("The harbor bell rang.")`, `3:image(url)`, `4:separator`,
`5:text("Mira followed the light.")`. Android's first body item is rendered
index1 after its title, but maps to canonical ordinal2. Desktop renders that text
at index2. Both capture ordinal2 and the same plain-text offset. Neither stores
the other's rendered index. A font change affects a local hint, not this anchor.

## Resolution and changed-content fallback

Resolve against a complete canonical document for the same chapter key. The
resolver is pure and has no DAO, source, browser or network dependency. Access,
locked-chapter and saved-content integrity checks remain in their existing layers.
Check key, model version and field shape before document resolution. Fingerprints
must be 64 lowercase hexadecimal characters; reject negative ordinals/offsets and
invalid position/precision combinations. Then handle an empty document or choose
the same-revision/changed-revision path. For a same-revision Block anchor, validate
the stored ordinal against the current sequence and check its block evidence.
For unique relocation, find the block by fingerprint without requiring its old
ordinal to exist or match in the new sequence. In either path, validate offset and
precision against the located block; relocation never permits an out-of-bounds or
split-pair offset. A relocated result uses the current logical revision and located
ordinal with the retained offset/precision. Return the old anchor alongside the
result; calculating that result does not persist it.

| Condition | Result and required behavior |
| --- | --- |
| Same key/revision, valid position and matching block fingerprint | Exact position; retain capture precision. A valid local hint can refine this device's viewport only. |
| Same logical content, new storage/cache revision | Resolve normally; register a new storage guard before writing. An old session cannot acquire new write authority from fingerprint equality. |
| Changed revision, old block fingerprint occurs exactly once | Relocated block at the unchanged text offset; report relocation explicitly, retain precision and discard the old local hint. |
| Changed revision, old block appears more than once | Unresolved: ambiguous. Do not pick the nearest/first occurrence or the greatest progress. |
| Changed revision, old block is absent | Unresolved: content changed. Do not move the old offset into replacement text. |
| Changed revision, Start or End anchor | Unresolved: content changed. In particular, old End cannot skip newly appended text. |
| Wrong chapter key | Identity mismatch; no cross-key search or persistence. |
| Same revision but invalid ordinal/offset/block evidence, or unknown model version | Invalid/unsupported anchor; preserve the stored record and surface the reason. No silent repair or network fallback. |
| Canonical sequence is empty | NoContent. Preserve previous state; do not invent completion or an item0. |
| Exact/relocated block is omitted by this renderer | Keep the logical result. Project to the next visible canonical block at its start, otherwise End. Report a presentation fallback and discard the old pixel hint. If no body items are visible, report NoVisibleContent. |
| Only a legacy platform position exists | LegacyApproximate, under the rules below; never claim Exact. |

For an ambiguous or changed-content result, the default viewport fallback is
chapter Start, with a clear indication that the chapter changed. Return the reason
and retained old anchor as well as this recommendation. Fallback, resolution and
initial layout do not persist a replacement anchor. A later actual capture from
the current document may replace it under the write guards. After an unresolved
fallback, enable checkpoint capture only when the user scrolls/selects a position
or explicitly accepts the fallback. Programmatic restoration/layout callbacks do
not count as that action and cannot erase the retained anchor.
Invalid/unsupported anchors remain errors rather than this normal mismatch path.

Example: inserting a new opening block changes the revision. A unique unchanged
"The harbor bell rang." block moves from ordinal2 to3 and can relocate. If that
same block occurs twice, it cannot relocate unambiguously. Splitting/editing that
text, including whitespace changes, requires the changed-content fallback. Quote
search, fuzzy matching and proportional fallbacks need a later explicit contract.

## Snapshot, session and write ownership

Before a persisted position is accepted, bind it to a coherent loaded snapshot:
chapter key/incarnation, logical document revision, storage/content generation,
and a platform-issued reading-session token. Session/sequence guards do not belong
in the portable anchor itself. They establish local write authority, not sync order.

The loader now carries an optional `ChapterStorageObservation` separately from
`cacheRevision`. A tracked observation contains the chapter key, observing-store
scope, opaque generation and explicit SAVED/ABSENT presence, read with the body in
one adapter transaction before source retrieval or preload selection. An empty
saved body is SAVED. A null observation is untracked, including keyless loads,
compatibility adapters and missing/locked subjects; it never certifies absence.
The nullable image-cache revision remains insufficient for this purpose.

The observation may be stale when asynchronous source access finishes. Both reader
snapshots retain the original observation alongside their projection, without
re-reading a newer generation to certify the older document. A separate read-only
freshness check can detect staleness, but its result is not a session or write permit.
Checkpoint registration and commit must validate generation/session in their own
atomic transaction. A concurrent download, deletion, replacement or restore must
not be certified as the same snapshot merely because logical content matches.
The DAO never fetches content to settle a write.

An unsaved source/preloaded document can have a logical revision without storing
its payload. Its session still records the observed storage-generation/absence
guard; a subsequent content change invalidates it. New content must be registered
from a fresh load. The resolver may relocate an anchor without granting the old
session permission to write against that new document.

Position commands carry a positive sequence number within their session and the
anchor/local hint from one capture. Compare sequence numbers, not offsets,
percentages, wall-clock time or completion order. A later command may legitimately
move backward. Validate and commit the checkpoint, sequence and local hint together.
The command's key and logical revision must match its registered immutable document;
possession of a session token cannot authorize a different document or revision.
There is one current writing session per chapter per store. Another reader/window
may view the same chapter, but registering its session revokes the previous
writer; independent simultaneous position merging is outside this contract.

| Event | Required persistence outcome |
| --- | --- |
| Current session/generation, newer valid sequence | Applied, with a committed snapshot/confirmation. Change position fields only. |
| Same session/sequence and identical command retried | Replayed confirmation, no second state transition. |
| Same session/sequence with different position/hint | Conflict; no mutation. |
| Older sequence or superseded session for that chapter | Stale; cannot replace a newer checkpoint. |
| Chapter removed/recreated, relocked, content changed or ownership reset | Reject/revoke the old session atomically with the relevant writer. A matching URL or logical fingerprint does not restore authority. |
| Failure/cancellation before commit | No new confirmed snapshot; retain the newest pending capture for normal retry handling. |
| Lost/canceled reply after commit | Outcome is uncertain; reconcile or retry the identical command. Do not infer rollback or create a different command with the same sequence. |
| Flush fails while new scroll captures arrive | Keep accepting captures. Retry the newest pending sequence; do not clear it when an older write finishes/fails. |

Navigation seals capture for the old chapter. Already-captured positions may drain
to that chapter while the new chapter is displayed; late UI samples cannot join
that drain. A new session for the same chapter revokes the old session (including
an A-to-B-to-A navigation). Closing waits for the applicable flush outcome before
releasing ownership; surface persistence failure and retain retryable state.

Per-chapter checkpoints and a novel's last-resume selection are different values.
A delayed checkpoint for A cannot select A after navigation has selected B. Guard
any resume-pointer update against the current navigation generation, or keep it a
separate ordered operation. Desktop adoption must support per-chapter checkpoints
to retain A while reading B; migrate its one known legacy position without inventing
positions for other chapters. Android reading history/incognito policy remains
separate: neither resolution nor checkpoint persistence creates an opened-history
entry or changes that policy.

```mermaid
sequenceDiagram
    participant UI as Reader
    participant Load as Loaded snapshot
    participant Store as Platform DAO
    UI->>Load: Capture key, document and generation observation
    UI->>Store: Register session S for that observation
    UI->>Store: Save S sequence8 (debounced)
    UI->>Store: Save S sequence9 (later scroll, possibly backward)
    Store-->>UI: Applied sequence9
    Store-->>UI: Delayed sequence8 is stale
    Note over UI,Store: Content replacement or new session revokes S
    UI->>Store: Late S sequence10
    Store-->>UI: Stale, no mutation
```

## Legacy retention and completion separation

Retain Android's fraction/index/pixel fields and desktop's chapter/index/pixel
record through expansion and migration. These records have no historical logical
revision or reliable layout token. Keep same-platform legacy restoration as a
labelled best-effort fallback, never as a certified portable text position. A
different platform cannot interpret those pixels or claim that they point into
its own projection. Do not fabricate a portable anchor from a stored percentage.

Only a fresh capture with the current canonical/projection mapping creates a
portable checkpoint. If character mapping is unavailable, it creates BlockStart.
Retain legacy fields for compatibility and signed-upgrade preservation tests;
any later removal/downgrade rule needs a separate reviewed migration. Source
payloads and existing content codec versions remain unchanged.

An anchor is not a completion percentage, furthest-read watermark or read flag.
Start/End, relocation, backward movement and missing content cannot toggle read
status or clear/set `firstReadAt`. Explicit unread/reread must preserve existing
history semantics. Android's existing completion policies and navigate-next action
remain platform behavior until their separate shared contract is implemented.
Defining a normalized progress measure or changing those thresholds is later work.

The [shared reading-state contract](reading-state.md) defines that follow-up under
#432, including a separate canonical position measure, compatibility completion
evidence, explicit read/unread ordering and history boundaries. The pure state model
and decisions are implemented under #445; guarded adapters and production adoption
remain future work.

## Implementation order and acceptance

1. **Implemented:** pure canonical-document, anchor and resolver models in
   `reading-core`, with exact version/framing fixtures and the core resolution
   matrix. This alone does not complete feature sharing.
2. **Implemented:** both production readers preserve original content and render
   through explicit projection mappings, with provisional BlockStart capture.
   Shared tests cover decorations, blank items, image substitution, text/HTML
   disagreement, changed projections and block/text precision. Actual glyph-level
   capture and measured-layout hints remain later work.
3. **Implemented:** coherent load observations and additive checkpoint DAO/session
   registration in Android Room and desktop JDBC. Shared decisions validate document,
   observation, session and sequence inside each adapter transaction. New checkpoint
   tables preserve legacy layouts and unrelated fields; production adoption follows.
4. **Implemented:** both production readers use shared capture, restore and flush
   decisions with platform adapters. Equivalent scenarios cover both compositions;
   UI/lifecycle/physical-device proof remains separate. Measured local hints,
   character-layout mapping and shared progress/completion commands follow.

### Coherent load observations and remaining write authority

`SavedChapterDao.readObserved` returns body/cache metadata and an optional storage
observation together. Its compatibility default remains untracked; the existing
`read`/`readSnapshot` APIs remain read-only. Production Room and desktop SQLite
adapters reuse their existing protocol revisions. Observation can allocate missing
protocol identity, without changing saved bytes, cache identity, chapter fields,
legacy position, library membership or history. Allocation requires a writable
store; I/O/cancellation errors propagate rather than becoming source fallback.

Room uses its existing `chapter_download_state` invalidation triggers; desktop uses
its existing `contents.revision` and serialized mutations. Seeding an absent body
creates metadata only. Legacy Room image-cache identity remains null, so issuing a
revision does not move old images to a new cache path. Scope is tied to the issuing
observer/store lifetime; another observer or reopened store cannot reuse it.
Validation never seeds/replaces identity and never grants persistence authority.

The load-observation prerequisite introduced no schema or codec change. Step3 now
also supplies registered sessions and guarded checkpoint DAOs in separate additive
tables. Portable restoration is now adopted below; measured local layout hints remain separate.
Portable writes now consume registered sessions, never the observation alone.
Legacy compatibility fields remain separate from that authority. Download claim/failure without body changes need
not invalidate an observation. Session registration and guarded commits recheck
these observations atomically, as described below.

### Implemented core and proof limits

[CanonicalDocument](../reading-core/src/main/kotlin/io/grimoire/reading/anchor/CanonicalDocument.kt)
copies original pages into immutable typed blocks and computes the contract's
document/block fingerprints incrementally.
[ReadingAnchor](../reading-core/src/main/kotlin/io/grimoire/reading/anchor/ReadingAnchor.kt)
retains raw invalid/unsupported evidence and exposes the pure resolver. Its typed
outcomes are Exact, Relocated, Unresolved, IdentityMismatch, UnsupportedVersion,
Invalid and NoContent. Every outcome retains the original anchor; relocation
also returns the current revision/ordinal. These results grant no write authority.

Twenty-two new JVM tests cover immutable snapshots, 14 frozen framing vectors,
a digest-buffer boundary, codec1/codec2 semantic equality, Unicode and the core
resolution matrix. The independent Python stdlib
[fixture generator](../reading-core/src/test/resources/anchors/generate_v1.py)
can verify the frozen oracle with `--check`. Deliberately accepting duplicate
matches or converting source strings through lossy UTF-8 makes the respective
regression fail. NoContent remains distinct from a nonempty document of blank
blocks; NoVisibleContent requires a renderer projection and is not a core result.

[ReadingProjection](../reading-core/src/main/kotlin/io/grimoire/reading/anchor/ReadingProjection.kt)
retains immutable original pages and validates ordered canonical-to-rendered
mappings. Image locators can change in the rendered copy; prose/types cannot.
Title/footer slots map to Start/End. Its pure restore recommendation preserves
the logical result and reports hidden-block presentation fallback or NoVisibleContent.
The coordinator now uses this recommendation for persisted reader restoration,
without treating resolution as a new capture.

Both current UIs capture BlockStart only. The shared API can capture TextOffset
when the renderer supplies matching plain text and a valid UTF-16 boundary; text
disagreement falls back to BlockStart. It does not infer offsets from pixels.
Projection changes can alter viewport item indices without altering the retained
canonical document. No geometry or pixel-hint reuse is claimed by those tests.

Android publishes one [ReaderContent](../app/src/main/java/io/grimoire/app/ui/screen/reader/ReaderContent.kt)
snapshot containing the projection and retained page inputs. Blank filtering and
saved image-URI replacement happen after original pages are retained. The audio
controller remains separate and reads the retained pages through its existing path;
saved/source inputs preserve their previous filtering/URI behavior. Per-load lazy-item keys and
projection-instance checks reject stale layout/capture callbacks, including reloads
of the same chapter. These load identities are not measured-layout/session tokens.
Fresh user captures now also queue guarded portable checkpoints. Legacy rendered
index/pixels/fraction remain compatibility metadata, not portable identity.

Desktop similarly renders the projected body, resets viewport state per load,
retires the old projection before a replacement load can suspend, rejects old-load
callbacks and keeps a provisional anchor in reader state.
It retains the legacy book position for compatibility and resume selection, while
guarded portable checkpoints are per chapter. Both hosts construct projections off
the UI thread. Reader adoption introduces no SQL schema, chapter-content codec or completion/history policy change.

Durable capture/restore and explicitly approximate same-platform legacy fallback
now use step4. Measured local hints and character-level realization remain later. Shared/host unit tests and a desktop Compose
journey exercise the new capture path. Android's four ReaderProjectionTest cases
cover the host helper/UTF-16 framing and real Room legacy behavior. ART execution
is verified separately in the maintained CI artifacts; compilation alone is not that proof. The legacy
write retains rendered indices and unrelated metadata. They are not Android
Compose UI, physical-phone or checkpoint-process-death acceptance.

| Required proof | Acceptance |
| --- | --- |
| Canonical identity | Equal decoded v1/v2 content, HTML-only edits, page indices and local URI projection retain logical revision. Empty/whitespace/type/order/plain-text/original-image-URL changes behave as specified. |
| Unicode and framing | Controls, emoji/surrogate boundaries, combining text, isolated UTF-16 units, length-prefix ambiguity and invalid/unknown versions have exact fixtures. No text normalization or byte loss. |
| Mapping | Both UI indices in the worked example capture the same anchor. Decorative/hidden items, missing images and font/viewport changes cannot shift canonical identity. |
| Resolution | Exact, unique relocation, duplicate/changed blocks, changed Start/End, wrong key, corrupt anchor, empty/no-visible content and layout-hint rejection each have explicit assertions. |
| Legacy upgrade | Android existing fields and desktop's one known position remain unchanged; no synthetic positions/history. Legacy fallback stays approximate until a fresh capture. Retain signed-beta/restart/downgrade proof when runtime/schema changes land. |
| Ownership/order | Old chapter samples, A-to-B-to-A sessions, delete/recreate/restore/relock, source-load versus download races and absent/legacy generation stamps cannot publish stale checkpoints. |
| Persistence/failure | Newest capture survives debounce/flush/close failure, backward scroll, out-of-order completion and lost reply. Real adapter rollback/reopen and process-death tests supplement facade tests. A delayed A flush never changes B's resume selection. |
| Unrelated state | Payloads/download receipts, library membership, read flags, first-read/opened history and privacy behavior retain their existing semantics. |

Native UI, emulator/phone, migration, process-death and local JVM evidence remain
distinct. The implemented core does not establish new reader/persistence acceptance
or change a database schema. Track the remaining work in [#397](https://github.com/Operation-Grimoire/grimoire/issues/397)
and the [shared-storage plan](shared-storage.md).

## Guarded checkpoint storage

`ReadingCheckpointDao` registers a fresh session against a coherent observation and
an immutable canonical document. Registration checks eligibility/generation/presence
inside the same transaction that replaces the current chapter session. It preserves
the previous portable checkpoint and resets only the new session's sequence. A
stale observation, wrong-key document or empty document cannot register. No source
fetch, content identity allocation or legacy-position conversion occurs here.

Both adapters call the same `decideCheckpoint` decision table. A command must match
the registered key, document revision, observation and session, carry a positive
sequence, and resolve exactly against its registered document. Newer sequences may
move backward. An identical current-sequence retry replays; different content at
the same sequence conflicts; older sequences and superseded sessions are stale.
Generation/eligibility checks also precede replay, so content replacement, restore,
relock/removal and delete/recreate cannot revive an old writer. The session's full
document stays immutable in memory; only its binding, sequence and anchor are stored.

`read` returns raw portable evidence without registering or granting write authority.
It preserves unsupported/invalid anchor evidence for the resolver; unsupported or
corrupt protocol envelopes fail without overwriting the row. A new observer/open
cannot reuse a previous scope, while the portable checkpoint remains readable.
Lost confirmations require an identical retry; pre-commit cancellation/failure rolls
back. Re-registration revokes the old session even if its document has identical text.

Android DB34-to35 adds `reading_checkpoints`, cascading with the chapter row,
and two identity-retirement triggers. In-place chapter/novel identity changes
atomically discard the old key's checkpoint, allowing a fresh session for the new key.
Desktop SQL1-to2 adds the equivalent table keyed by chapter and tied to its contents
metadata row. No migration fabricates an anchor from legacy indices or rewrites body,
cache revision, membership, download receipts, history or the novel resume pointer.
Older builds refuse these newer schema versions. Close older readers and keep a full
pre-upgrade app-data/library-directory copy to roll back; never lower user_version.

The storage slice stores anchors only. Production adoption now uses the shared
coordinator below. Measured layout hints and historical-anchor conversion remain
separate. Existing progress/completion/history policy is unchanged. Local tests and
instrumentation compilation are separate from hosted ART, signed beta and UI acceptance.

## Production capture, restoration and flush

`ReaderCheckpoints` owns one published load identity and sequences actual captures.
Session registration returns the previous checkpoint from the same adapter transaction;
restoration does not use a separate, racy read. Portable checkpoints take precedence
over same-platform legacy viewports. Restore resolves against canonical content and
projects into each renderer. It never captures or persists a replacement anchor.

Both hosts wait for the new body's layout before observing position. Direct scroll
input or explicit position acceptance enables portable capture. Programmatic initial
layout/restoration and TTS scrolling cannot enable it. Initial layout, legacy/portable restoration and
changed/hidden/coarse/error fallbacks suppress compatibility position/completion
callbacks until user input; restoring End cannot itself mark a chapter read.
A load that could not register because its observation went stale must reload; input
does not upgrade its authority. Invalid/unsupported anchors remain visible errors with
retained evidence, rather than silent repair. Android provides explicit acceptance
of the displayed position or reload where needed.

Portable viewport restoration currently aligns to block boundaries. A retained
TextOffset anchor with a nonzero offset receives an explicit paragraph-start notice;
its original evidence survives until a fresh capture. No pixel hint is certified or
reused for a portable anchor. Legacy pixels are used only for the labelled legacy
fallback. Start/End are realized as boundaries; Android has title/footer items and
desktop scrolls to the last item's bottom for End.

Navigation seals the old load before draining its already captured positions. A
new same-chapter registration supersedes the old writer. Captures remain accepted
while an autosave is pending; an old completion only clears its exact pending command,
so newer/backward captures survive. Failed/uncertain commits retain the latest command.
An identical retry replays; stale sessions are retired and reported as needing reload.
Invalid/conflicting commands are retired, reported after draining the snapshot, and
removed from the retry queue so future loads can recover without changing stored evidence.
Desktop discards only the revoked load's legacy buffer, preserving a newer view's
resume selection. Portable commits never select the novel resume chapter. Saving
the active source chapter offline first drains existing captures, then performs a
fresh saved-content load/registration; equal text never upgrades the old token.

Desktop close seals captures, waits for current operations and flushes before releasing
the library; a failed close surfaces the failure and resumes the unchanged view for
retry. Android Back waits for pending position writes and retains the screen on failure.
Pause/disposal also request a flush; onCleared drains accepted jobs in the independent
persistence scope. These callbacks do not guarantee writes after forced process death
or permanent IO failure. Android save failures expose retry and retain pending captures
while the owner is alive. A durable crash outbox is not introduced.

Proof boundaries: shared blocked-write/fault/replay tests, real desktop SQLite model
restart/close cases, actual desktop Compose scroll input and offline restoration,
and four native production-helper/Room cases are distinct. Instrumentation compilation
is not ART execution; Room helpers are not Android Compose/lifecycle/physical-phone
acceptance. Signed upgrade snapshots preserve legacy data but do not exercise reader
checkpoint capture. Native window/process-death and cross-process acceptance remain open.

Desktop navigation stores an optional `resumeChapterUrl` in existing book metadata,
separate from any position. Selecting a chapter can therefore support Continue
without inventing a start checkpoint or recording layout as input. Old metadata
falls back to its known legacy chapter; an old delayed position flush cannot replace
the current selected chapter. No SQL schema or chapter-content codec changes.
Navigation retires the old load atomically with the operation claim before dispatch.
A successful save attempts library membership before refreshing the saved session;
a reload failure cannot skip membership, and membership failure cannot skip refresh.
