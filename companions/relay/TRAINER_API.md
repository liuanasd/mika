# Trainer HTTP contract · Phase 4

This is an internal, single-lane control interface. There is no trainer daemon or training loop in the Relay. The production perimeter does not publish these paths (a public 404 is not a Relay authentication result). Reach Relay on its existing loopback listener through the operator's SSH session, using the exact primary public Host, without Origin or Cookie. Do not change Caddy, Funnel, or public ports. Never send trainer secrets to a phone, model, URL, log, or command-line argument.

Linux: use -trainer-token-file or trainer.token alongside -model-key-file. Use a fresh, independent cryptographically random 32-byte secret encoded as mktr_ followed by 64 lowercase hex digits, optionally one LF. Protect as a single regular file (0600, or 0640 with private service group); root/service-owned parents, no symlinks or group/world writable parents. Rotate by atomic replacement; missing/invalid file denies access immediately. Send exactly one Authorization: Bearer header with this secret. Failure is 401, not a fallback to device auth. Retry a busy lane (503) later. POST requires application/json, up to 8192 bytes, exact case-sensitive fields; use asset history to reconcile an interrupted write before retry.

## /api/v1/trainer/

* POST knowledge: asset_id, version, package_name, rom_family, android_api, app_version (positive integer string), scope (system or third_party), intent and hint from the server vocabulary. See the daily review contract below for mandatory pending drafts.
* POST strategies: same with route (primary, backup or adaptive); never a URL, arbitrary prompt, key or action.
* POST evaluations: asset_id, version, operation (stale, adjust with delta, or merge with merge_into and merge_version). These legacy verbs accept neither a task ID nor a client-asserted success counter. See the separately gated operator review below.
* GET trajectories: optional exact package_name, rom_family, status, obstacle_type, web_search and steered (true/false), limit (1–24, default 12), cursor. A single trajectory per eligible terminal task. Returns per-tenant pseudonymous references, technical version metadata, bounded action/result enums and page links. Archived steps are counted, not replayed. Obstacle priority: unresolved, page_cycle, model, no_change, other, none. No raw screen, target, task text, trace, free-form reason, identity or URL. For current signed distillation grants only; holds, protected and revoked records excluded.
* GET metrics: optional package_name, rom_family, kind (knowledge or strategies), asset_id, version, cursor. Group by kind, asset and version; version 0 represents misses. Each task counts once per kind; never sum counts across kinds. Hit rate uses all eligible tasks of that kind before asset/version filtering. Success requires confirmed VERIFIED_DONE. Average elapsed seconds use creation through terminal; calls use metered tasks only. Burst breaks use bursts, regressions use tasks. Undefined ratios are null.

Both GETs accept paired positive integer UTC Unix seconds `from_ts` and `to_ts` (maximum span 86,400 seconds). The task's terminal time, not creation time, must be in `[from_ts,to_ts)`. Filtered responses echo both boundaries as JSON integers on **every** page, even empty pages. Repeat the same bounds with each cursor. Omit both for the original all-history response with no echo. The pending review queue does not accept windows.

For both GETs, follow next_cursor until absent even after an empty page; filters operate on bounded 64-index-row windows. Sum per-group totals across pages and eligible_by_kind once per page per kind, then recompute ratios. Do not average page rates. Live revocation and expiration can affect later pages. No rows is not evidence of successful training, a zero regression rate, or a device test.
Current receipt enrollment excludes revised tasks. steered=true cannot return records until a revised goal has a valid new grant and is indexed. This filter never bypasses grant revocation. Burst counts use terminal tasks with executed or broken burst flags, not individual taps.
### Daily review (v3.6, same five routes)

Only direct loopback requests without proxy forwarding headers, using the exact primary Host, reach Trainer authentication. Relay itself returns 404 for other peers/forwarded requests and 401 for an invalid or missing credential on the private path. Incorrect scope returns 403. These are distinct from a public edge 404, which must also be measured after deployment.

- Never give the operator secret to a daily worker or model. For an external producer derive a **submit-only** credential with prefix `mkdr_`; for a separate automated reviewer derive a **review-only** credential with prefix `mkrv_`. Derive offline under the operator account, from the 69 ASCII bytes of the master (no newline): `prefix + hex_lower(HMAC_SHA256(master, "mika/trainer/v3.6/" + prefix))`. Keep only the corresponding scoped secret in each protected worker environment; do not send it to an AI. Rotate/revoke all by replacing/removing the existing master file. Relay stores no additional secrets.
- Daily job: read trajectories/metrics, then POST knowledge or strategies with the existing public technical fields **plus** `"status":"pending_review"`. The submitter must supply this and cannot call evaluations. No task-scoped caps or task references in a draft. No template prose, screenshot or user data in IDs. The reserved `daily_` prefix requires a pending draft even from an operator. Only non-daily legacy operator submissions without a status continue to start at canary. Explicit canary/active statuses are rejected.
- Reviewer: GET `metrics?status=pending_review` (optional `kind=knowledge` or `kind=strategies`, `limit=1..24`, `cursor`). Returns `pending_review` in reverse insertion order with immutable version details, kind, submitted_at (Unix seconds) and `content_digest`; follow next_cursor until absent. Ordinary GET metrics remains available for comparison. No trajectories or publishing with this credential.
- For approval, a human operator **or** independent reviewer sends POST evaluations with `asset_id`, `version`, `"operation":"approve"` and the **reviewed** `content_digest` (SHA-256 as exactly 64 lowercase hex characters; no alias). This field is mandatory for every `daily_` approval. Missing or malformed daily approval digests return 400. Relay re-reads the stored candidate in the decision transaction; a same-version digest mismatch returns 409 without retiring a trial or writing a decision. Legacy non-daily approvals may omit the digest and are then version-only, not content-bound. A supplied digest is always checked. Reject with only `asset_id`, `version`, `"operation":"reject"`; this does not require the digest.
- The hash covers the compact UTF-8 JSON array `["mika-trainer-review-v1",asset_id,version,kind,package_name,rom_family,android_api,app_version,scope,intent,hint,route,status,submitted_at]` in that order (no whitespace, an empty route string for knowledge). It is a content check, not a signature or permission. Approval starts a fresh canary at 60, not active. Rejection tombstones the version. Competing decisions, stale approval, attempts to adjust/merge a draft or submit a successor before review return 409. Reposting an identical latest version reconciles the status without duplicate events. Decisions append a versioned event atomically. A queued draft does not retire an existing trial, affect live recall, or count as a successful observation.
- There is **no** cron worker or AI review daemon in Relay. The external producer and optional reviewer run separately. Use pending-review list and metrics for a digest; only authenticated real device outcomes drive promotion (≥2) and regression rollback.

#### External daily producer

`ops/mika_teacher_cron.py` runs once with Python 3 on the private host. Keep `ops/trainer_probe.py` alongside it for the loopback client. Supply the public package, release and platform scope explicitly. This example reads eligible records and prints a count-only digest with an optional public hint.

```sh
python3 ops/mika_teacher_cron.py --host relay.example \
  --submitter-token-file /run/secrets/mika-submit-only \
  --package-name org.example.reader --rom-family OriginOS \
  --android-api 36 --app-version 123 --scope third_party --date 2026-12-14
```

Use `--date YYYY-MM-DD` for one Asia/Shanghai calendar day (Python 3.9+ standard-library zoneinfo with system timezone data). The example covers 2026-12-13 16:00 UTC inclusive through 2026-12-14 16:00 UTC exclusive. Omit the date only for a read-only `historical_diagnostic`; this cannot submit or produce a daily draft. An explicit date never falls back to history. A legacy HTTP 200 without matching integer echoes, a truncated scan, or an unavailable timezone stops the dated run before submission.

The worker accepts only a protected submitter credential. It follows up to 64 pages per read, including empty pages. The metrics counters cover the package and ROM. Failure evidence additionally matches the API and app version. At least two eligible samples and two distinct failures with the same navigation obstacle yield one recovery hypothesis. Only an explicit `--submit` with a valid date can send it to `knowledge` as `pending_review`. The date does not alter the deterministic draft ID: retries reconcile without reviving rejected decisions. An interrupted submission requires checking the private review queue before retry. Scheduling and reviewer decisions remain external.

#### Human and independent review, not installed automatically

For a strategy candidate, run the producer separately with `--kind strategies`.
Two distinct eligible failures classified as `model` produce only an adaptive
routing hypothesis. It cannot change the upstream address, grant a step cap,
or override provider backoff. The default `--kind knowledge` still covers the
two navigation obstacles. Each run can submit at most one pending candidate.

Run `ops/mika_teacher_review.py` separately, under the review account, with
`--host <primary-host> --reviewer-token-file <private-review-only-file>`.
With no selection, it prints up to 24 daily candidates, aggregate counters and
opaque content-bound tickets. Counts describe eligible history for the same
package/ROM/kind, not a daily or version-specific success rate. The digest
contains no package names, trajectory IDs, task text, keys or screenshots.
A full page with `truncated:true` needs another read once entries are decided.

- Human: append `--approve <ticket>` or `--reject <ticket>`.
- Independent reviewer: pass the restricted digest to the separately configured
  reviewer, never the credentials. With `--decision-stdin`, feed only a single
  JSON object, `{"ticket":"<64 lower-case hex>","operation":"approve"}` (or
  `reject`). The script never contacts a model or installs a scheduled job.
  An independent reviewer must be separately configured; having the script is
  not evidence that such a reviewer is running.
- Both flows preview only, unless `--apply` is explicitly set. The client
  re-reads the immutable pending version, matches the entire content and
  timestamp, verifies the Relay digest locally and submits the same digest
  only for approval. Older queues without the digest can still be inspected
  or rejected; approval requires a refreshed, digest-capable queue.
  The helper never turns a draft directly active. Busy, interrupted, conflicting or already decided writes
  require a fresh queue check; the helper never retries an uncertain mutation.
  Non-daily drafts remain available only through the normal operator process.

#### Operator-only review of a routed strategy canary

Only the private operator (`mktr_`), not the producer, independent draft
reviewer, phone or model, may use the following **POST evaluations** verbs.
They do not change the older verbs, approval or ≥2 promotion rule. Task IDs
must already be known from the operator's own authorized sessions. Keep them
inside the request body, not URLs or logs. There is no new discovery route.

1. Before starting the trial, submit `operation=bind_strategy`, `asset_id`,
   `version` (latest canary), `baseline_version` (older current active) and
   `baseline_task_id`. Both versions must be uncapped, on the same platform,
   app version, scope, intent and hint, differing only in route (backup vs
   adaptive). The baseline must have run while active and completed before
   creation of the candidate, including the pending stage. The unscored
   candidate (60) must already be approved or a permitted legacy canary.
   A successful bind records one keyed commitment, not a score or a lock.
2. Use a fresh task started in a **later Unix second**. To preview, submit
   the same fields with `operation=compare_strategy` plus `candidate_task_id`.
   Within 24 hours, the **only** scoring event following binding must still
   be the first verified candidate success (65). No intervening adjustment,
   approval change or promotion is allowed. A read-only preview returns
   versions, status, `baseline_calls`, `candidate_calls`, `retire_eligible`
   and, only if calls increased, a short-lived opaque `review_digest`.
3. Only upon an explicit operator decision, repeat the comparison fields
   with `operation=retire_strategy` and that exact `review_digest`. Relay
   rechecks the live version, state, evidence and authority in the decision
   transaction. Only this shared canary becomes stale. Its score remains 65;
   the old active stays eligible. An audit insertion failure rolls back the
   decision. Replays/conflicts return 409. Do not retry uncertain writes
   automatically; reconcile privately first.

The evidence consists of separate confirmed device-terminal ledgers, both
with real routed, applied actions and one validated successful metered call
per step. The two actor/goal scopes (tenant, device, app signer, normalized
goal MAC, platform and live consent epochs) and final target resource must
match. Holds, revisions, unused advice, failed calls, retries, web/burst
mixing and incomplete evidence do not qualify. The keyed commitment and
decision bind immutable version contents, event identities and trace digests.
Only MACs and version references are added to the existing event log. Neither
task IDs, screen or goal data nor caller-provided outcomes appear in the report.

This is one matched **successful-path call-count comparison**, not a
randomized holdout, a model-provider identity test or evidence of causal
regression. A goal/resource match does not certify identical screen content.
There is no automatic penalty, change to online routing, or freeze of ordinary
promotion while the operator decides. Automated rollback would require repeated
matched trials with predeclared objective failure criteria, controlled starting
state, timing/cache isolation and a trustworthy independent outcome witness.

#### Explicit automatic rollback experiment (off by default)

This is separate from manual cost review. On the same private evaluations
route an operator (`mktr_` only) may use **arm_strategy** instead of
`bind_strategy`, with the same fields. This grants one narrowly defined
experiment for 24 hours. It requires an unscored backup canary (60), the
previous active adaptive version of the **same** asset, and the latest
successful active receipt for that actor from the preceding 24 hours,
completed before submission of the candidate. Version metadata including
scope, hint, app version and platform must match. Configured primary/backup
must have distinct protected backend and model pins. Approval of a draft
never arms this path. **disarm_strategy** with just `asset_id` and `version`
revokes a live arm without changing the score. A new trial needs a new
reviewed version, not a recycled arm. Neither verb executes a phone task.

- Control: a short (at most five steps) authenticated native read ending in
  an independently re-read terminal control. Only open, observe and back
  before finish. The old adaptive route was used on an applied action;
  the last successful decision had no repeated page or cycle.
- Trial: the same actor, app signature, normalized goal, grants and consent
  epochs. Each actual metered request must have gone directly to the pinned
  alternate with matching response identity. No fallback, retry, vision,
  multi-card advice, write, hold, revision, budget failure or external data.
  After launch, match every control-page digest and preceding action against
  the authorized baseline. Re-key fresh observations using the old task ID
  only in memory. On the page that previously supported a verified read,
  the alternate instead issued a checked **back** with explicit NO_EFFECT,
  then an explicit NO_SAFE_PATH decision on the unchanged controls with
  device NO_PATH failure. Missing capability, defaulted failure, different
  content or an effective return is not a sample.
- Three separate non-overlapping sessions are needed: distinct task IDs,
  issued action IDs and fresh terminal frame IDs. Recheck both prior
  authenticated ledgers, live authority, keyed witnesses, exact arm, current
  canary, config and control in the final receipt transaction. The first
  two exposures do not change the score. The third applies one -25,
  60→35 (<40), degrading **only the approved shared canary**. The rollback
  event carries a keyed evidence commitment and the older compatible
  version remains eligible. Audit failure rolls back the whole learning
  savepoint; normal task completion stays authoritative. Restore via a
  separately reviewed new version, never by resurrecting an old receipt.
- No arm, no valid control or unsettled authority means no automatic
  strategy penalty. Live promotion still uses its existing ≥2 success rule;
  an intervening score change, promotion or operator decision invalidates
  this arm. This limited comparison is not a randomized trial, proof of
  provider infrastructure, or a general verdict on all failures. No cost
  signal, generic NO_EFFECT or provider error can suffice. No production
  schedule, deployment or device outcome is implied.

### Device preference (V2 anonymous experience)

The authenticated device negotiates `X-Mika-Experience: v1-on` or `v1-off` on V2 steps and state calls. Omitted header preserves the older protocol. An eligible current client starts on by default. `GET /api/v1/auth/device` returns `experience_enabled`; authenticated `POST /api/v1/telemetry/feedback` with `X-Mika-Experience-Policy: v1` accepts only `{"enabled":boolean}`. No per-task or revision signature is required for this lane. The preference is device/tenant bound, not shared between devices.

Turning off blocks new Trainer evidence and reuse, including prior generations. A fresh opt-in starts a new policy epoch; it cannot re-open inactive evidence. The existing independent witness and emergency learning pause remain mandatory. In-flight ordinary actions can continue without learning; previously issued learned navigation is still checked against the live policy. The older signed private sample/worker path is not granted by this switch. The authenticated Trainer output is pseudonymous and closed-enum only; anonymous-lane trajectories omit all page and control references, and metrics use counts, status and durations only. The switch does not weaken protections for passwords, verification codes, payments or explicitly forbidden actions.

#### Read-only comparison for one pending ticket

The queue summary labels its existing counters `basis=all_history_package_rom_kind`.
For a bounded comparison, select an opaque ticket from this private queue and
a **completed** Shanghai day explicitly. Run the same reviewer command with
`--compare TICKET YYYY-MM-DD`. This mode accepts no `--apply` or decision flag.
It requires a digest-bearing ticket, checks it again at the end and reads
only `metrics`. It starts at most 64 requests and starts none after 30 seconds.
Busy, incomplete, stale or malformed reads fail without producing a partial report.

- `selected_day` and `previous_day` are adjacent Asia/Shanghai terminal-time
  windows with UTC bounds `[from_ts,to_ts)`. They summarize the same package,
  ROM and kind across app versions and API levels, not a control group.
  Never combine the two kinds. `eligible` counts once per kind per task;
  `verified` counts confirmed completions, including those without an asset hit.
  `model_calls` counts only the `metered_tasks`; null means none were metered.
- `candidate_version_rows` is a count of matching asset ID and version rows
  within each cohort, normally zero for a pending draft. It is not a score.
  The operator-selected day is **not** bound by the candidate digest.
  The current interface has no independent holdout attestation or current
  confidence field, so `holdout=not_attested`, `confidence=null` and
  `candidate_effect=null`. No claim of causal improvement follows from these
  counts. Live eligibility can change between reads; this is not one snapshot.
