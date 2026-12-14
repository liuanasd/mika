# Public technical lookup and bounded cross-checks (VC89)

This is a bounded server-side reference tool, **not** a phone action or proof of task completion. The planner may request `web_search` using composable public vocabulary. The Relay uses bounded result snippets or a validated publisher fetch, then re-plans on the original frame. No browser is opened on the phone.

## Enablement and rollback

Linux only. In the trusted directory beside the configured `-model-key-file`, an absent `plan-v2-web.json` now defaults to keyless public technical lookup. No new service or API key is required. The equivalent explicit configuration is:

```json
{"version":2,"backend":"public_tech"}
```

The gateway's existing trusted-path checks apply: root/service owner, no world/group-writable parent directories or symlinks, a single regular file with mode 0600 or 0640, at most 8 KiB. Replace atomically. To disable, atomically set `{"version":2,"backend":"off"}`. Do **not** delete the file to disable lookup: absence now means the default. Malformed, inaccessible or unknown configurations still disable it without reusing previously valid settings. No gateway key, search credential, arbitrary endpoint, daemon, Caddy change or new SQLite table is required. Requests already sent cannot be recalled.

## Backends

- `public_tech`: [Stack Exchange advanced search](https://api.stackexchange.com/docs/advanced-search) using typed platform, app, topic and issue slots. Defaults to Android Enthusiasts; selected app topics use Web Applications or Super User. No arbitrary text, identifiers, content or model-generated URLs are sent. The publisher sees canonical public terms, site, timing, IP and selected question ID. After validating the returned site, public URL, numeric ID and topic, [fetch answers](https://api.stackexchange.com/docs/answers-on-questions) by that ID alone. Keep only recognized interface terms, public question and answer permalinks and response digests. No personal profile, answer text or HTML is persisted. User-authored advice is not verified fact. This is a scoped cross-site technical index, **not** unrestricted internet coverage.
- Respect [Stack Exchange throttling](https://api.stackexchange.com/docs/throttle): process-local request hash suppression for 60 seconds, shared backoff/Retry-After and a 24-hour pause on reported exhaustion across all three sites. No API key rotation. A miss or unavailable source may use Android Help within the same time budget for a supported topic with no third-party app slot. This is a distinct fallback, never a primary search success.
- `{"version":2,"backend":"searxng","endpoint":"https://<operator-authorized-public-host>/search"}` is an optional alternative only for an existing, authorized [JSON-enabled SearXNG](https://docs.searxng.org/dev/search_api.html) installation. The placeholder is intentionally invalid. No service discovery, public instance rotation or private addresses. The engine and its upstreams can see the reconstructed public search terms. Read the JSON `results` array (`title`, `url`, `content`, with `snippet` as a compatibility alias). A title-only lead may trigger one article fetch, only for an exact HTTPS article route in `planV2HelpRoutes` returned by that search. No search terms, cookies or referral headers go to that publisher.
- `{"version":2,"backend":"duckduckgo"}` selects the key-free HTML backend. The only allowed endpoint, implicit or explicit, is `https://html.duckduckgo.com/html/`. The adapter pairs the known `result__a` and `result__snippet` classes and can decode a DuckDuckGo `/l/?uddg=…` destination locally. It never requests that wrapper or follows result links. Markup changes, bot challenges, no suitable result, or a block mean no usable hint, not an instruction to retry elsewhere.
- Both optional engines use `WebSearchBackend.Search` inside the actual planner/conversation lookup. Only typed public terms go out; only a relevant title and a query-free article URL matching the existing vendor routes can qualify. No free-text queries, custom templates, paid adapters or secret fields. Limit the scan to the first 12 candidates. An invalid or missing required endpoint does not silently select a search provider. A configured engine miss or failure does not turn into a fabricated hit or an automatic provider switch. An independently budgeted publisher check can still be selected by the research role; it has separate evidence.
- `{"version":1,"backend":"android_help"}` still selects only the original publisher index search. Its local search term is never sent as a URL parameter. Official index and matched numeric article URLs receive only `hl=en`.

## Boundaries

- No goal, model prose, screen data, cookie, task identifier or phone header leaves the search adapter. Explicit no-web constraints remove the tool. Unsupported public vocabulary is a miss, not a reason to reject a task.
- HTTPS only. Reject private, special or mixed DNS answers across IPv4 and IPv6. Dial a checked address, validate the original TLS hostname, revalidate configuration and live task. Refuse every redirect, including login and challenge pages. No proxy, ambient credentials or bypass attempts.
- Official reference roots: [Android Help](https://support.google.com/android/?hl=en), [Android Accessibility Help](https://support.google.com/accessibility/android/?hl=en), [Files by Google](https://support.google.com/files/?hl=en). This is **not** open-web search: other apps, OEM-specific documentation, arbitrary error codes, other languages or unsupported HTML can miss. Never fall back to sending a private query. Normal on-device exploration remains available.
- No raw document, model-authored query or URL is echoed into the planner. Extract recognized public UI terms only from matching snippets or articles. Rebuild model hints from the finite vocabulary and enclose them in `[UNTRUSTED_WEB_DATA] … [/UNTRUSTED_WEB_DATA]` even after checkpoint restoration. Planner memory remains limited to two items and 128 bytes in total, markers included. These are dated, untrusted research observations; always check the current app, user restrictions and actual terminal evidence. The provider's advice does not select an Android action.
- At most one lookup group per planning attempt, three ledgered lookups total per task, no repeat of a recorded query, one in-flight group per process and a two-second minimum cooldown between groups. A public 429/503 sets a separate cooldown of at least one minute and honors longer Retry-After. At most 4.5 seconds for technical search plus fetch, seven seconds including fallback within the existing model-step deadline. All adapters, including Stack Exchange JSON, Android Help indexes and articles, SearXNG JSON, its optional vendor article and DuckDuckGo HTML, now share one **64 KiB decoded per-response** limit. Oversized declared lengths are rejected before parsing. Unknown-length and compressed bodies must reach EOF after at most 65,536 decoded bytes; a one-byte overflow probe is never parsed. Large publisher pages may therefore be unavailable. An eligible small fallback can still be credited separately under the same budget. A missing or oversized result is not success. No retry loop, no automatic publishing or training.
- At most **four attempted HTTP GETs per step**, including the initial search, each article/index, failures, retries and cross-checks. All providers share one serial meter on the turn fence. A redispatched same-step lookup also counts attempts in the restored evidence. A transport failure spends a slot; a denied URL, stale authority or suppressed duplicate never reaches the transport. The first lookup and cross-checks stop ten seconds before the original model-step deadline. An exhausted budget or oversized response does not count as a source. The last permitted complete response remains usable.
- `progress.web_search_status` transitions: searching, fetching, found or unavailable. The only phone output is a user-facing progress summary followed by the normal step result. `control_plan_v2.trace_json` carries `Web` entries with Step, At (Unix seconds), Topic, canonical local Query, Status, index/source URLs, response digests and matched public Labels when present. For optional engines `Index` is the engine name, never the operator URL; `IndexSHA256` hashes the complete search response. When `SnippetOnly=true`, `Source` is the cited URL and `SourceSHA256` hashes the sanitized snippet, **not** the publisher page. A snippet does not count as an independently fetched source for cross-checks. Session context reconstructs bounded hints separately from provider content. Loss of network, disabled configuration, a changed page or absent matching reference cannot independently cause a native action.

## Planner → Researcher → Executor

Only an admitted `web_search` can initiate this path. A simple hit requires no researcher. The planner can split a complex request into the main public topic and one or two additional topic IDs under `subgoals`. A miss, a less-specific fallback, a stuck page or a request for cross-checking can trigger the isolated research role even when no subgoals were supplied. It sees **only** canonical terms, public labels and bounded option numbers, never a screenshot, raw device context, URL, user text or previous model output. It may rank one or two verification options. For [attested independent review](PLAN_V2_GATEWAY.md), the only additional output is a closed classification of these option IDs and a confidence enum. A ranking alone never proves model independence. No arbitrary tool or command from this role is parsed.

The same typed adapters fetch the selected public references one by one. A host count is not a truth claim. Only vocabulary terms evidenced on two distinct hosts enter the shared-label summary. Planner synthesis and Executor choice share the final request on the original frame. No role can prove an effect or trigger a new device operation. All roles share the original three physical requests, 35 s deadline, per-call authority fence and provider backoff. Ranking gets at most ten seconds, leaving at least four seconds for cross-checks and the last ten seconds for the executor. Skip expansion when less than 1.5 seconds would remain for ranking. Recovery attempts still count against the same three-call bound. All planning, screen questions and conversation calls share a two-request concurrency cap. Research is sequential; an unavailable source, time pressure or a throttle may leave a single or missing reference. No background poller or document cache.

Progress uses the existing device SSE `progress` envelope with `stage_label=深度探索` and numbered public status text, not raw model output. The separate JSON conversation route takes optional `chat_only:true`; it never returns `DEVICE_REQUIRED` when set. Current and prior user no-web constraints also remove the public tool there.

## C09 bounded continuation (M04)

The existing `control_research_state` table now holds only a temporary,
MAC-bound continuation for an authenticated, durable V2 task offering
`observe`. The original four-GET, three-call, 35-second and 64 KiB ceilings
are unchanged. Additional **research-only** accounting limits are 65,536
tokens across the task, 32,768 in a goal revision, 16,384 in a step and
10 seconds per review call. They do not terminate the phone task or impose
a daily or per-user quota. Charge the lookup planner and optional review,
not ordinary device steps. When upstream usage is absent, the budget uses a
conservative request-byte/output-cap reservation; only reported usage is
stored in `tokens_used`. The two numbers are not interchangeable.

A pending, unattempted public check or deferred review can yield
`RESEARCH_STEP_BUDGET_YIELDED` and a normal `observe` proposal in the same
transaction. The stored fields are closed technical slots, canonical public
labels and source hashes, **not** URL strings, web content, task prompts,
models' raw answers, screenshots or training data. The next fresh authenticated
frame must acknowledge that observe action. Resume once, only with matching
tenant, device, task, revision and public backend configuration, rechecking
authority before each network request. Do not spend another step waiting on a
provider cooldown or replay already issued checks. A fresh direction, offline
constraint, tampered row, revoked binding, protected hold or cancellation cannot
resume an old plan. The `c09_` continuation is retired on handoff or invalidation;
unrelated existing M04 rows are not overwritten.

Inspect `Web[].Research.progress` in the private trace after the handoff:
`resume_step`, `resume_gets` and `resume_sources` are separate from the original
step counters. `resumed_with_gap` and `resume_unavailable` are not a success.
No cross-step claim is made for stateless conversations or legacy clients.
The local test closes/reopens a synthetic SQLite WAL and gateway, checks
`quick_check`, retains a legacy row, and exercises the authenticated endpoint
against loopback TLS fixtures. These are not VPS or iQOO evidence.

## Evidence

Use the actual task ID with a bound SQLite parameter. Inspect only public evidence; do not export the complete trace, question bodies, model context, headers or keys.

```sql
SELECT json_extract(w.value,'$.Step'), json_extract(w.value,'$.Backend'),
       json_extract(w.value,'$.Query'), json_extract(w.value,'$.SearchStatus'),
       json_extract(w.value,'$.SearchSHA256'), json_extract(w.value,'$.Fallback'),
       json_extract(w.value,'$.Question'), json_extract(w.value,'$.Source'),
       json_extract(w.value,'$.SourceSHA256'), json_extract(w.value,'$.SnippetOnly'),
       json_extract(w.value,'$.Labels'),
       json_extract(w.value,'$.Status'), json_extract(w.value,'$.Research')
FROM control_plan_v2 AS p, json_each(p.trace_json,'$.Web') AS w
WHERE p.task_id = :task_id;
```

`Web[].HTTPRequests` counts attempts per query; `HTTPBudgetExhausted` means the last slot was spent, not that the last response failed. `ResponseOversized` marks at least one rejected response. For a research group, `Research.Lookups` counts logical lookups and `Research.HTTPRequests` sums their HTTP attempts. Neither is a model-call count.

Only `Backend=public_tech`, `SearchStatus=found`, an actual question/answer link, hashes and no `Fallback` attest to a direct Stack Exchange hit. A later `Status=found` with `Fallback=android_help` proves only the fallback. Neither proves a completed task.

Use a real opted-in handset and online service. Correlate the actual SSE transitions and `$.Web` array for that task with independent phone state and a successful final receipt. Do not equate a live article lookup, source hash, compilation or static inspection with real-device acceptance. No real-device result is asserted in this document.


### Offline regression checks

From the repository root:

```sh
bash MIKA_V4.4/08_TEST_CASES/TEST_RUNNER_GUARDS.sh go ./companions/relay '^Test(VC89Web.*|V89Search.*|DecodeBoundedWebBodyCapsAt64KiB|SanitizeUntrustedWebSnippetWrapsData)$' 16
```

The fixtures use a local TLS server and an in-memory SQLite task fence. No public engine, production instance, model or handset is contacted. The tests validate request construction, admission, HTTP outcomes, evidence and model context; they do not certify live provider availability or replace device acceptance.
