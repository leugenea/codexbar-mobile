# Local account catalog

The catalog provides durable **local** entry addressing. The process holder retains
entry-owned controller/session/credential/history/recorder stacks. The Usage selector
opens **Accounts** with one or more entries. Each gear opens exact-entry settings without
selecting or enrolling it. Selecting a different row saves the selection and requests its
quotas. **Add account** is direct on empty Usage; successful Add selects only after durable
admission. Construction and restoration are dormant.
[Periodic workers](background-refresh.md) address exact enrolled lifetimes independently of
selection. [History transfers](history-export.md) are addressed by settings, not the dashboard.

## Identity and locations

`noBackupFilesDir/account-catalog/catalog` stores versioned, checksummed, non-secret
metadata, atomically replaced and directory-synced before publication. It is a sibling
of `credentials` and `usage-history`, never an extra artifact inside the strict history
directory. Interrupted temporary catalog files are not committed state.

Each entry has an immutable random internal ID, account type, and explicit
credential-slot reference. Codex entries also have a history-directory reference and
the continuing history partition when available. These are distinct from the identity-compared runtime
credential/history generations. The legacy entry retains `credentials/<slot>/value.bin`,
the exact Android Keystore alias and authenticated credential header/AAD, and the
existing `usage-history` directory. Neither protected bytes nor the history/name formats
are migrated. New internal storage references use independently generated slot IDs and
sibling `usage-history-<entry ID>` directories with the same existing stores/formats;
allocating a reference does not authenticate or activate another runtime.

An `OLLAMA_CLOUD` address has no Codex history partition, runtime or worker authority.
Its immutable entry ID names one protected key lifetime for its own periodic worker.
**Add account → Ollama Cloud** verifies the masked API key with a single bounded GET
at `https://ollama.com/api/balance`. Only usable quota data permits reservation and
secret persistence. The key is encrypted with a separate Android Keystore alias and
slot-bound authenticated format under `noBackupFilesDir/ollama-credentials`; Codex
formats are unchanged. Admission and selection publish together after durability is
confirmed. If that confirmation is uncertain, an explicit retry checks the same
admission without another provider request. Cold orphan recovery erases only the
artifacts named by the abandoned reservation. Removal settles the existing typed journal
only after the addressed key, ciphertext and quota history are gone; an interrupted
removal can be retried from that account's settings.

Usage displays the returned legacy session/weekly quota or monthly balance, allowance
and period, with purchased credits separate. Unavailable data is not treated as zero.
The live Usage result is kept only in the current process. Passive restoration and
redisplay do not fetch data. The first STARTED observer or a deliberate selection
while STARTED can read the selected key when no fresh live result exists. Add
verification, explicit Usage **Refresh**, and [eligible exact periodic work](background-refresh.md#ollama-cloud-issue-298)
can also read that key. A saved key rejected with HTTP 401 keeps its entry and selection
but is paused for automatic reads. Use **Replace API key** in that account's Settings to
verify and replace the saved key in place, keeping the account and its local history.
The app does not automatically retry the rejected key.

Successful foreground, manual and background refreshes append [local Ollama history](../ARCHITECTURE.md#ollama-cloud-quota-history).
Verification, errors, passive selection and restoration never sample. An admitted
refresh stays with its original account across dashboard switches. A durable physical
cleanup receipt denies new reads and appends even before erasure completes. An uncertain
catalog replacement does not authorize Ollama history access.

The user key is the exact validated `(local name, account type)` pair. Existing alias
validation, whitespace handling and Unicode limits remain unchanged. A conflicting key
is rejected without replacing, merging or selecting another entry. Rename changes the
key, not the internal ID, credential slot or history partition. Unnamed legacy state has
no user key until named; unreadable name state stays unavailable, not an invented label
or provider identity. A previously known key remains reserved if its sidecar becomes
unreadable, until an explicit successful rename repairs it. No token/JWT comparison or
real-provider-account deduplication is performed; distinct local aliases may represent
the same real account.

## Migration and recovery

Catalog creation retains the original `connection-session` selector. An existing catalog
and selector must agree. If both catalog and selector are absent but credential/history
artifacts remain, restoration fails without treating them as a fresh installation.
Catalog corruption is a storage failure, not an empty catalog, and does not delete the
legacy installation.

The ordinary protected-credential restoration runs first. Successful history restoration
then adopts its existing partition and name into at most one legacy entry, committing
that entry and the initial selected ID **before** session adoption/publication. Repeated
restoration reuses the committed ID. A catalog commit failure prevents adoption without
erasing valid credentials/history; a later holder may retry migration. Unavailable
history remains unavailable and does not become an invented empty partition or block
otherwise valid live quota reads: the catalog records that the partition/name is unknown.
It grants no history capability. When the same retained history becomes readable, an
unknown partition/name is reconciled independently and durably into the same entry and
selected ID, including name-only recovery with an already known partition. Known unnamed
is not unknown. An already known partition cannot be rebound. Login staging failure
still goes through checked history restoration and catalog adoption before publishing
usable credentials.
A catalog failure at that boundary retains protected credentials for a later retry,
without publishing a usable session. Missing credentials, corrupt ciphertext, key loss and a
pending rotation marker retain the existing combined fail-closed cleanup behavior.
Ordinary successful restoration remains dormant and sends no provider requests.
The first foreground registration also retries unavailable name metadata when history
is already healthy; a real foreground return or fresh holder retries the same durable
association. These continuations use the existing generation-bound storage lane. A
metadata-only retry retains the healthy runtime port and live editor rather than
rebinding history or activating quota reads. Repeated triggers share in-flight recovery.
A required catalog commit failure during later recovery retires an already usable
runtime as FAILED/STORAGE, preventing further reads or stale name publication. Settled
credentials/history remain available to a fresh holder; the existing unfinished-token-
rotation quarantine and deletion policy is unchanged.

Deletion writes an entry-and-operation-tagged physical cleanup receipt before erasing history.
Independent terminal cleanups may overlap while their protected I/O is suspended, so the
same journal retains one physical cleanup receipt per entry. Each deletion ticket captures
its own receipt; each controller waiter captures that ticket and its jobs before suspending.
Completion never looks up whichever operation is current afterward. The reader accepts v1–v7.
Codex-only state still writes the unchanged v5 format. V6 records the type of the
candidate and each receipt as well as each entry. V7 adds the Ollama background pause
flag and permits a typed Ollama cancellation-only receipt to carry its retired entry
UUID in the existing lifetime field. Older readers cannot read the added formats.
Unknown types and mixed records without their required types fail closed.
V1 and v2 receipts decode as `REMOVE`,
preserving their original semantics and operation UUID rather than guessing from the current
phase or selection. A v1 receipt targets only the legacy association (or the pre-adoption
empty legacy slot). V3 and v4 preserve the captured `RETAIN`/`REMOVE` disposition, and v4
also preserves the pending Add candidate. None of v1–v4 encodes a cancellation-only receipt.

The physical receipt survives even if history is already gone while credentials remain
readable. Restart requires combined cleanup, not restoration. Only after both credential
and history deletion barriers succeed does the process owner durably settle the captured
disposition and clear the physical receipt.
`RETAIN` invalidates credentials/history and clears the old partition association, but keeps
the immutable address, valid local name and dashboard selection. Reauthorization is not a
request to choose a healthier peer. The old partition never authorizes the invalidated entry;
a later checked fresh adoption may bind a new partition and restore the retained local name
to its sidecar. `REMOVE` deletes the entry and, if selected, chooses the first remaining entry
in stable catalog order (or null when empty), without sorting labels or inspecting health.
When the retiring entry has a uniquely bound lifetime, production commits the disposition
and a cancellation-only receipt in the same atomic catalog replacement, publishing only
after directory sync and readback. That receipt preserves the entry ID, operation UUID and
disposition, and records the exact retired partition UUID. It authorizes only cancellation of
that lifetime's work, not storage cleanup or refresh, and does not block a successor lifetime.
The [process owner](background-refresh.md#ownership-and-admission) clears only that exact
receipt after WorkManager acknowledges cancellation.

A failed or interrupted barrier remains pending. Each ticket retains its own applied
finalization provenance in memory: if its exact physical receipt was present at replacement
and readback finds it gone after a directory-sync failure, that same ticket retries
directory durability. It never rewrites its old snapshot or
accepts an unrelated absent receipt; newer peer and successor changes remain untouched.
Failure remains a storage error until sync succeeds, without another persisted journal.
The existing controller removal path consumes this primitive. Captured management of saved
entries uses it directly; additive authentication remains a separate integration unit.

## Captured saved-account management

Existing settings render the controller's operation permission with its state. Reauthorization
and Cancel submit that displayed permission, and the serial owner checks it before retirement.
The permission is the existing opaque `AccountRemoval`, not a second generation or owner.
Ordinary quota updates, rotation and dashboard A → B → A do not renew it; retirement and
required cleanup do. A delayed reauthorization cannot become replacement of a healthy successor.
The UI Cancel additionally requires an unfinished authentication and a live displayed code
when one is present; completing that login does not authorize a late cancellation of its session.

Browser clicks retain the exact displayed `AwaitingUser` and controller. The owner reuses the
copy identity/generation/poll-deadline gate to return only the fixed verification URL. Activity
launch runs on Main and rechecks state/retirement after admission suspends; platform failure
returns only to that captured auth operation. Neither path looks up dashboard selection. Copy
and live Codex rename retain their existing exact code/editor fences; there is no credentialless
catalog-only Codex rename. No user-provided browser URL is accepted.

Removal confirmation also remains on its captured controller/permission. A saved retained
REAUTH_REQUIRED entry is removable without a usable credential, unlike an empty anonymous
installation. Dismissal sends no removal command, and the existing modal-open state rejects
an already captured confirmation after the modal was closed. Confirmation uses the original combined
protected/history/catalog barriers and RETAIN-then-REMOVE escalation; it does not reinterpret
an old ticket. Nonselected removal does not activate a peer. Selected removal applies the
provider-specific fallback below.

The existing Connect, Cancel, browser and removal-confirm controls expose their exact
application callback through one internal non-action semantics property. Each control
uses the same immutable callback value for ordinary `onClick` and observation; no
accessibility action is replaced. Retaining that value observes displayed authority
without retaining a framework click wrapper that can detach or change its callback.

## Rename transaction

Both saved-account providers use the same local-name editor, catalog target/duplicate
admission and settings layout. An Ollama label remains required, as on Add; Codex
retains blank/Clear for an unnamed account. Rename is addressed from settings, does not
select its target, and does not request, enroll or change quota/history or credentials.

For Ollama, the displayed callback checks its exact continuing catalog address, and
the process mutation lane and catalog check it again before the write. A pending removal
denies renaming even when settings is still open for removal retry. There is no Codex
session, partition, or name sidecar for Ollama. A single atomic catalog replacement with
directory sync and readback changes only the label. An unconfirmed write reports failure
and does not publish the new label; retry uses the catalog's existing confirmation barrier.

For Codex, the existing history storage lane owns catalog/name settlement. It first persists a
rename intent, reserving both the old and intended keys, then writes and syncs the existing
partition-bound name sidecar, then commits the new catalog key and clears the intent.
Restart replays an outstanding intent against that same partition before publishing its
name. An explicit retry with the same live editor also settles the prior intent first,
then reserves the requested key; it cannot discard or overwrite an unsettled intent.
Failure never reports successful settlement; both keys stay reserved while pending.
An unsuccessful sidecar replay leaves the name unavailable but does not block otherwise
valid credentials or revoke healthy history access: the entry, selection and reservation
are already durable. Unavailable history still grants no history capability. A later
checked restore or explicit retry can settle the same intent. While pending, sidecar
reads never import a name over the journal, even when the prior name was unknown.
Rename-only finalization failure, including after a successful sidecar write, reports
a save error without revoking otherwise healthy credentials, quota or history access.
The retained intent reserves the old and intended keys; another rename must first
settle that operation through the existing explicit retry or metadata recovery.
Initial catalog adoption/selection and required identity reconciliation commits remain
fail-closed. No name is published as settled before successful finalization.
The captured generation/partition edit authority and deletion barriers remain unchanged.

Synthetic JVM and hosted Android fixtures cover catalog conflicts/atomic interruption,
real Keystore credential readback, real SQLite records/reducer/high-water/retention
continuation, sidecar readback and interrupted rename/deletion. Holder reconstruction is
not evidence of actual process death or live-provider account identity.

## Runtime ownership boundary

`AccountRuntimeOwner` serializes construction, retains controllers by immutable entry ID
and rejects competing slot ownership. Legacy bootstrap and exact legacy addressing share
one controller even when the ID was first adopted during restoration. All retained stacks
share one serial mutation dispatcher; protected I/O remains off-lane. Each controller owns
a child job, so its shutdown drains its own admitted work without cancelling a peer or the
root. Root shutdown closes admission before draining all retained stacks. Address lookup
never retires, adopts or activates a session; accepted rotation stays with its original
store and generation after a network waiter detaches.

Each saved runtime supplies checked enrollment and exact-lifetime cancellation. Worker
ingress uses the catalog rather than selection; a same-package legacy worker can run
existing adoption before any dashboard is observed. WorkManager alone persists which
lifetimes were enrolled. A pending Add or an unavailable history binding cannot create
a new enrollment. Confirmed-but-unavailable bindings preserve an existing WorkSpec
without supplying network/recorder authority.

## Dashboard selection and display authority

`AccountCatalog.select` accepts only a saved immutable address. The selected ID is
replaced and directory-synced before the process owner publishes successor display or
network authority. Idempotent selection keeps the same `DashboardSelection` identity
but still requests quotas as an explicit action. Actual selected-entry removal selects the
first remaining entry in catalog order. For both providers, only the epoch published by
confirmed removal carries the removed account's provider type. If the watcher skips that
epoch, a later selection of a different account is not treated as removal. A Codex successor
can refresh while dormant only after a Codex removal; after an Ollama removal it requires
foreground interest. An Ollama successor uses the ordinary STARTED
foreground refresh for that exact durably committed selection and epoch. It joins an
eligible in-flight read or starts one only if the existing guards allow it and there is no
fresh live result. A stopped dashboard (including when a worker settles removal) does
not read an Ollama successor; the next normal STARTED interval can do so. Fallback does
not create a first periodic enrollment. Passive construction, cold restoration and
settings/history navigation never activate quotas.
`settings(id)` returns an independent addressed controller handle, without selecting it.

After a failed replacement or fsync, the catalog re-reads the actual file and fences the
next write until readback and current-directory sync succeed. Unreadable uncertainty
cannot be overwritten from stale memory. The observable catalog remains at its last
confirmed publication until that confirmation. Initial identity/selection failures are
fail-closed. Optional rename-finalization uncertainty keeps the existing old/new key
reservation and healthy quota access; its existing settlement path confirms the current
file instead of replaying an old snapshot or adding a rollback journal.

Each actual selection transition creates a fresh root identity in a `StateFlow`, including
A → B → equal-query A. MainActivity collects it and registers one exact STARTED lease per
lifecycle interval. Transfer removes only those captured foreground tokens and acquires
them on the selected retained controller. A transferred lease does not request quotas;
the selection or its removal fallback owns that request. A new STARTED interval can
independently refresh an eligible selection. A late STOP is idempotent and cannot
release a peer or a newer registration.
No switch calls connect, session retirement or adoption.
Accepted rotation, protected writes and admitted recorder work retain their original
controller, store and native capability. Deselection hides history without pausing or
rebinding that accepted storage; occasional missed observations remain noncritical.

History contexts capture their actual-host root check at issuance. The host checks both
the current root and recorder/request identity before using a delivered page or plot
cache. A valid account-local storage binding alone cannot make a predecessor root's page
visible again. Fresh root collection also invalidates same-phase Compose/strong-skipping
presentation; a plain latest-ID field is not the notification mechanism. These are
host-pass authorization checks, not atomic erasure of already-drawn pixels.

## Assembled account-flow verification

Native composition cases reuse actual protected Keystore and SQLite fixtures for
preseeded entries, stable runtime identities, subordinate shutdown, detached rotation,
overlapping terminal cleanup and runtime reconstruction. Auth transports and faults
are synthetic. This is coverage to verify, not a record of execution.

The v0.5.0 account-flow work uses the existing version and release conventions; this
verification does not bump the development target, authorize signing or publish a release.
Read these cases in the current candidate's hosted connected-test XML, not just as test names
or past green runs. Also require the existing hosted build, strict lint, JVM, combined ≥90%
JaCoCo instruction coverage, signed fixture, CodeQL and repository/metrics checks. Review the
actual PNGs from `AccountsNavigationTest`: `accounts-empty`, `accounts-one-unnamed`,
`accounts-two`, `accounts-dashboard-picker-closed`, `accounts-dashboard-dropdown`,
`accounts-long-narrow-dark-large-font` and `accounts-long-scrolled-narrow-dark-large-font`.
Use the closed and open picker captures to review the 4 dp gap between the provider
icon and the dropdown arrow and the current account marked as selected in the open
menu. These synthetic captures are not real-provider or manual device evidence.
A green test report is not visual review.

| Boundary | Named native cases to verify on the same candidate |
| --- | --- |
| Legacy migration, continuation, Add and local management | `AccountsNavigationTest.restoredLegacyAccountContinuesThroughAddSwitchRenameAndLocalRemoval` starts with legacy-format Keystore/SQLite data, reopens the durable catalog under a new owner, adds B through the UI, switches back to A, records using A's prior high-water, renames/removes B with A untouched, then removes A. `AccountCatalogMigrationTest.installedLegacyCredentialsNameRecordsAndContinuationSurviveCatalogMigrationAndRepeatedRestoration` also proves eviction metadata and continuation through the original segment. |
| UI targeting, duplicate subscription and opposite removal direction | `AccountsNavigationTest.rowsManageExactAliasesButOnlyDropdownSelectsAndRequestsEachPeerOncePerChange` covers settings versus dashboard selection. `rejectedAddKeepsSelectionAndSuccessfulAddReattachesAndActivatesDurableAliasExactlyOnce` covers conflicting local names versus separate aliases with identical synthetic tokens. `CapturedAccountActionsTest.liveRenameAndCapturedRemovalAcrossRootABAKeepAccountAuthorityWithoutRetargeting` removes A with B untouched; `retainedCredentiallessSavedEntryCanCancelThenConfirmRemovalAndActivateDormantPeer` covers selected removal fallback and prior reauthorization retention. |
| Late auth, read and accepted rotation | `CapturedAccountActionsTest.displayedReauthBrowserFailureCancelAndCopyStayOnAWhileBIsSelectedAndRejectSuccessor`; `CodexAdditionTest.cancellationBrowserFailureAndTimeoutRejectExactAttemptsWhileLateTerminalsCannotResurrect`; `AccountSelectionTest.heldOldUsageCannotDispatchInventoryOrPublishAfterEqualQueryABAReturn` and `acceptedRotationPersistsOnlyOriginalAAfterDisplayTransfersToB`. |
| Export/import, delayed SAF and recreation | `AccountHistoryTransferTest.nonselectedSettingsExportAndImportUseOnlyBLocalStorageAndRemainBoundAcrossBackAndRecreation` checks real replacement and continuation readback while A is untouched. `delayedPickersCrossSelectionAndRecreationWithoutRetargetingOrReusingAnUndrainedSlot` checks Activity Result registry recreation and late delivery. `admittedDormantBImportSurvivesDashboardSwitchWhileLocalHistoryReopens` proves dormant B reopens for its already admitted import without borrowing A or C. These transfer cases complement the migrated UI journey without repeating the picker fault matrix in it. |
| Activity and owner lifetimes | `AccountSelectionDisplayTest.recreationAndCreatedSavedStateKeepRootIdentityWhileOldStopsCannotReleasePeerOrSuccessor` checks Activity recreation with the same root; the legacy journey drains and reconstructs the owner to test durable restoration. Neither kills the Android process. |
| Cold background targeting and legacy enrollment | `PeriodicUsageRefreshTest.coldSystemJobUsesOnlyNonselectedEnrolledAccountAndNeverBorrowsSelection` and `workerFirstLegacyUpgradeAdoptsAnInitiallyUnresolvedLifetimeWithoutReplacingWork` check cold owner restoration and exact job/lifetime routing, not Android process death or natural scheduling cadence. |

### Separate manual checks — not run as part of this verification

Use only an owner-approved device, APKs and test accounts. Keep secrets, device codes,
real labels, private usage data and exports out of reports. Record sanitized observations,
APK hashes, source revision, device/API and outcomes in the issue or review, not this file.

1. **Actual APK update:** install a compatible earlier single-account APK, create A's local
   name and several retained observations, and record a private baseline export. Install the
   exact signed candidate over it without uninstalling or clearing data. The two APKs need
   the same application ID and signing certificate and an update-compatible version code.
   Check A is selected with its prior label, usable sign-in and retained entries/continuation;
   record a new observation after the old high-water. Add B, explicitly switch, rename and
   export/import from addressed settings, then remove each entry. Repeat from an intact
   baseline for the opposite removal order and check the remaining entry's sign-in and history.
   The native seed is not an APK install/update. CI's unsigned APK and fixture signature do
   not supply this signed pair.
2. **Real Codex:** complete device-code sign-in in the system browser and verify quota reads
   for each entry. Exercise a real refresh/rotation through the normal session flow; confirm
   the rotated session still reads after restart and the peer keeps its own sign-in/history.
   If rotation was not actually observed, leave it unverified. Synthetic transport only proves
   app-side targeting and persistence; live success still does not verify provider identity.
3. **OS process kill:** with a committed selection, background and kill the Android process,
   confirm the previous PID is gone and relaunch. Check selection, protected session and
   history restore; navigation alone must not trigger first activation or enrollment. Repeat
   with device sign-in or a file picker pending and verify the lost in-memory operation is
   not resumed or redirected to another entry; restart the operation explicitly. Activity
   recreation, finish/relaunch and in-process holder reconstruction are not this test.
4. **Physical scheduling and battery:** follow the
   [physical-phone procedure](background-refresh.md#physical-phone-check-not-run).
