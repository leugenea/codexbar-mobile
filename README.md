# CodexBar Mobile

An independent, unofficial Android phone project. It is not affiliated with or
endorsed by OpenAI or CodexBar. **The app starts in the native connection/live usage screen. Provider access remains
unofficial and identity unverified.**

## Installation

1. Download the APK and `SHA256SUMS` from the
   [latest GitHub Release](https://github.com/leugenea/codexbar-mobile/releases/latest).
2. Verify the APK's SHA-256 against `SHA256SUMS` before installing: use a phone hash
   app, or run `sha256sum --ignore-missing -c SHA256SUMS` in the download directory.
3. Open the APK and allow installation from that source when Android prompts.

In-place upgrades require the same signing certificate (SHA-256):
`c63d395d8ce30ba04bf6dd2f78d1da2badcfa8768b65079a9a508862eb775bbb`.
Production `io.github.leugenea.codexbarmobile` and debug
`io.github.leugenea.codexbarmobile.dev` install side by side with isolated data;
there is no data migration between them.

On Android 13 and later, use Android Settings → App Languages to choose English,
Russian, or System default for CodexBar Mobile. With System default (and on
Android 12 or earlier), the app follows the device language, falling back to English.

## What works today

- Default connection/live screen with truthful disconnected, loading, reauthorization,
  error and unknown states; recreation keeps the same process owner.
- **Accounts**, at the bottom of the drawer: each saved row shows a service icon and
  `Codex (local name)`. Tap a row to manage that entry without switching the Usage dashboard.
  The fixed **+ Add account** button starts Codex device sign-in; a successful, saved Add
  selects the new entry. To switch between saved entries, use the dashboard's top-right
  account picker. Switching saves the selection and requests that entry's quotas.
- Serialized session refresh/rotation with durable save before publication, bounded
  401 recovery, re-auth on terminal/write failures, and generation-isolated local logout.
- Explicit stored-session read/refresh controls; no invented token TTL.
- In Account settings, edit or clear that entry's local display name. The same Codex account
  can be added under distinct local names; a conflicting name for the same service type is
  rejected, never merged or replaced. Names and tokens are not verified provider identities.
- In Account settings, **Remove account from this device** requires confirmation before removing saved sign-in
  credentials, local usage history and the local display name. Cancel/dismiss changes nothing;
  removing the dashboard entry selects the first remaining saved entry in catalog order and
  requests its quotas. Reauthorization does not switch accounts. Local removal does not delete
  an OpenAI/ChatGPT account or cancel a subscription.
- In the same settings, [export or replace that entry's local usage history](docs/history-export.md)
  using Android's file picker. Codex and Ollama Cloud use separate JSON formats; neither
  includes names, account identifiers or credentials. Import replaces history after confirmation;
  it does not merge or read the provider.
- Live Material 3 usage windows with precise provider percentages and fractional bars,
  five-hour/weekly duration labels (including weekly-only), independent permission/limit
  flags, missing/error/stale/exhausted states and accessible status announcements.
- Local absolute reset date/hour plus minute-precision relative remainder, omitting
  zero days/hours/minutes and showing `less than a minute` below 60 seconds. Passed
  resets await refresh without zeroing usage. Absolute labels truncate to the containing
  local hour; the remainder floors the original elapsed duration to whole minutes.
- Foreground refresh after explicit activation: coalesced connect/resume/manual triggers,
  polling no faster than 60 seconds, bounded cancellable reads and server Retry-After
  deferral. Local countdown/freshness ticks do not request provider data.
- [Ordinary background refresh](docs/background-refresh.md) for all eligible, enrolled saved
  entries, not just the dashboard selection. WorkManager targets 15 minutes with network
  and battery constraints; Android may delay or skip work. Opening settings or a cold restore
  does not enroll an entry by itself.
- Read-only banked resets with provider summary/inventory counts, per-item status and
  simultaneous local absolute/relative expiry (including sub-minute and expired items).
  Empty, unknown with reasons, unsupported, inaccessible, malformed and conflicting
  inventory remain distinct; stale/error inventory retains its own successful clock.
  Counts are never recomputed from rows. No activation or purchase action exists.
- Live usage and banked sections present numeric/date/status facts with independent
  endpoint clocks, without the former raw feasibility diagnostics dump.
- Android launcher, Compose UI, JVM state tests and hosted synthetic native tests.

The connection remains **binding UNRESOLVED / identity UNVERIFIED**. Receiving
tokens or HTTP 200 does not establish account/workspace association. The original A8 GO,
recorded on 2026-10-07 in issue #48, accepted identity-unverified access, not trusted identity.
Refresh/rotation/local-logout verification on the exact candidate remains a separate
owner gate; CI uses only fake transport and synthetic data. Pending login lives only in memory: Activity
recreation and finish/relaunch share one process-owned bounded attempt; no Activity
owns or cancels it. Process death requires restarting login.
Ordinary fresh-owner restoration remains unresolved and causes no provider requests.
A previously enrolled periodic worker may read only its exact continuing local lifetime.
Launch registers the existing STARTED observer directly. An already activated process
owner may resume one bounded cycle on launch/recreation; concurrent triggers coalesce.

Banked resets are count-only: no separate amount/unit is established or needed under
the owner decision. Purchased credit balances are not banked resets. Missing/null or
unsupported availability, status or expiry remain visible limitations, never zero or
infinite lifetime. Summary counts/clocks are the C1 facts captured for the inventory
comparison, not a recomputed current total; retained inventory may be older than usage.
Refresh progress describes B2's shared read cycle, not an invented per-endpoint worker.
A dependency-free framework SQLite history adapter implements the local usage-history
contract, fed by accepted foreground usage delivery under the existing process owner. It uses a no-backup directory with 30-day
trusted-observation aging, 100,000-observation and 32 MiB complete-directory ceilings,
bounded reads and visible eviction metadata. It retains exact numeric/time facts, not
credentials, plan text or provider identity; history is sandbox-private, not Keystore-encrypted.
Local deletion is logical removal, not forensic erasure. The hosted test contract requires
close/fresh-adapter persistence proof, not process-death or backup-extraction proof.
The existing process owner now binds history to a separate opaque local credential-lifetime
partition. Fresh sign-in gets new isolation; clean protected restoration and token rotation
retain it. Logout, replacement, terminal re-auth, key loss and corrupt restoration revoke
history immediately and attempt both protected credential and history cleanup. Full local
deletion succeeds only when both durable outcomes succeed; failure/timeout remains an
explicit storage failure, with no successor admission over unsettled cleanup. Cancel/holder
shutdown retain a clean lifetime; the last foreground observer leaving revokes its runtime
history capability without deleting it. A returning observer gets a fresh capability for the
same continuing partition. Identity remains UNVERIFIED: there is no provider-account join.
The physical display-name record is tied to that opaque credential lifetime, not the stable
slot, token text or a provider profile. Clean storage restoration and rotation retain it.
Required reauthorization cleans up the old protected session/history but keeps the saved
catalog entry and its known label; explicit removal deletes the entry. A label is bounded
to 80 Unicode code points, sandbox-private but not Keystore-encrypted, and excluded from
backup like history. Saving a name makes no provider request. Drafts are memory-only;
committed names survive Activity recreation and fresh-owner restoration from app storage.
Stale editors cannot rename a successor; a storage failure is reported, not a successful save.
Real accepted USAGE observations are recorded with a live observer or admitted bounded
background storage interest; a worker does not impersonate a visible observer.
Different successful reads at equal percent remain distinct; cache replay, inventory-only
success, errors, local ticks and analytical baseline queries add no measured points.
This is sparse observed history, not a continuous record: background/error/field/clock
gaps remain explicit, with no retrospective backfill. Bounded durable work reports lost or
unconfirmed samples and categorical storage failures without replacing live quota.
An immutable bounded history/query contract supplies measured segments and separate
nominal even-distribution descriptors. Reusable per-window chart/text components render
these supplied facts without chart dependencies. The real Connection screen exposes local
five-hour/weekly history and bounded admission-order pages without activating dormant
credentials or adding provider reads. Charts distinguish measured markers/within-run edges
from dashed analytical references; exact observed-only percentage-point deltas and reset
context remain in reachable textual details. Gaps, unknown facts, corrections, reset changes
and page boundaries are not invented trends. Assembled phone acceptance is conditional on
exact-candidate hosted layout/pixel/semantics checks, independent actual-PNG review and
exact-merge checks; see the original-parent map in [Architecture](ARCHITECTURE.md).
Native chart fixtures and integrated captures are synthetic, not live-provider evidence. The native
contract exercises actual Keystore/SQLite with synthetic transport and fresh-runtime
restoration, not a previous signed APK update, literal process death or verified provider
identity. See [account verification boundaries](docs/account-catalog.md#assembled-account-flow-verification).
There is no verified-account history, permanent background/foreground service or widget.
CI debug APKs are test outputs, not signed release deliverables. Minimum Android version
is Android 8.0 (API 26).

The app declares INTERNET plus network-state, boot and wake-lock permissions needed
by ordinary WorkManager scheduling, with cleartext traffic explicitly disabled.
Explicit connection is the only entry into the
selected auth flow and two quota/reset GET endpoints; no activation/purchase, account
header, desktop impersonation or extra route is used.

Future provider work is gated separately. The [research](docs/research/m0.md)
discusses private interfaces, OAuth-client authorization, provider terms and
distribution risk. An observed endpoint or an upstream open-source license does
not grant service access or promise that a mobile integration will be supported.

## Known limitations

- Unofficial app, not affiliated with or endorsed by OpenAI or CodexBar.
- Codex usage from ChatGPT subscriptions only; no API-key usage tracking.
- Android only (Android 8.0 / API 26 or newer).
- Session expiry/rotation is verified by synthetic tests only, not live-provider evidence.
- Usage history is local to this device; no cross-device sync or automatic backup.
- No in-app license screen; `THIRD_PARTY_NOTICES.txt` and the legal bundle ship as
  Release assets.

## Build and contribute

Start with [CONTRIBUTING](CONTRIBUTING.md) for toolchain setup, quick checks,
strict dependency updates and hosted acceptance. With the documented JDK/SDK
prerequisites, a local debug build is:

```sh
./gradlew --no-daemon --dependency-verification strict :app:assembleDebug
```

Use GitHub Actions for emulator/instrumented tests; do not run them on the NAS.
Documentation-only changes still receive all declared PR gates.

- [Architecture and test boundaries](ARCHITECTURE.md)
- [Agent development rules](AGENTS.md)
- [Security and private reporting](SECURITY.md)
- [Third-party notices and open attribution gaps](THIRD_PARTY_NOTICES.md)
- [Code-quality measurement](docs/code-quality.md) and the
  [complexity/duplication chart](https://leugenea.github.io/codexbar-mobile/dev/bench/)
- [Current repository protections and recommendations](docs/repository-protection.md)

## License

[MIT](LICENSE), Copyright (c) 2026 Luckyanets Eugene. Upstream copied material
retains its own licenses and notices; see [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md).


Development builds use the isolated `io.github.leugenea.codexbarmobile.dev` package
and a `0.7.0-dev.<history count>+g<checkout SHA>` name. Hosted CI also prepares a
verified **unsigned, non-distributable release APK** as a signing input.
That CI output is not a signed candidate or published release. See
[version and release preparation](CONTRIBUTING.md#version-packages-and-unsigned-release-preparation).
