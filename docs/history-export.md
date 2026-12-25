# Local history export and import

The first part of this document describes **Codex JSON v1**. Ollama Cloud uses the
same Account settings tools and a [separate JSON format](#ollama-cloud-json-v1).

## Codex JSON v1

On **Usage**, open the account selector → tap the intended saved entry’s gear → **Local usage history** →
**Export history**. The settings entry need not be the current Usage dashboard account. Android's
Storage Access Framework (`ACTION_CREATE_DOCUMENT`, `application/json`) saves
`codexbar-history-v1.json` without a storage permission. Cancellation is silent;
success is reported only after the UTF-8 writer closes. A failed document provider
can leave a partial/empty destination. The app retains no URI access or export copy.

## Scope and privacy

This is history as stored: all retained entries in ascending durable ordinal order,
including status entries and gaps, plus continuation even after retention evicts
entries. It is not provider responses, chart projections or reconstructed history.
Exports contain sensitive usage/timing information, but no credentials, tokens,
authorization/device codes, raw payloads, account names/identifiers, plan data,
local credential-lifetime partition UUID, runtime generation or capability.
Clock epoch UUIDs identify comparable monotonic clock runs, not accounts/partitions.

## Contract and compatibility

This description and the checked-in [v1 fixture](../app/src/test/resources/history-export-v1.json)
are the format contract, independent of private SQLite encoding. The JVM test
`HistoryExportTest.checkedInV1FixtureDecodesToExpectedEntriesAndContinuation` guards
continued decoding of that fixture into the expected entries and continuation.
Production encoding/decoding uses `HistoryExport`, `HistoryJsonWriter` and
`HistoryJsonReader`.

* `formatVersion` is integer **1**, not the app version. Missing, malformed or
  unsupported versions are rejected.
* Changes within v1 are additive-only fields: never rename, remove or repurpose
  existing fields or change their types/meanings. Unknown object members are ignored
  at every level, including unknown cutoff keys; unknown enum values are rejected.
  Existing known members are required, with explicit `null` for nullable values.
* Future app versions must keep reading v1 and every earlier supported export
  version. Bump `formatVersion` only for incompatible changes, with a separate
  decoder path. A SQLite encoding change alone does not change this contract.
* Object order/whitespace are insignificant; array order matters. Breaks are a unique
  set serialized as an array. Enums use stable **names**, never Kotlin ordinals.
* Ordinals, durations, relative seconds and monotonic milliseconds are signed 64-bit
  JSON integers. Ordinals start at 1, high-water at 0; monotonic time is nonnegative
  or null. Consumers must not round these through JavaScript doubles.
* Percentages are exact `BigDecimal.toString()` **strings**, preserving scale/exponent,
  never rounded floats. Known percentages are in [0, 100]; storage decimal bounds
  remain 128 significant digits and 256 text characters.
* Instants are ISO-8601 `java.time.Instant` strings preserving nanoseconds, without
  locale/time-zone conversion. Metadata does not alter historical clocks.

### Top level

| Member | Meaning |
| --- | --- |
| `formatVersion` | Integer `1` |
| `appVersion` | Exporting installed app's version name, a string |
| `exportedAt` | Instant export preparation was requested, not observation time |
| `entries` | All retained stored entries, ascending by `ordinal` |
| `continuation` | Durable high-water, reducer cursor and retention bookkeeping |

### Entries and nested facts

Each entry has `ordinal`, `clock`, nullable `observedAt`, nullable `gap`, `windows`,
`slots`, nullable `allowed` and nullable `limitReached`. Gaps (`BACKGROUND` or
`READ_ERROR`) have no observed time/windows/slots. Other entries retain both periodic
window records and original slot records even without usable points.

Field objects contain `knowledge`, nullable `reason` and nullable `value`; non-null
values require `KNOWN`. Missing/malformed/unsupported facts never become zero/false.
Windows contain `kind`, `selection`, nullable `duration`/`percent` fields, `reset`,
nullable `point` and `baseline`. Slots contain `slot`, `knowledge`, nullable `reason`,
nullable classified `kind` and nullable `duration` field. Reset objects contain
`provenance` and nullable `facts`; facts contain `absolute`, `relativeSeconds` and
`relativeDerived` fields, `discrepant` and nullable `due`, without recomputation.

Points contain `ordinal`, `observedAt`, `clock`, exact `usedPercent`, `segment`,
`nominalStart` and `baseline`. Segments contain `kind`, `firstOrdinal`, nullable
`window`, unique `breaks` and `resetCause` (`UNKNOWN`). Window identities contain
`kind`, `durationSeconds` and `resetAt`; import supplies the destination partition
separately. Segment origins may precede retained entries, never invented endpoints.
Clocks contain UUID string `epoch` and integer-or-null `monotonicMillis`; never
subtract clocks from different epochs or treat an exported epoch as the current one.

### Continuation

`highWaterOrdinal` is the last admitted ordinal, including gaps/status/evicted entries,
not the retained maximum/count. `cursor.fiveHour` and `cursor.weekly` each contain
nullable `lastPoint`, nullable `lastCandidate`, `nominalStart` and nullable `pendingBreak`.
The tail may refer to evicted data and is not rebuilt from `entries`; the cursor's
internal last ordinal is restored from high-water.

Nullable `ageAnchor` (`{at, clock}`), `ageSuspended`, `cutoffs` (optional
`AGE_RETENTION`, `OBSERVATION_CAP`, `BYTE_CAP` keys holding highest evicted ordinals)
and nullable `lastClock` preserve retention continuation and clock anomalies.
Production validation checks ordering, high-water bounds, matching entry/point facts,
unique windows/slots/breaks, supported identity durations and cursor/segment invariants.

## Consistency and ownership

Preparation holds the existing SQLite I/O lock across continuation and all bounded
entry pages, off Main. Failed/revoked reads are failures, never empty history; the
controller rechecks lifetime/capability before handing off the detached snapshot.
Export makes no provider requests or history admissions.

The snapshot stays only in process-owner memory during SAF. The Activity Result
handler is registered at the navigation root, so Activity recreation can save the
same snapshot; process death loses it and a returned destination reports failure.
Switching accounts cannot retarget the detached export.
Destination I/O runs off Main. Decoding alone performs no storage writes and requires
an explicit destination partition.

## Import

In the same Account settings group, **Import history** opens JSON-only `ACTION_OPEN_DOCUMENT`
while a signed-in history partition exists. Choosing a file shows **Replace history**:
Cancel/dismiss changes nothing; there is no merge. Picker/confirmation state stays
in process memory across Activity recreation, not process death. The captured
credential lifetime cannot redirect its file to a successor login after SAF returns.
A committed dashboard switch invalidates an unconfirmed import, even if selection
returns to its original account. Once admitted, the import can settle only on the
original settings entry under the existing lifetime checks. A file does not identify
which entry it came from: choose the intended destination before starting import.

Provider size metadata and a streaming bound limit input to 64 MiB (twice the storage
ceiling). Invalid UTF-8, malformed/unsupported JSON, unexplained missing/non-ascending
ordinals, entries above high-water, inconsistent segments, pending breaks or cursor
facts are rejected with a short message and no storage writes. Retention cutoffs may
explain holes and evicted origins; unknown fields keep the compatibility rules above.

Confirmed import rebinds identities to the captured destination partition. Under the existing
store I/O lock, one SQLite transaction replaces rows, high-water, window cursors and
retention continuation. Age retention uses import time (30 days; unknown-time statuses
remain); observation/physical byte caps use the existing eviction bookkeeping and
space-headroom policy inside the same transaction. Any failure rolls it all back.

The recorder drains an admitted read/append pair before replacement and holds queued
observations until it finishes: a pre-import N+1 settles before replacement, and the
next observation reads the imported high-water. Saved continuation is not rebuilt;
recording continues without an import-induced break, while genuinely changed clocks
or windows still break. Success rereads the active history/dashboard selection.
Confirmed work, busy state and one consumable result are process-owned, so cancelling
an Activity waiter cannot skip refresh or lose the recreated root's result Toast.
No temporary database, retained URI grant, credential change or provider request is added.

Registered JVM tests cover round-trip/fixture compatibility, rejection, retention,
transaction cuts, admitted N+1, revocation and controller/request cancellation. The
native case requires SAF entry/confirmation/result notification and real SQLite
replacement/rollback. Authored tests and offline parser controls are not hosted
runtime proof; compilation, JVM/native execution, lint and coverage remain CI gates.

## Ollama Cloud JSON v1

On **Usage**, open the account selector → tap the intended saved Ollama Cloud entry’s gear →
**Local usage history**. **Export history** suggests `ollama-cloud-history-v1.json`.
It saves only the retained local observations of that entry, not its API key, name,
identifiers, live quota state, raw Ollama responses, or any server-side history.
The JSON still contains sensitive quota amounts and timestamps. Do not share it
unless you intend to disclose those facts.

**Import history** accepts an Ollama Cloud history file and requires **Replace history**
confirmation. As with Codex, no merge is performed. Choose the destination before
opening the file; the file does not identify its source account. Import does not change
credentials, select another account, refresh quota or schedule work. A dashboard
selection change invalidates a pending import. A removed entry cannot receive a late
result, even if you add an account with the same name. An already prepared export
keeps its original snapshot across navigation and Activity recreation, but a picker
result arriving after the originating Ollama entry is retired does not write it.
Pending state is not restored after process death.

The JSON object has exactly `provider` (`"ollama-cloud"`), `formatVersion` (integer `1`),
and `observations` (oldest insertion first, not timestamp order). Observations may share
a timestamp or be out of wall-clock order. There is no exported SQLite row ID or Codex
continuation. Every observation has `observedAt` (local UTC observation instant),
`shape`, and `purchasedBalanceUsd` (independent of included quota). Its remaining fields
are determined by `shape`:

| `shape` | Required fields (nullable) |
| --- | --- |
| `legacy` | `sessionRemainingPercent`, `sessionResetsAt`, `weeklyRemainingPercent`, `weeklyResetsAt` |
| `monthly` | `includedBalanceUsd`, `includedAllowanceUsd`, `periodFromInclusive`, `periodUntilExclusive` |

Unknown values are explicit JSON `null`, never invented zeros. Each observation must
have at least one known quota, reset, period or purchased-credit fact. Instants use
canonical UTC `java.time.Instant` ISO-8601 strings with nanosecond precision. Amounts
and percentages are exact `"unscaledInteger:scale"` strings, such as `"462500:4"`
for 46.2500, with at most 128 coefficient digits and a signed 32-bit scale. Percentages
are in [0, 100]; credits use USD. Numeric precision and null fields are not normalized
on import. This format is independent of the private database and is not interchangeable
with Codex v1. A version change requires its own compatible decoder path.

The reader rejects malformed UTF-8/JSON, duplicate or unexpected fields, wrong provider,
unsupported versions and invalid observations. Documents are limited to 2 MiB and
2,048 observations. Validation finishes before any write. The original destination's
store replaces its observations in one transaction, retaining the newest insertions
within the existing count bound and dropping observations older than 30 days at
import time. A valid empty file (or a file with only expired observations) replaces
history with no observations. If SQLite cannot fit the replacement within the existing
8 MiB disk budget, the transaction fails rather than committing a partial import.
Subsequent successful reads record their samples in the normal way.
