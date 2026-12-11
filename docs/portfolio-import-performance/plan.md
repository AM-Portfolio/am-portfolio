# Portfolio document import: diagnosis and implementation plan

**Status:** feature branches pushed; backend, extractor, and UI deployed to dev; awaiting user-run document acceptance
**Investigation date:** 2026-12-09
**Backend base:** `main` at `21d5f28ad3e02789d6a9b679f3fdff82f51793c1`
**Feature branch:** `feature/document-portfolio-loading-20261209`

## Goal

After a user uploads a portfolio document, show useful progress immediately, make every resulting portfolio appear consistently in the user page and portfolio selector, and tell the user when holdings are actually ready. Keep chart history as a separate background milestone so a slow chart backfill cannot make a successful holdings import look stuck.

This plan covers three codebases: `am-portfolio` (the current backend repository), `am-doc-intelligence` (document extraction and event fanout), and `am-modern-ui` (upload flow, user page, dashboard, and portfolio selector). It proposes work, not code changes or deployment.

## Executive diagnosis

The strongest evidence points to a combination of backend fanout latency and an early UI completion condition:

1. The observed upload used the CDSL Email Extractor endpoint. It parsed 103 holdings, matched the family identity, and published six `PortfolioUpdate` events plus one `CAS_DOCUMENT` event. This was not the `am-document-processor` synchronous upload route; fixes must target the route actually used, while separately instrumenting other import routes.
2. The seven downstream events were acknowledged over about 80 seconds. Three early portfolio events each took roughly 21–32 seconds between consumer receipt and acknowledgement. Before saving each portfolio, the Kafka consumer runs equity normalization synchronously. The normalizer contains a per-name, single-query market-data request followed by `.block()`. The correlated logs show 19 batch-search requests during the import interval, including a 32-query request and many single-query requests. That makes repeated symbol resolution a strong candidate for much of the delay. It is not yet a proven per-request attribution: add timings around each stage before claiming an exact split.
3. The UI helper can report completion after it sees one target portfolio name. It does not wait for all six portfolio books and the CAS metadata event. The dashboard refresh binder soft-polls for only five attempts at two-second intervals. This can stop refresh while downstream events are still being processed and leave the user with a partial list or selector.
4. History is slower by design and is not a prerequisite for showing holdings. The observed history worker started after the import began, resolved its window about 14 seconds later, fetched 20 symbols serially in about 14.75 seconds, and completed a 38-day history build. The job has a default 15-second debounce, fetch chunk size 1, and max parallelism 1. This affects charts and history readiness; it should not gate portfolio visibility.
5. List reads themselves were fast in the observed logs: `/v1/portfolios/list` took about 3–42 ms and `/v1/portfolios/accounts-hub` about 3–129 ms. The list count observed moved from 2 to 3 to 6. There was no list read between 12:53:46 and 13:00:11 IST, so the logs do **not** establish that the backend needed seven minutes to finish. They establish that the user-facing completion signal and observed read cadence were insufficient to prove when the full set became visible.

**Conclusion:** prioritize reliable import correlation/progress and the synchronous normalizer path. Keep history asynchronous. Do not tune list endpoints first; current evidence says they are not the bottleneck.

## Evidence and confidence

All times below are from the observed 2026-12-09 upload in IST. Private user identifiers and document details are intentionally omitted.

| Observation | Evidence | Confidence / limit |
|---|---|---|
| CDSL extraction succeeded | `POST /api/v1/extract/upload/cdsl` returned 200 near 12:52:55, extracted 103 holdings, `kafka_ok=True`, identity match `FAMILY` | High for this request; does not establish other upload routes |
| Event fanout count | Extractor emitted six `PortfolioUpdate` events and one `CAS_DOCUMENT` event; downstream family was resolved as MUNISH | High for the observed event set |
| Consumer processing latency | Partition 1 offsets 128–130 took about 32.0s, 20.8s, and 25.4s from receipt to ack; offsets 131–134 were acknowledged by 12:54:15 | High for receipt-to-ack; does not isolate time spent in each method |
| Likely hot path | `processDocumentMessage()` invokes `normalizePortfolio()` before `upsertDocumentPortfolio()`; normalizer can issue a blocking one-query `COMPANY_NAME` lookup per equity name | High that the blocking path exists; strong but not yet quantified attribution to this upload’s total latency |
| Market-data request burst | 19 batch-search log records correlated with the upload window, with both multi-query and single-query requests | Strong correlation; requires child-span/timer instrumentation to attribute each request to each event |
| User-facing early completion | Import helper accepts one exact target-name match; dashboard soft-poll is bounded to five 2-second attempts | High from source behavior; reproduce with multi-book imports and an already-existing target name |
| History is secondary delay | History fetch logged 20/20 symbols, serial chunking, about 14.75s, then a 38-day build | High for this run; not evidence that holdings were unavailable until this completed |
| List API latency | Portfolio list about 3–42ms; accounts hub about 3–129ms | High for sampled requests only; no general load test was done |
| Exact full-visibility time | No list read between 12:53:46 and 13:00:11 | Unknown. Do not report the observation gap as backend processing time. |

## Relevant code locations

### Backend: `am-portfolio`

- `portfolio-kafka/src/main/java/com/portfolio/kafka/consumer/PortfolioUpdateConsumerService.java`
  - `processDocumentMessage()` normalizes before Mongo upsert, then invalidates several caches, enqueues history, warms summary, and publishes an update.
  - `enqueueDocumentHistoryAndWarmIntraday()` enqueues history for each saved document portfolio. A multi-event import can therefore bump/debounce the same user’s history job repeatedly.
- `portfolio-service/src/main/java/com/portfolio/service/resolver/PortfolioEquitySymbolNormalizer.java`
  - `normalizePortfolio()` and the name-resolution fallback; `lookupByName()` makes a one-query market-data call and blocks.
- `portfolio-service/src/main/java/com/portfolio/service/scheduler/PortfolioHistoryJobService.java`
  - Per-user debounce defaults to 15 seconds; one local scheduled executor thread runs jobs.
- `portfolio-service/src/main/java/com/portfolio/service/scheduler/SnapshotCatchUpService.java`
  - Historical fetch defaults to chunk size 1 and max parallelism 1, deliberately conservative for market-data reliability.
- `portfolio-api/src/main/java/com/portfolio/api/PortfolioController.java`
  - `/accounts-hub` and `/history/status` are existing read surfaces. `/history/status` describes history jobs; it is not an import completion API and must not be presented as one.

### Extractor: `am-doc-intelligence`

- CDSL upload handler and `services/am-email-extractor/brokers/cdsl/fanout.py` create per-DP portfolio events and a CAS metadata event.
- Add an import correlation ID and expected event count at the extraction/fanout boundary, and include them on every emitted child event.
- Return the correlation ID and expected portfolio count in the upload response so the UI can show progress before processing completes.

### UI: `am-modern-ui`

- `am_doc_intelligence_ui/lib/features/import_portfolio_sync.dart`: current wait helper can treat one matching portfolio as completion and can baseline after extraction, making “new item” detection unreliable for existing names.
- `am_doc_intelligence_ui/lib/features/email_extractor/email_extractor_view_web.dart`: upload/extract flow and refresh notification. Replace name-based success with import-job status.
- `am_dashboard_ui/lib/presentation/providers/dashboard_portfolio_refresh_binder.dart`: invalidates providers and performs at most five soft-poll attempts (about ten seconds).
- User page and dashboard selector providers must invalidate/refetch when a child book is persisted, and remain subscribed/polling until the import reaches a terminal state.

## Target user experience

Start the progress panel as soon as the upload is accepted. Use elapsed time, not an invented ETA. Keep the message brief and actionable; never expose raw logs, file contents, broker account identifiers, or internal exception text.

Suggested states:

1. **Uploading** — “Uploading your statement…”
2. **Reading** — “Reading your statement…”; show parsed holding count when known.
3. **Saving portfolios** — “Saving portfolios: 3 of 6” with elapsed timer. Update after each durable portfolio upsert.
4. **Holdings ready** — “Your portfolios are ready. 6 portfolios and 103 holdings are available.” Refresh user page and selector at this milestone.
5. **History building** — separate, non-blocking note: “Preparing charts in the background.” The portfolio remains usable.
6. **History ready** — optional completion update when chart backfill completes.
7. **Partial / failed** — state exactly how many portfolio books were saved, what is still pending, and offer retry/support action. Never display full success when the expected child set is incomplete.

Persist the job ID on the client so navigation, reload, and app resume can recover the status. Use a monotonic elapsed timer locally; the server should provide `createdAt`, `updatedAt`, stage, completed/expected counts, and a terminal result. If progress cannot be determined, show “Still processing” rather than a false success or a frozen spinner.

## Implementation status (2026-12-09)

Three local worktrees were created from the corresponding `main` branches under `feature/document-portfolio-loading-20261209`:

- `am-portfolio` base `21d5f28a`; commit `cc1d92f0`; pushed. CI build failed because the reusable workflow GitHub token received 401 for private `am-common-data-service`; locally built/pushed the tested image instead.
- `am-modern-ui` base `9c086a19`; commit `38161d51`; pushed; Web CI/build and dev deployment succeeded.
- `am-doc-intelligence` base `14f16583`; commit `7c5c934`; pushed; extractor build and dev deployment succeeded.

Implemented locally:

- Backend adds an owner-scoped import status endpoint and Redis-backed idempotent portfolio/CAS event progress. Portfolio saves invalidate the Accounts Hub XIRR cache.
- Symbol name normalization batches missing-ISIN lookups in chunks of 40, with a bounded request timeout.
- CDSL upload now parses a statement once and reuses that parsed representation for both legacy response data and Kafka fanout. Import ID and expected portfolio count flow through fanout.
- UI displays live stage/count/timer state on the upload page and dashboard, has a modernized upload header/right rail, refreshes while an import is active, and removes the repeated password prompt when shared controls are shown.
- Dockerfile now copies the CI-built application JAR into a slim runtime image, avoiding package credentials inside Docker. `.dockerignore` includes only that JAR from Maven target output.

Focused verification completed: backend targeted Maven tests passed (11 tests across Redis progress, symbol normalization, and consumer delete behavior); extractor CDSL tests passed (15); UI progress unit test passed; Flutter analyze passed for common, dashboard binder, app router. `am_doc_intelligence_ui` analysis had informational/pre-existing deprecation lints, no new compile errors reported.

Known gaps before release: import progress currently lives only in Redis (24-hour TTL), so Redis loss/restart can lose client-visible state; unresolved family events can be skipped without a terminal failure state; stage timing/Grafana dashboard metrics and single history enqueue have not been implemented; full endpoint, ownership, all-package/build and real-upload acceptance remain unverified. Add durable recovery/failure semantics before calling this production-ready.

The supplied kubeconfig context `dev` reaches `https://kubeapi-dev.asrax.in`; `am-apps-dev` is reachable and deployment permission is present. The deploy doctor rejects the alias because it expects `am-vps-itsmart` or `am-vps-nonprod`, so deployments must pass explicit `--kubeconfig` and `--context dev`. The initial local Docker attempt stopped safely because `amctl` does not provide its required BuildKit secret. The Dockerfile was then changed to consume the CI-built JAR, and a local Docker image build passed without package credentials in the Dockerfile. Dev deployment completed on 2026-12-09. Backend `am-portfolio-dev` is Helm revision 48 with image `ghcr.io/am-portfolio/am-portfolio/am-portfolio:feature-doc-import-cc1d92f0` (digest `sha256:cfb285a374e7a4f5fae135384d6d7cb76c96662abf7bab8f3af26ff3380e0468`), 1/1 ready. Extractor `am-email-extractor-dev` is 1/1 ready on image tag `48284471113`; UI `am-modern-ui-dev` is 1/1 ready on image tag `48284471777`. Dev workflow gates were approved for dev only; preprod was not approved. Health checks: backend actuator health 200 (~1.37s), extractor `/email/api/v1/health` 200 (~1.05s), UI root and `/app/doc-intel/upload` 200. The unauthenticated import status route returned 401 as expected; authenticated status payload/ownership has not been checked because the previously pasted bearer token must not be reused. Backend GitHub build remains failed at Maven dependency resolution (401 for private `am-common-data-service`), although local Maven package/tests and local Docker image build passed; the image was pushed with the custom tag above. The user must upload a representative document in dev to complete end-to-end acceptance and confirm all portfolios appear. The kubeconfig context was restored to `dev` after deployment. Its long-lived service-account token was exposed in chat; rotate it.
## Proposed design

### 1. Define an import job and event contract

Create an `importId` at the extractor boundary. For fanout uploads, persist the import job and expected child set before publishing events. Each event should contain:

- `importId`, stable child/event ID, event type, sequence, and expected portfolio-event count;
- owner/family reference already authorized by current identity-resolution rules;
- source and timestamps sufficient for tracing, without document content or secrets.

Use idempotent child completion keyed by `importId + childId`; Kafka redelivery must not increment progress twice. Define whether expected count means portfolio books only or all durable events. Recommended user-facing count: portfolio books, with CAS metadata as an internal prerequisite if product semantics require it. Mark `HOLDINGS_READY` only after all expected portfolio upserts have committed and the required metadata write has succeeded. Record partial failures explicitly and support replay/retry without duplicating books.

**Storage choice:** first inspect existing Mongo/Redis ownership, TTL, and durability conventions. Store import state durably enough to survive service restart and client reload. Redis can accelerate reads, but should not be the only record if expiry/restart can lose an in-flight job. Set bounded retention and cleanup for completed jobs. Do not invent an unreviewed schema in the existing service; follow the repository’s database design conventions before implementation.

### 2. Expose authorized progress

Add an authenticated status read keyed by `importId`, checking that the requester owns the job or has an authorized family role. Return a typed state such as:

```json
{
  "importId": "…",
  "stage": "SAVING_PORTFOLIOS",
  "completedPortfolios": 3,
  "expectedPortfolios": 6,
  "holdingsReady": false,
  "historyStage": "QUEUED",
  "createdAt": "…",
  "updatedAt": "…",
  "terminal": false,
  "messageCode": "PORTFOLIO_SAVE_IN_PROGRESS"
}
```

Do not return raw logs, internal IDs, document names, or exception messages. Start with bounded polling with backoff and jitter; add SSE only if measured polling volume or latency justifies it. The existing history-status endpoint remains history-only.

### 3. Make portfolio persistence fast and resilient

Instrument first, then change the normalizer with correctness safeguards:

- Time ISIN resolution, name lookup, normalization total, Mongo upsert, cache invalidation, and consumer receipt-to-ack separately.
- Collect eligible names and resolve them in a single batch instead of blocking once per name. Reuse existing batch-search APIs and map responses back deterministically.
- Cache successful and negative resolutions with a bounded TTL if market-data freshness rules allow it. Normalize/cache keys consistently; avoid unbounded cache growth.
- Skip name lookup for instruments that should preserve ISIN or have no valid equity identity; do not fabricate ticker symbols. Keep a safe ISIN fallback.
- Bound the resolver deadline. A market-data timeout should not hold the durable portfolio upsert hostage. If lookup is optional, persist the valid holding first and resolve/enrich asynchronously; only do this if downstream consumers and schema semantics can represent unresolved symbols safely.
- Keep Kafka acknowledgment after durable processing/status recording. Do not acknowledge an event whose portfolio write failed. Ensure a retried event is idempotent.

The strongest likely speedup is removing serial network round trips from the consumer critical path. Do not parallelize one call per holding without a load limit; that can overload market data and worsen latency.

### 4. Keep user-visible books fresh

- Emit import progress only after the associated portfolio upsert is committed.
- Evict/invalidate every cache that feeds the user page and dropdown for every relevant committed portfolio event. Audit the Accounts Hub L1 cache (45-second TTL in current implementation) and ensure its invalidation path is explicit; do not assume Redis eviction clears local process caches.
- Have the client refresh list and accounts-hub sources on each persisted child or consume the import status stream and refresh at sensible milestones. Continue refresh until terminal; resume on page mount using the saved import ID.
- Preserve the distinction between portfolio books, CAS/demat accounts, and account mappings. These sources can legitimately have different counts. Show product-meaningful labels and do not infer “all portfolios” from a CAS directory count.

### 5. Move history out of the import critical path

- Enqueue one history job for the completed import, not one full-history enqueue per fanout child. Coalesce by user/import and keep the newest generation/target set.
- Confirm that history work starts only after the import’s books have persisted, but never wait for history before setting holdings ready.
- Keep current conservative market-data concurrency until load and circuit-breaker behavior are measured. Evaluate chunk sizes such as 5 in staging with timeouts, fallback, and coverage checks; compare against chunk size 1. Do not raise parallelism blindly because code comments indicate prior market-data hangs/circuit-breaker concerns.
- Ensure a history failure updates the history stage while leaving saved holdings and the import’s holdings-ready status intact.

## Observability and Grafana

Create a dashboard with upload/import latency and a per-stage breakdown. Use histograms/counters, not user IDs, import IDs, emails, broker account IDs, symbols, or document names as metric labels.

Recommended metrics:

- `portfolio_import_stage_duration_seconds{source,stage,outcome}` histogram;
- `portfolio_import_events_total{source,event_type,outcome}` counter;
- `portfolio_import_expected_children` and `portfolio_import_completed_children` as job data/log fields, not high-cardinality labels;
- `portfolio_consumer_event_duration_seconds{event_type,outcome}` histogram, plus retry/timeout counters;
- `portfolio_symbol_resolution_duration_seconds{method,outcome}` histogram and request-count counter;
- `portfolio_history_job_duration_seconds{mode,outcome}` histogram and queue/debounce delay;
- list/accounts-hub endpoint latency and cache hit/miss/invalidation counters;
- `portfolio_import_incomplete_jobs` gauge by age bucket/status, without per-user labels.

Structured logs should carry a privacy-safe correlation ID (or sampled trace ID), stage, child sequence, counts, durations, outcome, and service version. Keep trace propagation across extractor, Kafka headers/event, consumer, Mongo write, and UI status polling. Add alerts for oldest in-progress import age, sustained import p95 regression, repeated consumer failures, and expected/completed count mismatch. Redact secrets and avoid logging statement contents or PII.

Grafana should answer, at a glance: Is the wait in extraction, Kafka backlog, symbol resolution, Mongo persistence, cache refresh, or history? How many imports are stuck? Are portfolios all saved even while charts remain pending?

## Implementation sequence

### Phase 0 — Baseline and contract

1. Capture current p50/p95/p99 for upload-to-holdings-ready where measurable, consumer receipt-to-ack, symbol resolution, list/accounts-hub, and history jobs.
2. Confirm all document upload routes and event schemas, including CDSL, other broker/email extractors, and synchronous document processing. Do not apply CDSL assumptions to every importer.
3. Define import state transitions, idempotency key, expected child semantics, failure/retry policy, retention, authorization, and OpenAPI contract.

### Phase 1 — Progress correctness

1. Add `importId` and expected fanout metadata to extractor response and child events.
2. Persist per-child outcomes from the backend consumer; make updates idempotent.
3. Add authenticated status API and contract tests for ownership, retry, duplicate events, partial failure, and terminal transitions.
4. Replace UI name matching with the import ID. Show elapsed time and counts. Refresh the user page and selector during processing and at holdings-ready; recover progress after reload.

This phase removes false completion and gives the user an honest answer even before performance work is finished.

### Phase 2 — Reduce critical-path latency

1. Add stage timers and trace correlation; establish per-stage attribution.
2. Batch normalizer name queries and avoid needless name fallbacks; add bounded caching/deadlines.
3. Verify Mongo upsert and cache invalidation timings. Fix any Accounts Hub local-cache staleness on commit.
4. Load test representative multi-account statements and compare p50/p95/p99; preserve durable writes and idempotency.

### Phase 3 — History and load tuning

1. Coalesce history enqueue per import and eliminate duplicate full jobs from child fanout.
2. Test chunk sizes/concurrency conservatively in staging with slow/failing market-data responses.
3. Keep history status separate in UI; validate holdings remain visible when history is queued, slow, or failed.

### Phase 4 — Gradual release

1. Release backend status/event compatibility first; deploy extractor producer fields compatibly; then enable UI progress consumption.
2. Canary with imports that fan out to multiple portfolios. Compare before/after stage latency and correctness.
3. Expand only when counts reconcile, no false success appears, and list/dropdown freshness remains correct.
4. Keep independent rollback switches for batched normalization, history tuning, and the new progress UI/API.

## Verification matrix

Implementation should include automated tests and staging verification for:

- A statement that creates multiple portfolio books: progress remains active until all expected books are committed; success shows the full count.
- A CAS metadata event arriving before or after portfolio events; terminal state is order-independent and correct.
- Duplicate Kafka delivery and consumer retry: no double count, duplicate portfolio, or premature success.
- One child fails while others succeed: explicit partial state, accurate counts, retry path, and no false “all ready”.
- Re-upload matching an existing portfolio name: the job does not finish from a pre-existing matching book.
- User navigates away, reloads, or opens the selector during import: progress resumes and newly saved books appear.
- Market-data slow/down: portfolio write is not indefinitely blocked; symbol fallback remains valid; no invented ticker.
- Mongo failure: child remains incomplete and is retried; UI does not report it saved.
- History delayed or failed: holdings are ready and visible; chart history has its own status.
- Authorization: another user cannot read an import status by guessing the ID.
- All upload routes: event correlation and status semantics are consistent or explicitly route-specific.

## Success criteria

Set numeric SLOs after obtaining a representative baseline; do not invent a target from one upload. At minimum:

- **Correctness:** `completedPortfolios == expectedPortfolios` and required metadata is committed before “holdings ready”; zero premature success in the verification matrix.
- **Visibility:** every committed book appears in the user page and selector within a measured, agreed freshness bound; cache invalidation is observable.
- **Progress:** user sees an active, updating elapsed timer and honest stage/counts from upload acceptance to a terminal holdings result; state survives reload.
- **Latency:** reduce upload-to-holdings-ready p95 by removing per-name sequential market-data calls; report the measured before/after values and breakdown.
- **Isolation:** chart-history latency/failure does not delay or reverse holdings-ready.
- **Reliability:** no increase in duplicate portfolios, Kafka loss, market-data overload, or unresolved-symbol corruption.

## Key decisions and risks

- **Do not call this “the seven-minute backend delay.”** The logs have a gap in list observations; the exact full-visibility time is unknown.
- **Do not block readiness on chart history.** Holdings availability and historical charts are different user outcomes.
- **Do not declare all uploads fixed after changing CDSL only.** Verify other importer routes and their event contracts.
- **Do not blindly increase concurrency.** The current serial market-data behavior is explicitly defensive against hung requests and circuit-breaker failures; batch first and measure.
- **Do not treat portfolio count and account count as interchangeable.** CAS accounts and saved portfolio books are separate data sources.
- **Do not put PII or high-cardinality import identifiers in metric labels.** Use controlled trace/log correlation and authorization.

## Recommended first coding slice

Start with the import ID + durable per-child status + UI progress panel, alongside stage timing instrumentation. In parallel, change the normalizer to batch eligible name lookups behind a bounded, measured resolver path. This combination both fixes the user’s “nothing is happening” experience and addresses the most likely critical-path bottleneck. Keep history tuning as a follow-on after a staging comparison.

The first acceptance demo should upload a multi-portfolio statement and show: `Saving portfolios 1/6 … 6/6` → user page and dropdown refreshed → “Your portfolios are ready” → chart history continues independently if still pending.

## Review of the previous plan

**Rating: 8/10 as a final engineering plan.** It now has concrete multi-repo sequencing, UI acceptance criteria, test loops, endpoint checks, deployment gates, and user-run upload verification. Release readiness remains incomplete until the limits below are addressed. It correctly identified the likely backend hot path, the UI’s premature completion condition, the distinction between holdings and chart history, and the limits of the observed logs. It was not yet specific enough to implement and release the requested experience end to end.

### What it missed

1. **The requested visual design:** it described progress states, but not a premium upload-page composition, the header and right-column layout, animation behavior, responsive behavior, or visual acceptance criteria.
2. **Dashboard loading behavior:** it did not explicitly require a live parsing/loading state on the dashboard from accepted upload through parsing completion, with a clear transition to portfolio saving and then ready.
3. **Duplicate password placeholder:** it did not include removing the duplicate password placeholder. Implementation must first locate the exact repeated field/helper text on the current document upload page and remove the duplicate without changing required authentication or broker-password handling.
4. **Iteration loop:** it listed tests, but did not define the repeated code → test → inspect → fix loop or require retesting after each fix.
5. **Concrete dev release and verification:** it stopped at gradual-release principles. It did not specify Docker build, use of the provided dev kubeconfig, namespace/context safety checks, rollout checks, endpoint requests, response assertions, or rollback checkpoints.
6. **Cross-repository release order:** it did not lay out compatibility across backend, extractor, and UI. The producer, consumer/status API, and UI must be rolled out in a safe order so an old producer or UI cannot strand an import.
7. **Hands-on document acceptance:** it did not make clear that the user will perform the real document upload after dev deployment. The agent should prepare the environment and inspect results, but must not upload a private portfolio document on the user’s behalf.
8. **Credential handling:** it did not account for the dev bearer token and kubeconfig being sensitive. Neither belongs in source, plan artifacts, shell history, screenshots, logs, or tool output. The token pasted into chat must be treated as exposed and replaced with a fresh short-lived token before endpoint verification.

## Premium upload UI specification

Use the existing AM visual language and components. The goal is a polished, calm experience that makes the next action and import state obvious, without making the page feel like a generic file form.

### Page composition

- **Header box:** a compact, aligned title area with a clear “Upload portfolio” heading, one-line explanation, and restrained import-state badge. Align it with the content grid; remove unnecessary vertical gaps and inconsistent padding.
- **Main/left panel:** keep source selection, document drop zone, selected file details, and import action in a clear sequence. Make the upload target the visual focus. Show accepted file types/size and privacy context only where verified by the actual API constraints.
- **Right panel:** turn “Recent imports” into a useful, compact status card with active import pinned first, elapsed time, stage/count, and a link/action to resume or view results. Keep “Supported capabilities” visually secondary and consistent in width, typography, and spacing. Avoid a large empty right box when there are no recent imports; show a designed empty state and helpful next step.
- **Responsive behavior:** at desktop widths, align the two columns and their tops; at narrow widths, stack them in a sensible order with the active import visible near the upload controls. Avoid overflow, clipped controls, or oversized logos.
- **Duplicate password placeholder:** remove repeated placeholder/helper copy after tracing the actual widget/controller source. Keep a single clear label and a single hint, with correct show/hide and validation behavior if that field is genuinely needed.

### Loading animation and progress feedback

- Show an animated parsing indicator on the upload page and dashboard from the server-confirmed `PARSING` state until parsing completes. The dashboard should not show an indefinite spinner merely because a local upload button was pressed; bind it to the durable import job.
- Use a lightweight, product-consistent animation (subtle progress ring or document-to-holdings motion), not a blocking full-screen overlay. Keep a static progress/status fallback if animation is disabled.
- Pair animation with text and a live elapsed timer. Animation alone is not progress. Advance stages only from server-confirmed events/status; use a real stage pulse if exact fractional progress is unavailable, not a fake percentage.
- After parsing, transition to `SAVING_PORTFOLIOS x/N`, then `HOLDINGS_READY`; show `HISTORY_BUILDING` separately. On slow/no status updates, keep the timer moving and say “Still processing” with the latest confirmed stage and last-update time.
- Respect reduced-motion settings, keyboard focus, screen readers, contrast, and web/mobile layout constraints. Announce meaningful stage changes politely without repeating every timer tick.
- Avoid optimistic “success” on HTTP upload acceptance: acceptance means queued/processing unless the API contract explicitly confirms parsing and persistence are complete.

### UI acceptance checks

- Header, upload card, recent-imports card, and capabilities card align cleanly at supported desktop and narrow widths.
- Empty, hover, selected source, drag-over, uploading, parsing, saving, ready, partial, and failed states all have deliberate layouts.
- A parsing state is visible on both upload and dashboard; animation is smooth but subdued and has a reduced-motion alternative.
- Timer and confirmed stage remain understandable if polling is delayed or the user navigates away and returns.
- No duplicated password placeholder/helper remains; password validation and submission still behave as before.
- No sensitive filename, account detail, token, or raw server error is exposed in the status card.

## Backend/UI test-and-fix loop

Run this loop per vertical slice, not just once at the end:

1. **Inspect the real path:** confirm the upload route, event fanout, DTOs, cache owners, UI widgets, and existing deploy/build commands in each repo. Keep route-specific behavior explicit.
2. **Implement one thin slice:** backend import correlation/status and consumer timing first; then the UI state model and visible layout/animation. Keep changes isolated on the investigation branches and preserve unrelated work.
3. **Run focused backend checks:** compile and run the relevant consumer, normalizer, status API, authorization, idempotency, and error-path tests. Add tests for the new behavior because the user explicitly requested a tested fix. Repeat after every correction.
4. **Run focused UI checks:** formatter/analyzer and relevant widget/provider tests; build the target web app. Review actual rendered upload and dashboard states at desktop and narrow widths. Fix visual or state defects and rerun the affected checks.
5. **Inspect the diff:** verify API compatibility, event schema compatibility, no secrets, no unrelated files, and no misleading state transitions. Review retries, duplicate events, ordering, and reload recovery.
6. **Build and deploy backend to dev:** use the repository’s existing AM deploy configuration and Docker path, after checking the selected Kubernetes context and namespace. Follow the deploy skill’s `am deploy --env dev` path; do not force a `--via` override. If the deploy doctor or policy selects another route, stop and report that fact rather than bypassing it.
7. **Verify backend before UI rollout:** check deployment image/tag, pod readiness/restarts, service endpoints, relevant logs, and Grafana stage metrics. Call the authenticated read endpoints with a fresh dev token supplied through a secure process input, never inline in shell text. Assert HTTP status, response schema, authorization behavior, and list/account response shape. Do not fabricate an import ID to claim end-to-end success.
8. **Deploy UI to dev:** use its existing build/deploy workflow and configuration. Verify the served asset version and that the UI’s API base and auth configuration target dev. Confirm the page renders and status polling handles idle, active, delayed, terminal, and error responses.
9. **User-run document test:** tell the user dev is ready and ask them to upload a representative document in the dev UI. Do not upload or inspect a document outside the user-authorized flow. With the user’s consent and their test action, correlate the import by its safe import ID, inspect stage timestamps and API responses, and verify the saved portfolios appear in both the user page and selector.
10. **Loop on observed defects:** record the exact failing stage and response, fix the owning repo, rerun focused tests/build, redeploy only affected service(s), and repeat endpoint/UI checks until the agreed criteria pass. Keep a short iteration log with build tag, deployment time, test result, and remaining issue.
11. **Close out:** report exact commits/branch names, deployed image tags, pod readiness, endpoint status/schema result, Grafana evidence, user-upload outcome (if performed by user), and known limitations. If any gate fails, leave the issue open and provide rollback/recovery steps.

## Dev deployment and endpoint verification gates

### Before deployment

- Confirm branches are based on the intended `main` revision and inspect `git status` in every repo. Preserve unrelated dirty files.
- Inspect `.am.yaml`, current workflows, image tag scheme, Helm values, and the target dev release. Do not invent a parallel deployment path.
- Run `am deploy doctor --env dev`. Confirm Docker, registry credentials, Helm/kubeconfig, current context, target namespace `am-apps-dev`, and service/release mapping.
- Use the supplied kubeconfig path only as a local credential path. Check the active context and namespace before any apply/rollout action; never print kubeconfig contents or token values.
- Treat the bearer token pasted into chat as compromised. Revoke/rotate it and obtain a new short-lived dev token through the approved auth flow before endpoint checks. Never place it in `plan.md`, code, command arguments, or logs.
- Build the backend container using the repo’s supported build/deploy flow. Record the immutable image tag/digest for verification.

### Backend rollout gate

- Deploy backend with `am deploy --env dev` (no `--via` override) after doctor succeeds.
- Wait for rollout completion. Confirm expected image tag/digest, Ready replicas, no crash loop, and stable service health. Inspect recent logs for startup/schema/migration errors without exposing PII.
- Verify with read-only calls first: health/readiness endpoint, authenticated import-status endpoint contract, portfolio list, and accounts-hub endpoint. If import-status requires an actual job, verify its documented empty/not-found response safely; do not invent a successful import.
- Assert status code, content type, required fields/types, terminal vs nonterminal semantics, ownership rejection for an unauthorized identity, and reasonable latency. Record sanitized response examples only.
- Confirm Grafana shows request volume, latency, errors, consumer processing, and no stuck-import regression. No production writes or uploads are part of this gate.

### UI rollout and user acceptance gate

- Build and deploy UI with the repo’s existing dev pipeline; verify correct dev API configuration and that the target page loads the new asset version.
- Manually inspect the premium header/right-column layout, responsive stacking, duplicate placeholder removal, parsing animation, dashboard state, reduced-motion fallback, and error/empty states.
- Run a dev-only end-to-end test after the user uploads their chosen document. Confirm extraction response returns `importId` and expected count; progress advances from parsing to saving; each committed child is reflected; all expected portfolios appear in both relevant views; UI only says ready at the correct terminal condition; chart history remains an independent state.
- Compare measured stage latencies and endpoint response times to baseline. The fix is not complete merely because the spinner animates or the upload endpoint returns 200.

### Rollback and stop conditions

- Stop deployment if context/namespace is ambiguous, doctor fails, image tag cannot be tied to the tested commit, secrets appear in output, or required replicas fail readiness.
- Roll back only the affected dev release using its known-good image/config. Verify readiness and endpoint behavior after rollback.
- Keep event fields backward-compatible during the migration; do not remove old UI/backend behavior until all deployed producers and consumers support the new contract.
- Do not claim successful end-to-end upload until the user performs the dev upload and the persisted books are verified through both API and UI.
