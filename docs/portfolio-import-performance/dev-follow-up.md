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

## Dev rollout on 10 December

- Published the locally built Docker image `feature-doc-import-b8be0fdd` to GHCR using chunked uploads. AMCTL deployed Helm revision 49 with the canonical dev Vault overlay.
- Confirmed the dev service endpoint points to the new Ready pod, running image digest `sha256:116aa7e9bb39b23abbe53a8c5a8abc058dea343a365866218ad2f3fa69739ff2` with zero restarts.
- Portfolio and extractor health returned HTTP 200. The wait and status routes returned HTTP 401 without a bearer token. The new document consumer joined its Kafka partitions and the startup log check found no consumer poll timeout or progress write failure.
- The PDF parsed offline into 103 holdings across six portfolio updates and one CAS envelope. A fresh authenticated upload still needs to confirm time to READY, notification delivery, and that the family portfolio IDs match across the portfolio list and Accounts Hub.

## Authenticated baseline on 10 December

- The supplied dev token reached the portfolio service on image `feature-doc-import-b8be0fdd`. The portfolio list and Accounts Hub both returned HTTP 500 on two attempts. The first responses took roughly 4.1 seconds, and the retry took 21.7 seconds.
- The portfolio logs show MongoDB socket read and server selection timeouts at `mongo.asrax.in:27017`. There is no MongoDB service in the dev Kubernetes cluster. The dashboard overviews endpoint returned HTTP 503, and `am-analysis-dev` has zero replicas and no service endpoints.
- The test stopped before sending the PDF because the required authenticated reads failed. Time to READY, completion notification delivery, and family portfolio agreement remain unverified on the new image.

## Infrastructure recovery and next authenticated upload

- Scaled `am-analysis-dev` to one replica. Vault initially timed out while mounting secrets. The same pod later completed startup and began serving requests.
- The authenticated baseline recovered. Portfolio list and Accounts Hub returned HTTP 200 with five matching-family books and 103 holdings each. Dashboard overviews returned HTTP 200 in 29.26 seconds after a previous request timed out.
- Import `8c11fdb5-63f9-4c18-a415-947bbfcb1db5` returned HTTP 200 in 19.63 seconds with 103 holdings and successfully published its Kafka events. It did not reach READY in the initial 160-second test or the follow-up status checks.
- Kafka initially rejected the document consumer's attempts to join its group with `NotCoordinatorException`. The consumer later joined and acknowledged queued offsets 1824–1830. One record took 27.15 seconds, including an 18-second ISIN batch and a company-name lookup that reached its five-second timeout.
- Redis opened its cache circuit during processing. The old progress store accepted a null Lua result from the cache template, allowing acknowledgment without progress. The follow-up patch uses a dedicated Redis template for import state and asks Kafka to retry the record when the progress write fails. A fresh upload is required to verify the follow-up patch.
