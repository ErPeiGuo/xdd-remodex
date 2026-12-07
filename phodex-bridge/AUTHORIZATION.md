# Local authorization management

The bridge owns authorization maintenance through `src/auth-profiles.js` and
`src/auth-profiles.py`. `src/auth_store.py` handles credential storage and version
comparison. `src/auth_restarts.py` schedules, verifies and records local restarts.
The connected local runtime determines the Codex home used by phone RPCs.

## Storage and interfaces

Existing files are retained: `auth.json`, `auth-profiles/<positive numeric ID>/auth.json`, and
`auth-profiles/maintenance/`. All mutations take the shared `manager.lock`;
credentials use private temporary files, atomic rename and file/directory fsync.
A conflicting operation returns `MANAGER_BUSY`. Revision checks reject stale
phone selections with `PROFILE_CHANGED`.

`account/profiles/list` also returns `restartHistory` and `supportsManualRestart`.
`switch` and `restart` return a queued or failed operation record with an operation
ID. Account RPCs use the same paired bridge routing:

| Method suffix | Parameters | Result |
| --- | --- | --- |
| `status` | none | Registered profiles, active identity match, maintenance metadata |
| `check` | `profile`, `revision` | File structure and token timestamp metadata |
| `import` | `profile`, `revision`, `sourcePath` | Import/replace a numbered slot from a completed protected workspace upload |
| `rename` | `profile`, `revision`, `displayName`, `expectedName` | Set or clear the library label with a stale-edit check |
| `remove` | `profile`, `revision` | Remove an inactive entry from the list and scheduler; retain a private recovery copy |
| `export` | `profile`, `revision` | Private snapshot path for the existing protected workspace file transfer |
| `restart` | none | A queued or rejected manual restart with its own operation ID |

The library can start empty. Status returns the available `nextProfileId`; import
with that ID, revision `missing`, and an optional label (`displayName`, possibly
empty) creates the file and label together. A concurrent creation requires a
fresh status read. The host also discovers existing numeric directories, including
the original 1, 2 and 3. Removed IDs are reserved under `maintenance/removed/`.
Labels live in `label.json` alongside the credential. File metadata includes
the account name and email when available in local token claims. An absent claim
is returned as null; displaying these fields does not perform a token refresh.

Import uses revision `missing` only for an absent slot; replacement saves the
prior file privately. `check`, `export`, and `refreshToken` also accept `current`.
Metadata never returns token values. `valid_by_timestamp` only describes token
timestamps, **not** verified server acceptance. `query` obtains account/usage
information without forcing token rotation. Current-account manual refresh goes
through the connected Codex runtime. Inactive refresh uses an isolated Codex home
and commits new credentials only after validation and a revision check. Failed
commits keep the newly issued file in the private recovery directory.

Switching synchronizes matching current-account library entries only when the
current credential version is strictly newer. Equal or unknown order preserves
the library file. The comparison uses `last_refresh`, falling back to access-token
`iat`. The same rule applies during daily maintenance.

## Codex restart and recovery

For a Linux systemd installation, the Android authorization page offers
**Restart Codex** and **Restart history**.
Manual restart uses the current authorization. Account switching and manual restart
both verify the configured local Unix socket and the reported daemon management
backend before scheduling a worker with a three-second countdown. The worker checks the same socket and owner
again under `manager.lock`, then checks that the selected credentials still match
the queued revisions. Switching writes the target authorization only at this
point. Restart success requires a passive account check against the connected
runtime. A running process or a changed file alone is insufficient evidence.

An absent exported token is an **unconfirmed identity**, not an account mismatch.
When the old account cannot expose a token (for example, Codex has cached a
permanent refresh rejection), an explicitly requested switch may continue only
after the live `config/read` confirms file storage in this exact Codex home and
the process owner and queued file revisions are rechecked. External-token,
keyring, automatic/unknown storage and ambiguous home configurations do not take
this recovery path. RPC failures retain their original diagnosis; a positively
different account still blocks the switch. Restart records include `sourceIdentity`
and `targetIdentity` observations without credentials. Missing identity after
restart returns `RESTART_ACCOUNT_UNCONFIRMED` and retains recovery evidence;
only a confirmed target can be reported ready. Reads never force token refresh,
although Codex may perform its own credential maintenance during an auth read.

Each operation updates its own private record in `auth-profiles/maintenance/restarts/`.
It includes the operation ID, action, target profile, timestamps, attempt,
result, stage, sanitized original diagnostics and recovery outcome. The host
retains 30 new records and the phone displays up to 10 recent records, including
the last legacy result when available. A confirmed runtime can show the latest
legacy operation as recovered while keeping its original failure. A new manual
restart carries a link to the immediately preceding failed operation when one exists.

The worker can restore the original authorization when the old runtime account
is confirmed and the exact bytes installed by this operation are still present.
When the outcome is uncertain, the worker retains the previous authorization in
the private `auth-profiles/maintenance/restart-recovery/<operationId>/` directory
for operator recovery. History contains diagnostic evidence and recovery status.
After a timeout or an interrupted worker, check history before retrying. A manual
restart uses the authorization then on disk and creates a separate record. The phone shows the observed owner. For a dedicated systemd service, the Unix
listener must be the service main PID in the exact control group. For a verified SSH or direct listener, **Restart Codex** relaunches the original
installed executable, arguments and working directory with the same environment.
The worker checks the same-user listener again before stopping it and confirms
the new listener and on-disk account before reporting completion. For a direct
listener that is still draining after three seconds, the worker sends a second
shutdown signal through the same pidfd to request immediate Codex shutdown.
If stopping timed out, a later list refresh can confirm recovery by verifying
a replacement direct listener and the selected account. History retains the
original failure. No daemon
installation or boot registration is needed. A new direct process has a detached
session and writes to the local Codex server log. For these instances, **Set up daemon management** requires separate confirmation
for that listener and the selected authorization. The worker rechecks both before
signalling that process and starting the official daemon. Unknown launchers require
host-side verification.

The phone polls persisted stages through `account/profiles/restart-progress`.
After reconnecting it reloads the latest operation. When the live account differs
from the selected file, the authorization page reads its weekly quota on entry,
with a five-minute refresh interval while visible. The existing refresh action
forces a read. Quota is attributed to the verified runtime identity.

When the phone cannot reach the bridge, run these commands on the Codex host
from the server checkout or release directory. Supply `--home` if the runtime uses
a different Codex home. `--start-if-stopped` allows the daemon manager to start
Codex when the local control socket is confirmed offline.

```sh
/usr/bin/python3 phodex-bridge/src/auth-cli.py restart-history
/usr/bin/python3 phodex-bridge/src/auth-cli.py restart
/usr/bin/python3 phodex-bridge/src/auth-cli.py restart --start-if-stopped
```

## macOS restart ownership

On macOS a bridge-owned stdio child can be restarted through the existing
account operations. The worker uses inherited local pipes to check the live
account and request replacement of the exact child generation. It retains the
account lock across the countdown, file write, replacement and verification.
No network listener or new persistent service is created. A shared canonical
Unix endpoint is eligible when the Codex daemon manages it or when its peer is
the main Codex executable of a verified user launchd job. A detached worker
rechecks ownership before switching. An unmanaged external listener has no
automatic restart action.

## Daily maintenance

### Credential provenance journal

The host keeps `maintenance/credential-audit/` separately from the phone's
refresh/restart summaries. `events/` retains at most 2,048 events, each at most
32 KiB, and removes events older than 90 days when writing. The rolling journal
is not a promise of 90 days of history on a busy host. Unchanged observations
produce an hourly heartbeat, not a full log every minute. Conflicting sync
decisions are logged when they change and otherwise hourly. `observations.json`
stores the latest file observations and last check time.

Events correlate operation IDs, restart/refresh IDs, source/destination paths,
account/login/credential generation references, issue/expiry/refresh timestamps,
sync decisions, and before-write/read-back outcomes. References are HMACs with
a private host-local key, not token values or plain token hashes. They never go
into status RPCs or phone metadata. Files and key are private; they are not release
artifacts. Error evidence retains original stage, type, RPC/HTTP codes, cause and
suppressed diagnostics; overlarge events explicitly mark truncation.

`file_observed` reports a baseline or change with `writer=not_attributed`: observing
a new file does **not** prove which Codex process/host produced it. Refresh and
switch events provide attribution only for operations the bridge executes.
`write_planned` without `write_verified` is an incomplete operation, not proof of
success or failure. `write_failed.intendedFilePresent` distinguishes a write that
failed before commit from one whose new credential is present despite a later
fsync/audit failure. Original errors remain errors in either case.

Current maintenance's timestamp-based status is explicitly recorded as not
verifying provider acceptance. Reads do not force refresh. Existing refresh history
continues tracking actual refresh attempts; daily decisions include active-account
skips, prior attempts, revocation skips and failures. A corrupt unrelated file is
recorded as a failed observation rather than silently reported absent.

Read the latest 50 events locally (does not refresh or change credentials):

```sh
/usr/bin/python3 phodex-bridge/src/auth-cli.py credential-history
```

These records begin when deployed; they cannot reconstruct earlier missing
writes or observe another host's credential changes. A change overwritten between
two checks may not be observed. Keep the key with private diagnostics if matching
generations later, and do not publish credential-audit files to GitHub.

The Android **Settings → Account and authorization** page displays scheduler
checks, daily maintenance, current-account synchronization/fallback status and
sanitized failure details. Add authorization opens a display-name field and the
system document picker. Existing entries can be renamed; inactive ones can also
be replaced or removed through their file menus. File menus provide timestamp
checks and export through the existing protected file transport to a user-chosen
document destination. Imported files are limited to 64 KiB before upload.
Reading this page and refreshing the list never force token rotation. Existing
quota queries, explicit token refresh and verified account switching remain.

`src/auth-maintenance.js` starts with the bridge: first check after 15 seconds,
then every minute. The due time is 04:00 Asia/Shanghai. A late bridge startup
recovers that day's due work. Set `REMODEX_AUTH_SCHEDULE_ENABLED=0` to disable this
owner when deliberately running another scheduler.

The active account is checked every minute, including before 04:00 and after the
daily job. Newer current credentials are synchronized to matching library slots.
Within 15 minutes of access-token expiry, Remodex may ask the connected Codex to
refresh and persist the active credentials, then immediately synchronize matching
slots. This fallback is attempted at most once per Beijing calendar day per
account, with the attempt persisted before rotation. Healthy credentials do not
rotate. Newer or ambiguous library versions stop fallback and report a conflict;
the bridge never injects a possibly stale library token into the live daemon.
Manual current-account refresh also synchronizes matching slots immediately.
`last-active-maintenance.json` records this check separately from the daily job.
Inactive
accounts have at most one automatic attempt per Beijing calendar day, including
failed attempts. The attempt is persisted **before** requesting rotation; both
existing per-slot records and account-identity records are honored. Normal manual
refresh also records an attempt, so the daily job does not immediately repeat it.
Successful completion and the next due time survive bridge restart. A crash after
an attempt does not authorize another automatic attempt that day.

An explicit refresh-token revocation from Codex is reported as
`REFRESH_TOKEN_REVOKED`. Both automatic refresh paths skip that credential on
future checks. The private record preserves the original diagnostic and follows
the refresh credential across file rewrites and alias changes. Importing a
different refresh token makes the profile eligible again under the normal
schedule. A bare HTTP 401 or other unconfirmed failure keeps the ordinary retry
schedule.

`maintenance/remodex-scheduler.json` records the successful scheduler heartbeat,
process and instance IDs. `state.json` holds attempts and schedule state;
`last-remodex-run.json` holds per-profile results. A heartbeat is evidence of a
check at its timestamp, not proof that its process is still alive. Validate its
PID against the running bridge when diagnosing takeover.

Do not run a legacy refresh timer alongside this scheduler. When migrating, first
back up the old code and service configuration, dry-run the due work, verify the
new owner's heartbeat and restart recovery, and only then disable the old timer.
Configuration rollback must preserve all credentials and recovery files produced
since deployment; do not restore stale tokens from a deployment backup.

## Diagnostics and local operations

Errors retain operation, stage, type, cause/context, stack, suppressed cleanup
errors, and available RPC/HTTP/OS codes. Known credentials and bearer/JWT strings
are redacted. Detailed refresh diagnostics are private and bounded, with explicit
truncation markers. HTTP 401, HTTP 403, timeout, malformed responses and failed
disk commits remain distinct; none alone is treated as proof of token expiry.

### Refresh history and unread reminders

`maintenance/refresh-history/<operation-id>.json` records each manual or automatic
refresh separately, before rotation begins. It records source, profile, timestamps,
duration, phase transitions, before/after expiry metadata, credential-change and
commit evidence, and sanitized diagnostics (including cause, suppressed errors and
available HTTP/RPC/OS codes). It never stores credentials. Diagnostics are limited
to 256 KiB per record with an explicit truncation marker; at most 512 operations
and 90 days are retained. Atomic writes use the existing authorization lock and
private storage permissions. A later locked maintenance run marks unfinished
operations interrupted, with an unknown outcome; it does not blindly repeat them.

`maintenance/refresh-daily/YYYY-MM-DD.json` retains 90 daily scheduling reports,
including skipped profiles and reasons. The scheduler heartbeat retains the latest
failed profile state across waiting ticks and bridge restarts. Manual success also
updates the success timestamp. Reading these records never refreshes a token.

Paired Android clients use `account/profiles/refresh-history` (optional
`operationId` for detail). The list carries up to 512 summaries; diagnostic details
are capped at 24 KiB for the phone, explicitly marked if truncated. This endpoint
is read-only and does not wait for the rotation lock. A retained pre-upgrade failure
is identified as legacy; missing historical attempts are not reconstructed.

Android checks after connecting while foregrounded, and then once per minute.
Unseen failures open a global reminder across screens. Dismissal defers it until
the next foreground entry; explicit acknowledgement persists per paired device
and operation ID. Reading does not clear the fault or delete evidence. A later
successful refresh does not silently acknowledge an unseen earlier failure. The
account-management page also provides a history entry. This is an in-App reminder,
not an OS push notification while the App is terminated. Read IDs are local to the
installation; clearing App data may show retained failures again.

Codex 0.172.0 can return a normal `getAuthStatus` response even when the internal
refresh request failed. Remodex therefore verifies renewed credentials and disk
commit instead of treating RPC success as renewal. If Codex exposes only an HTTP
status, report `TOKEN_REFRESH_HTTP_REJECTED` and preserve the verification failure
as cause; do not invent an expiry/revocation reason.

Run these from `phodex-bridge` (the default home is `~/.codex`):

```sh
/usr/bin/python3 src/auth-cli.py status
/usr/bin/python3 src/auth-cli.py refresh --dry-run
/usr/bin/python3 src/auth-cli.py switch 2 --dry-run
```

`refresh` obeys daily scheduling. Local `--force` deliberately overrides it and
may rotate inactive credentials; it is not exposed as a phone maintenance RPC.
The direct Python entry accepts explicit `--home` for isolated test fixtures.

Tests use synthetic tokens and an isolated fake Codex executable, never a real
account rotation. They cover normal bridge routing, protected upload/export,
manual refresh, switch/restart, concurrency, daily recovery, error evidence and
failed-commit credential recovery:

```sh
/usr/bin/python3 test/auth-profiles-test.py
node --test test/auth-profiles.test.js test/auth-maintenance-integration.test.js test/bridge-desktop-ipc-integration.test.js test/auth-file-info.test.js
```

### Quota reset cards

The paired client calls `account/profiles/reset-card` with a specific credit ID. The host checks the running identity for the current account, or opens an isolated Codex with the selected saved profile and revision. Each step runs under the authorization manager lock and reads the ordinary Codex weekly quota and current card details. Missing or ambiguous quota, unavailable cards and unverifiable identities block redemption.

An initial request only returns a result or a short-lived confirmation. At zero remaining, one confirmation is required. Above zero through 5% inclusive the host issues a second confirmation. Above 5% no confirmation is issued. Single-use confirmations bind the account, subject, profile, card and remaining percentage, expire after two minutes and are saved atomically on the host. The native consume call always identifies the card and uses an account/card-specific idempotency key. The paired router rejects direct native consume requests. After an uncertain result, read quota and card status before starting another attempt.

## Validated file and text editing

The Android authorization editor supports file selection and JSON text for both
new profiles and inactive profile replacements. Editing first exports the exact
selected revision through the existing protected file transfer. Credential text
is volatile UI state, excluded from saved instance state and diagnostics; the
editor uses a secure window. Text and file submissions share the 64 KiB bound,
ChatGPT structure checks and protected upload/import route. Older bridges without
`supportsValidatedImport` cannot save from this editor.

Import now initializes an isolated Codex home, reads the account without forcing
a refresh, and verifies quota access before committing. Zero quota is still valid
authorization. This verifies current provider acceptance, not future refresh-token
validity. Codex can refresh automatically during those reads: the importer rereads
that isolated home's `auth.json` after closing the runtime and commits the resulting
credential, never blindly reusing the upload. Account identity and the target's
revision/active status are rechecked before the atomic library write. Current
Codex credentials are not replaced and no account switch is performed.

Failed validations or commits retain their isolated credentials privately under
`maintenance/import-validation/` for recovery, including automatically renewed
credentials. Ten retained operations block additional imports with
`RECOVERY_REQUIRED` until inspected. Successful commits retain the old library
file under `maintenance/imports/`, then remove the validation workspace. A failed
post-commit status update/cleanup still reports its stage and does not erase the
saved credential. Original RPC errors, stages and cleanup failures are preserved;
credential values are redacted. A successful validated import replaces stale
maintenance status while leaving historical diagnostic records intact.
