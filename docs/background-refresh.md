# Ordinary background usage refresh

Successful explicit sign-in, durably committed Add, a manual read or explicit dashboard
selection can enroll ordinary WorkManager periodic work for the checked **continuing local
credential lifetime**. All eligible enrolled saved accounts retain their work when deselected.
Eligibility requires the same continuing protected credentials and bound history. Opening
Accounts, settings or history, or passively restoring an entry, does not create its first
enrollment. The automatic fallback after selected-account removal requests quotas but
does not create that fallback entry's first enrollment either.
The target interval and initial delay are **15 minutes**, not an execution deadline.
Connected network and battery-not-low constraints cooperate with Android; charging,
device idle, unmetered network and battery-optimization exemptions are not required.
Doze, batching, restricted-app state, vendor policy and scheduler availability can
all delay or prevent a particular opportunity. The app does not keep a process,
foreground service, polling timer or exact refresh alarm alive to enforce punctuality.

## Ownership and admission

- One unique KEEP request per opaque lifetime; repeated explicit activation retains
  the request ID/period rather than postponing it or making duplicates.
- Work input contains only that canonical local UUID. It contains no token, account
  name, provider identity, raw response or credential-slot selector. WorkManager's
  no-backup database is the only enrollment persistence; no parallel registry is added.
- A cold worker uses the same `NativeConnection` process owner to resolve exactly one
  saved lifetime, independently of dashboard selection. It waits for protected
  restoration and a matching history binding; it never opens a peer's runtime to
  refresh it. Worker-first upgrade uses the original legacy slot and adopts its
  confirmed lifetime without replacing the existing WorkSpec.
- Passive construction/launch/restoration, settings navigation, deselection, an
  unadmitted Add and automatic selection after removal do not create enrollment.
- Removal, replacement cleanup and terminal reauthorization cancel only the captured
  lifetime's unique work, after both physical deletion barriers and durable catalog
  settlement. A cold worker with a matching physical cleanup receipt resumes only its
  owner's cleanup, not provider reads. If a catalog confirmation failure prevented
  the receipt from being written, the live exact controller can retry its failed cleanup
  ticket for that same partition once the catalog is confirmed. If both physical barriers
  succeeded but final catalog sync failed, confirmation may show that the physical receipt
  is gone and the entry was removed or unbound. The same process can still resume catalog
  settlement through the retained ticket that captured that exact unique partition, without
  repeating physical deletion or starting provider requests. Unfinished physical cleanup
  leaves the same periodic request available.
  Logout fences old requests/history immediately even before asynchronous scheduler
  cancellation settles. Rotation keeps the same lifetime. Activity STOP, Cancel and
  clean process-owner shutdown do not pretend to remove the account/enrollment.
- For a uniquely bound retired lifetime, catalog v5 publishes the `REMOVE` or `RETAIN`
  result together with an exact cancellation-only receipt. The process owner awaits
  WorkManager's `cancelUniqueWork` operation, then durably acknowledges that receipt by
  removing only it. The acknowledgement belongs to the owner, not the worker that may
  be stopped by cancellation. Catalog and WorkManager commits are not atomic with each
  other. An exact worker can trigger replay without opening any account runtime or
  starting provider reads. Opening or recovering the catalog in a cold owner also
  replays pending cancellation, even if WorkManager already cancelled the job and no
  worker remains to trigger it. Foreground registration can retry pending receipts.
- Separately, a confirmed-stale worker can request best-effort cancellation of only
  its own unique work, without the v5 receipt acknowledgement protocol. In the legacy
  `EMPTY` fallback for an unmatched worker, absence of the legacy entry and its physical
  cleanup receipt is not enough: the legacy history fence must preserve the exact retired
  UUID in `EMPTY` and the original credential slot must be confirmed clear. This
  authorizes best-effort cancellation without opening either
  runtime, even if a remaining peer is unbound; it is not proof for addressed entries.
  An exact `ACTIVE` fence permits worker-first restoration only of the legacy slot;
  protected restoration and the exact catalog binding still gate provider reads.
  Missing, unreadable, conflicting or nonmatching legacy evidence does not authorize
  restoration, repair or cancellation through the legacy fence. Unavailable storage,
  ambiguous bindings and uncertain catalog state do not prove staleness or authorize
  a fresh worker flight.
- Foreground/manual/background overlap joins the same owner flight and recorder
  ticket. No second transport, session, history store or visible observer exists.
  Worker stop/cancellation releases only its interest; another consumer and accepted
  token rotation/durable storage settlement retain their existing authority.
- If both latest endpoints succeeded less than 15 monotonic minutes ago and no
  cycle is running, periodic-only admission skips redundant requests. This cache and
  Retry-After boundary are process-local, not a cross-reboot clock inference.
- Expected errors/rate limits/storage failures finish the current opportunity and
  wait for the next periodic opportunity. There is no WorkManager `Result.retry()`
  loop. Existing A2 bounded endpoint attempts/deadlines remain in force. A scheduler
  `Result.success()` is not an assertion that endpoints or history succeeded; issue
  194's independent endpoint outcomes and durable recording receipt remain authoritative.

## Ollama Cloud (issue 298)

- A confirmed Add submits unique KEEP work for that exact saved Ollama account. On
  foreground registration, the owner also checks existing saved Ollama keys and enrolls
  eligible accounts from older app versions without fetching peers or changing selection.
  The same 15-minute interval, initial delay and network/battery constraints apply;
  Codex enrollment is unchanged.
- Ollama work has a separate name and worker class. Its only input is the canonical local
  account UUID, which names one continuing local account: a removed and re-added account
  never reuses that ID. A saved key can be replaced in the same slot. The worker resolves the confirmed typed account and reads only its
  protected slot, even if a different dashboard is selected or no Activity is running.
- The first STARTED dashboard observer and deliberate selection while STARTED can request
  one read of the confirmed selected Ollama account. A successful live response less than
  15 monotonic minutes old suppresses a new automatic read; local rows do not count as
  a live response. Display observation and Add do not trigger another verification GET.
- Foreground, manual and worker requests share one account-scoped GET and SQLite append.
  An admitted read cannot switch its account when the dashboard changes selection. Last
  observer STOP drops automatic interest, and worker stop drops only that waiter. A sole
  stopped flight is cancelled before a late reply can sample, but stop cannot undo an
  admitted SQLite write. Worker completion still follows the actual append attempt.
- A saved 401 pauses automatic and background GETs for the key lifetime. The catalog
  stores that pause, so it survives a normal process restart after commit. If the pause write
  fails, the current process fences that key and retries the metadata write on a later
  opportunity, without another GET. A process lost before the pause is durable cannot
  restore an unsaved decision. Account settings recover in place: the protected balance read
  validates the replacement without sampling history or changing enrollment or selection.
  The existing worker resumes after the exact account's pause is cleared. The checked
  credential rename precedes catalog recovery; if catalog durability cannot be confirmed,
  or the process is lost between those writes, an old pause may remain and the user can
  retry recovery in settings. This does not roll back a durably saved new key.
- An HTTP 429 with a valid Retry-After defers automatic and background admission for
  that key until the existing monotonic boundary. The boundary is process-local, not
  carried into a new process or reboot. Absent or invalid hints and other transient
  failures wait for the next eligible opportunity, not an immediate retry. Manual
  Refresh keeps its existing behavior, including bypassing the background rate-limit gate.
- A worker can resume only its own typed physical removal receipt without reading the
  provider. Once key, ciphertext and SQLite deletion are settled, catalog v7 preserves
  the same typed retirement receipt until WorkManager acknowledges cancellation. The
  process owner replays that acknowledgement after restart; peer jobs are not cancelled.
- Hosted worker-builder fixtures exercise exact cold ingress, SQLite reread, provider
  policy, cancellation and recovery with synthetic responses. They do not prove OS
  dispatch timing or phone battery behavior; natural timing and battery are issue 300.

## Process loss, reboot and force-stop

WorkManager persists ordinary work and uses Android JobScheduler on supported APIs.
A killed process can be recreated for eligible enrolled work, and boot rescheduling
can restore eligible work after reboot/unlock. Neither is an exact start guarantee.
Protected credential/history restoration still gates every cold admission; missing,
corrupt, key-lost, deleted or replaced lifetimes cannot authorize network access.

Android force-stop suppresses background execution until the user permits the app
to run again (normally by opening it). This app does not bypass force-stop or vendor
restrictions. The pinned library detects/reconciles force-stop when initialized.
On API 26–29 its `ForceStopRunnable` uses a long-horizon **exact-alarm sentinel for
bookkeeping**; API 30+ uses historical process exit reasons. That sentinel is not
periodic refresh scheduling or enforcement, and no exact-alarm permission is added.
A literal claim that no dependency ever calls an exact-alarm API would be false.

## Released dependency and manifest boundary

The pinned library is [WorkManager 2.12.0, stable September 23, 2026](https://developer.android.com/jetpack/androidx/releases/work#2.12.0),
not a snapshot or upstream-main build. [Google Maven metadata](https://dl.google.com/dl/android/maven2/androidx/work/work-runtime/maven-metadata.xml)
and the [published module](https://dl.google.com/dl/android/maven2/androidx/work/work-runtime/2.12.0/work-runtime-2.12.0.module)
identify the release. The [runtime AAR](https://dl.google.com/dl/android/maven2/androidx/work/work-runtime/2.12.0/work-runtime-2.12.0.aar)
and [versioned source archive](https://dl.google.com/dl/android/maven2/androidx/work/work-runtime/2.12.0/work-runtime-2.12.0-sources.jar)
are authoritative for this contract. Runtime contains CoroutineWorker already;
no empty `work-runtime-ktx`, RxJava, multiprocess or Room compiler dependency is added.
`work-testing:2.12.0` belongs only to the instrumentation classpath. The OS-dispatch
fixture also declares the already selected `room-runtime:2.7.0` on that classpath:
it accesses WorkDatabase, whose RoomDatabase superclass is not exported by
WorkManager's API dependency variant. This does not add a production dependency.
The released AAR requires min SDK 24, compile SDK 35 and AGP 8.6.0; this app keeps
its existing min 26 / compile 37 / AGP 9.4.1 toolchain.

Source requests exactly INTERNET, ACCESS_NETWORK_STATE, RECEIVE_BOOT_COMPLETED and
WAKE_LOCK; effective/APK/installed sets additionally retain the existing AndroidX
signature-only dynamic-receiver permission. Exactly two main-manifest removal markers
remove upstream FOREGROUND_SERVICE and SystemForegroundService. Other destructive
or protected merge directives and app variant overlays remain forbidden.

The effective component allowlist includes the following released library components;
all run in the default application process, with no external/isolated service:

| Component | Security / purpose |
| --- | --- |
| `androidx.work.impl.background.systemjob.SystemJobService` | Exported only under `android.permission.BIND_JOB_SERVICE`; not direct-boot-aware; ordinary OS job entry. Enabled by the pinned true resource and scheduling. |
| `androidx.work.impl.utils.ForceStopRunnable$BroadcastReceiver` | Nonexported, not direct-boot-aware; force-stop sentinel bookkeeping. |
| `androidx.work.impl.background.systemalarm.RescheduleReceiver` | Nonexported, not direct-boot-aware; BOOT_COMPLETED only. Manifest-disabled by default, dynamically enabled for unfinished work. |
| `androidx.work.impl.diagnostics.DiagnosticsReceiver` | Exported only under `android.permission.DUMP`; not direct-boot-aware; diagnostics action only. |
| `androidx.room.MultiInstanceInvalidationService` | Room 2.7.0 transitive service; nonexported and direct-boot-aware, default process. WorkManager does not enable multi-instance invalidation; this dormant component is retained rather than adding another removal exception. |
| `androidx.startup.InitializationProvider` | Nonexported `${applicationId}.androidx-startup`; exactly WorkManagerInitializer plus existing ProcessLifecycle/EmojiCompat/ProfileInstaller and OkHttp 5.5.0 `okhttp3.internal.platform.PlatformInitializer` metadata, each valued `androidx.startup`. Initializing the scheduler is not activating an account. |
| Existing `androidx.profileinstaller.ProfileInstallReceiver` | Exported only under DUMP, not direct-boot-aware; four existing ProfileInstaller actions. |

BIND_JOB_SERVICE and DUMP are component caller protections, **not app requested
permissions**. SystemForegroundService is absent. There is no separate process,
foreground-service type, direct-boot worker, exact refresh alarm or battery exemption.
Cleartext-off, backup/extraction exclusions, protected credentials, identity isolation
and source/effective/APK/installed permission gates remain enforced. Native installed
checks additionally inspect effective component flags/processes/caller permissions.

Strict dependency verification retains all reviewed prior hashes and adds only the
resolved scheduler graph delta in `gradle/verification-metadata.xml`, including
published variant filename-to-URL mappings; the integrity contract binds its semantic
digest. Runtime attribution includes the actual selected WorkManager, Room,
framework-SQLite, Lifecycle and futures/tracing adapters, with full source-backed
headers/licenses in the candidate catalog/corpus. A fresh release-runtime inventory
and actual APK, not this dependency list, determine the complete shipping SBOM/notices.
No standalone SQLite native engine or test-only library is asserted to ship.

## Evidence boundaries

- JVM admission tests use actual owner flights, synthetic transport/storage and
  virtual time. They are not Android scheduler evidence.
- Native TestDriver controls network/battery and initial/period-delay eligibility;
  it is neither real OS timing nor phone battery evidence.
- The minimized native OS case runs the actual registered ordinary JobScheduler job
  through SystemJobService/WorkManager/CoroutineWorker, with real isolated Keystore
  and SQLite. For bounded hosted execution it disables only that work ID's Greedy
  delayed tracker, ages its test enqueue timestamp, and uses a forced OS dispatch.
  It verifies held owner admission while the Activity is CREATED, RUNNING state,
  endpoint counts, durable completion and fresh-holder local-history reread. It
  does not directly call `doWork()` as purported OS execution, change the configured
  15-minute interval/constraints, or establish natural 15-minute cadence.
- Native scheduled-work coverage also exercises a cold nonselected account and a
  worker-first legacy binding on the original WorkInfo ID through the real JobService.
  Direct worker-builder cases isolate temporary unavailability, stale/ambiguous targets,
  cross-account cancellation, removal/reauthorization and bounded errors. They do not
  establish OS dispatch timing.
- These authored contracts require exact-head hosted compilation, lint, JVM/native
  execution, unchanged whole-handwritten >=90% INSTRUCTION union and independent
  review. Source/quick tooling/compilation alone establish none of those results.
- Parent issue 193 retains a **physical-phone minimized/background timing and battery
  check**, including OS/vendor delay behavior. Neither emulator success nor choosing
  WorkManager waives that acceptance. Fresh-holder restoration is not literal
  process-death/reboot/force-stop execution evidence.

## Physical-phone check (not run)

On an owner-approved phone and candidate, explicitly activate two accounts to enroll
them, leave one selected, and minimize the app. Without forcing a job, observe actual
background opportunities and per-entry history across multiple periods with network and
normal battery available. Verify the nonselected entry can settle its own observation
without changing the dashboard selection. Repeat with battery saver/vendor restrictions
and a network interruption, then restore eligibility. Record device/API, battery and
network settings, elapsed timings, missed/delayed opportunities and battery usage over
an observation window with a comparable idle baseline. Check that removing an entry
ends its opportunities without cancelling the surviving entry's work. Keep reboot and
force-stop observations separate from ordinary minimized timing. Do not treat 15 minutes
as a deadline or substitute forced emulator JobScheduler execution for this check.
