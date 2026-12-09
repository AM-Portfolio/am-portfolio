# CDSL upload and portfolio visibility follow-up

## What the dev logs showed

- The extractor parsed 103 holdings, classified the statement as a family import, and reported successful Kafka publication.
- The portfolio Kafka listener stopped after `PortfolioSnapshotService.rebindOrphanedBrokerSnapshots` hit `Unresolved compilation problem: com.github cannot be resolved to a type`. That history work ran after a portfolio upsert and before progress recording and acknowledgement, so the import could be partly saved with later events unprocessed.
- The root Maven build requested am-common-data 1.5.8 while the local reactor declared 1.5.9. The packaged fix uses the reactor's 1.5.9 JAR. History rebind and chart warmup run off the Kafka consumption path.
- Dev logs also show symbol normalization taking up to 31.5 seconds in a separate request. This is a candidate for further latency tracing. The timestamp alone cannot attribute the delay to this upload.
- Grafana MCP returned 401. The observations above come from Kubernetes pod logs.

## Upload and refresh behavior

- The dashboard had two instances of the same progress binder. Each stage notification and a two-second timer invalidated dashboard data, causing chart reloads while the import was still saving.
- The upload page showed duplicate progress in the right rail, drop zone, action button and snackbar. The new status panel sits below the upload tabs, shows elapsed time, and uses saved event counts when the server has a total.
- CDSL requests carry a correlation ID generated before the upload. The browser stores the ID and start time under the current environment and account. On reload, the tracker resumes the status request. READY ends progress and increments a generation once so the dashboard, Users hub and portfolio view refresh from the saved data.

## Dev acceptance

1. Verify the exact portfolio and extractor image tags are Ready on new pods. A successful health response can come from an old replica during rollout.
2. Sign in to the dev account and record the family member, portfolio IDs and counts returned by the portfolio list and accounts hub.
3. Upload the provided CDSL statement. Refresh once during parsing or saving. Check that the same import and elapsed time resume. Confirm the chart is stable while the import is running.
4. Require READY with six portfolio update events and one CAS envelope for this document. One of the six events can be a residual clear, so the event count is distinct from the number of visible portfolios. Compare visible books with the matched family member and the list and accounts-hub responses.
5. Compare upload response time, time to READY and time to the first successful post-READY read. Track Kafka lag, parsing, market symbol lookup, persistence, cache invalidation and chart warmup separately.

Local parsing of the supplied statement took 4.04 seconds and produced 103 holdings, 10 demat accounts, five mutual fund folios, six portfolio update events and one CAS envelope. This measures parsing and fanout only.

Both replacement dev pods became Ready and both health endpoints returned 200. The portfolio rollout initially failed Vault CSI authentication because the live class used the legacy mount and role. It was aligned with the canonical dev overlay (`jwt-nonprod`, `am-backend-role-dev`, audience `vault`). A fresh portfolio pod then started and joined the document Kafka consumer group. The authenticated upload and cross-page comparison still require a fresh dev session.

## Authenticated dev run on 9 December

- Baseline: portfolio list HTTP 200 in 1.81 s (13 portfolios). Users accounts hub HTTP 200 in 2.44 s (13 portfolios, 26 demat accounts and three family members).
- The upload returned HTTP 200 in 6.71 s with 103 holdings and a FAMILY match. The extractor logged six portfolio update records and one CAS document on partition 2.
- Import `ceb49b9d-9733-4b69-809e-9ac442e4d142` did not reach READY during the 115-second status check. Status returned 404 with no recorded progress, so the post-READY read comparison was not run.
- During the test window, the document consumer hit Kafka's poll timeout while processing earlier records and lost its partition assignment before committing an offset. Existing records on partition 2 included several sequential market lookups. Cap the document consumer's poll batch size, measure time per handler step, and remove redundant symbol lookups from its critical path. Then verify the partition catches up and repeat the authenticated status and cross-page checks.

## Consumer latency and browser notification follow-up

- The replay of partition 2 offset 1791 saved its Mongo document at 19:00:18, evicted the in-process holdings cache at 19:00:21, and did not return from heatmap Redis eviction until 19:02:56. The eviction scanned the Redis keyspace for a single owner's keys. The new implementation bumps an owner cache revision with one Redis write. Previous entries expire under their existing TTL.
- The document listener now fetches one Kafka record per poll and uses the existing batch symbol resolver once per portfolio. The standalone and trade mapper paths retain their original symbol handling.
- The browser waits on an authenticated, owner-scoped endpoint. After the backend records import progress, it wakes the waiting request. The client re-reads durable status and refreshes the portfolio views once READY is observed. A 12-second server timeout covers missed signals and different replicas. Clients also retain their status polling fallback.
