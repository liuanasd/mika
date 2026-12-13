# Phase 3 | Optional Android Help lookup

This is a bounded server-side reference tool, **not** a phone action or proof of task completion. A supported technical topic lets the planner ask for `web_search`. The Relay searches a freshly downloaded public Google Help section index in memory and automatically runs `web_fetch` only on a matching article in that section. It re-plans on the original frame. No browser is opened on the phone.

## Enablement and rollback

Linux only. The operator may place a small `plan-v2-web.json` beside the configured `-model-key-file`. This file contains exactly:

```json
{"version":1,"backend":"android_help"}
```

The gateway's existing trusted-path checks apply: root/service owner, no world/group-writable parent directories or symlinks, a single regular file with mode 0600 or 0640, at most 8 KiB. Replace atomically. Remove the optional file to disable subsequent requests. Missing, malformed, inaccessible or unknown configurations disable it, without reusing previously valid settings. No gateway key, search credential, arbitrary endpoint, daemon, Caddy change or new SQLite table is required. Requests already sent cannot be recalled.

## Boundaries

- Inputs are closed public topic names, not raw queries. Only existing publisher section URLs and numeric article links learned from the matching index can be fetched. The sole URL parameter is `hl=en`. The support site can observe Relay egress IP, time, section and article, but receives no goal, model text, screen data, cookie, task identifier or phone header. The local title search term is **not** sent as a query parameter. The task's no-web constraint also removes the tool.
- HTTPS for `support.google.com` only. Reject private, special or mixed IPv4 DNS answers. Dial a checked address, validate TLS hostname, bypass no certificate checks. Revalidate strict destination, configuration and live task on requests and redirects. No proxy or ambient credentials.
- Official reference roots: [Android Help](https://support.google.com/android/?hl=en), [Android Accessibility Help](https://support.google.com/accessibility/android/?hl=en), [Files by Google](https://support.google.com/files/?hl=en). This is **not** open-web search: other apps, OEM-specific documentation, arbitrary error codes, other languages or unsupported HTML can miss. Never fall back to sending a private query. Normal on-device exploration remains available.
- No raw document, model-authored query or URL is echoed into the planner. Extract recognized public UI terms only from the matching article. These are dated, untrusted research observations; always check the current app, user restrictions and actual terminal evidence. The provider's advice does not select an Android action.
- At most one lookup per frame decision, three ledgered attempts per task, no repeat of a recorded topic, one in-flight lookup per process and a two-second minimum cooldown. A public 429/503 sets a separate cooldown of at least one minute and honors longer Retry-After. Each pair shares at most seven seconds within the existing model-step deadline. Index and article are streamed with a 32 KiB reader, up to 3 MiB decoded each. A missing or oversized result is not success. No retry loop, no automatic publishing or training.
- `progress.web_search_status` transitions: searching, fetching, found or unavailable. The only phone output is a user-facing progress summary followed by the normal step result. `control_plan_v2.trace_json` carries `Web` entries with Step, At (Unix seconds), Topic, canonical local Query, Status, index/source URLs, SHA-256 of each completed decoded response body and matched public Labels when present. Session context reconstructs bounded hints separately from provider content. Loss of network, disabled configuration, a changed page or absent matching reference cannot independently cause a native action.

## Evidence

Use a real opted-in handset and online service. Correlate the actual SSE transitions and `$.Web` array for that task with independent phone state and a successful final receipt. Do not equate a live article lookup, source hash, compilation or static inspection with real-device acceptance. No real-device result is asserted in this document.
