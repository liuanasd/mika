# Phase 3 | Public technical lookup

This is a bounded server-side reference tool, **not** a phone action or proof of task completion. The planner may request `web_search` using composable public vocabulary. The Relay automatically runs `web_fetch` on a matched reference and re-plans on the original frame. No browser is opened on the phone.

## Enablement and rollback

Linux only. The operator may place a small `plan-v2-web.json` beside the configured `-model-key-file`. No new service or API key is required. For keyless technical search:

```json
{"version":2,"backend":"public_tech"}
```

The gateway's existing trusted-path checks apply: root/service owner, no world/group-writable parent directories or symlinks, a single regular file with mode 0600 or 0640, at most 8 KiB. Replace atomically. Remove the optional file to disable subsequent requests. Missing, malformed, inaccessible or unknown configurations disable it, without reusing previously valid settings. No gateway key, search credential, arbitrary endpoint, daemon, Caddy change or new SQLite table is required. Requests already sent cannot be recalled.

## Backends

- `public_tech`: [Stack Exchange advanced search](https://api.stackexchange.com/docs/advanced-search) using typed platform, app, topic and issue slots. Defaults to Android Enthusiasts; selected app topics use Web Applications or Super User. No arbitrary text, identifiers, content or model-generated URLs are sent. The publisher sees canonical public terms, site, timing, IP and selected question ID. After validating the returned site, public URL, numeric ID and topic, [fetch answers](https://api.stackexchange.com/docs/answers-on-questions) by that ID alone. Keep only recognized interface terms, public question and answer permalinks and response digests. No personal profile, answer text or HTML is persisted. User-authored advice is not verified fact. This is a scoped cross-site technical index, **not** unrestricted internet coverage.
- Respect [Stack Exchange throttling](https://api.stackexchange.com/docs/throttle): process-local request hash suppression for 60 seconds, shared backoff/Retry-After and a 24-hour pause on reported exhaustion across all three sites. No API key rotation. A miss or unavailable source may use Android Help within the same time budget for a supported topic with no third-party app slot. This is a distinct fallback, never a primary search success.
- `{"version":2,"backend":"searxng","endpoint":"https://<operator-authorized-public-host>/search"}` is an optional alternative only for an existing, authorized [JSON-enabled SearXNG](https://docs.searxng.org/dev/search_api.html) installation. The placeholder is intentionally invalid. No service discovery, public instance rotation or private addresses. The engine and its upstreams can see the reconstructed public search terms. Only freshly returned, exact HTTPS help article routes in `planV2HelpRoutes` can be fetched. No search terms, cookies or referral headers are forwarded to those publishers.
- `{"version":1,"backend":"android_help"}` still selects only the original publisher index search. Its local search term is never sent as a URL parameter. Official index and matched numeric article URLs receive only `hl=en`.

## Boundaries

- No goal, model prose, screen data, cookie, task identifier or phone header leaves the search adapter. Explicit no-web constraints remove the tool. Unsupported public vocabulary is a miss, not a reason to reject a task.
- HTTPS only. Reject private, special or mixed DNS answers across IPv4 and IPv6. Dial a checked address, validate the original TLS hostname, revalidate configuration and live task. Refuse every redirect, including login and challenge pages. No proxy, ambient credentials or bypass attempts.
- Official reference roots: [Android Help](https://support.google.com/android/?hl=en), [Android Accessibility Help](https://support.google.com/accessibility/android/?hl=en), [Files by Google](https://support.google.com/files/?hl=en). This is **not** open-web search: other apps, OEM-specific documentation, arbitrary error codes, other languages or unsupported HTML can miss. Never fall back to sending a private query. Normal on-device exploration remains available.
- No raw document, model-authored query or URL is echoed into the planner. Extract recognized public UI terms only from the matching article. These are dated, untrusted research observations; always check the current app, user restrictions and actual terminal evidence. The provider's advice does not select an Android action.
- At most one lookup per planning attempt, three ledgered attempts per task, no repeat of a recorded query, one in-flight lookup per process and a two-second minimum cooldown. A public 429/503 sets a separate cooldown of at least one minute and honors longer Retry-After. At most 4.5 seconds for technical search plus fetch, seven seconds including fallback within the existing model-step deadline. JSON is limited to 128 KiB per response, SearXNG result pages to 384 KiB and Android Help pages to 3 MiB streamed via a 32 KiB reader. A missing or oversized result is not success. No retry loop, no automatic publishing or training.
- `progress.web_search_status` transitions: searching, fetching, found or unavailable. The only phone output is a user-facing progress summary followed by the normal step result. `control_plan_v2.trace_json` carries `Web` entries with Step, At (Unix seconds), Topic, canonical local Query, Status, index/source URLs, SHA-256 of each completed decoded response body and matched public Labels when present. Session context reconstructs bounded hints separately from provider content. Loss of network, disabled configuration, a changed page or absent matching reference cannot independently cause a native action.

## Evidence

Use the actual task ID with a bound SQLite parameter. Inspect only public evidence; do not export the complete trace, question bodies, model context, headers or keys.

```sql
SELECT json_extract(w.value,'$.Step'), json_extract(w.value,'$.Backend'),
       json_extract(w.value,'$.Query'), json_extract(w.value,'$.SearchStatus'),
       json_extract(w.value,'$.SearchSHA256'), json_extract(w.value,'$.Fallback'),
       json_extract(w.value,'$.Question'), json_extract(w.value,'$.Source'),
       json_extract(w.value,'$.SourceSHA256'), json_extract(w.value,'$.Labels'),
       json_extract(w.value,'$.Status')
FROM control_plan_v2 AS p, json_each(p.trace_json,'$.Web') AS w
WHERE p.task_id = :task_id;
```

Only `Backend=public_tech`, `SearchStatus=found`, an actual question/answer link, hashes and no `Fallback` attest to a direct Stack Exchange hit. A later `Status=found` with `Fallback=android_help` proves only the fallback. Neither proves a completed task.

Use a real opted-in handset and online service. Correlate the actual SSE transitions and `$.Web` array for that task with independent phone state and a successful final receipt. Do not equate a live article lookup, source hash, compilation or static inspection with real-device acceptance. No real-device result is asserted in this document.
