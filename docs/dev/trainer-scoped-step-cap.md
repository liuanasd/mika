# Trainer: a scoped step-budget regression on a real device

This is a controlled resource-limit test, not evidence of better or worse model
reasoning. Do not change the global session limit, write receipts, edit
confidence, or manually mark a strategy degraded.

1. Use a disposable native QA app. Record its exact package, version, signing
   identity and the identical goal text. Find a prior durable, authenticated
   `VERIFIED_DONE` task for that app/goal on **the same target device** with
   experience enabled. Verify there is an existing **strategies**, not
   knowledge, version 1 for this package/app version/intent, marked active by
   ordinary verified device receipts. If missing, publish a normal uncapped
   v1 canary and earn the baseline with real successful runs first. Back up the
   Relay DB according to normal deployment practice.
2. Via the existing private authenticated `POST /api/v1/trainer/strategies`
   interface, publish v2. Copy v1's fields exactly and add only the version,
   cap and source witness shown here. Use the operator's existing token-file
   loader; do not put a credential in a command argument or logs.

   ```json
   {"asset_id":"<v1 strategy ID>","version":2,"package_name":"<exact QA package>","rom_family":"<source ROM>","android_api":36,"app_version":"<installed version>","scope":"third_party","intent":"<v1 intent>","hint":"<v1 hint>","route":"<v1 route>","max_steps":1,"scope_task_id":"<real verified task_id>"}
   ```

   With the Relay checkout's existing private probe helper, a prepared JSON
   file and existing host/token-file environment (example; no key is printed):

   ```sh
   cd companions/relay/ops
   python3 - "$TRAINER_HOST" "$TRAINER_KEY_FILE" "$SCOPED_STRATEGY_JSON" <<'PY'
   import json, sys
   from pathlib import Path
   from trainer_probe import call, load_key
   host, key_file, json_file = sys.argv[1:]
   print("trainer HTTP", call(host, 18787, "strategies", load_key(key_file),
                               json.loads(Path(json_file).read_text())))
   PY
   ```

   Expect HTTP 201 / canary 60; replaying the exact publication is 200 and
   changing a cap in-place is 409. A 409 is **not** evidence of publication.
   Reject mismatched source, scope or missing eligible baseline rather than
   falling back to global limits. The installed QA version, signer, ROM, API,
   original goal key, tenant, device and current learning generation must match.
3. Start one fresh real device task with the exact enrolled goal. Leave the
   normal plan and one-shot preflight intact. Verify the platform actually
   opened the app and acknowledged the action; if it chose an immediate
   terminal answer or lacked a checked native receipt, do not call it a pass.
   A genuine first-step nonterminal launch reaches `FAILED / STEP_LIMIT`
   before the next model/action. The real device result remains `APPLIED` in
   the ledger and `confirmed=false`; verify that no second step was issued.
   Read the matching `control_trainer_events` row for v2 (`rollback`,
   `canary → degraded`, 60→35), with no regression charged to co-selected
   knowledge. A hold, cancellation, unknown outcome or a legitimate verified
   finish retains its own semantics; do not manufacture a failure.
4. From the same initial state, start the same goal a second time. Verify its
   own real task ID, v1 strategy hit, uncapped budget, successful outcome and
   platform evidence. Keep the v2 degradation record. The 2,048-step durable
   default and other actors' selections are untouched; no new service or
   public route is required.

If operationally reverting to a binary **predating scoped strategies**, retire
any live limited versions through the authorized Trainer evaluations interface
before switching binaries: old readers do not recognize the scope side table.
