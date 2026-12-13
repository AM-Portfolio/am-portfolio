# Mapped Accounts Zero Values — Verified Investigation & Local Fixes (2026-12-13)

## Summary of Verified Production Findings

Inspection of the live `GET /portfolio/v1/portfolios/accounts-hub` response on `am.asrax.in` (read-only) established that:

1. **Serving Backend:** Dashboard **User Hub -> Mapped Accounts** consumes `GET /portfolio/v1/portfolios/accounts-hub` from `am-portfolio` (`AccountsHubService`), not `am-analysis` or `am-trade-management`.
2. **Stored CAS Directory vs. Zero Cards:**
   - The `dematAccounts` list contained **18 directory rows** across two family personas (`10` with positive values, `8` with `holdingValue: 0.0`).
   - All `8` zero-balance rows (including the Motilal Oswal, Upstox, and Mirae Asset accounts visible in the screenshot) already had `holdingValue: 0.0` in the persisted CAS directory, with `validation.allOk: true`, and had **no** corresponding positive portfolio book.
   - `active` reflects the stored CAS account status, not whether current holdings or a positive broker book exist.
3. **Why Zero Cards Appeared First and Showed `21` Accounts:**
   - `DashboardUsersHubWidget` retained raw CAS import order instead of sorting funded accounts above `₹0` rows, placing zero-value demats at the top of the card grid while funded accounts (e.g., Dhan and Zerodha) appeared later.
   - `DashboardUsersHubWidget._buildMappedItems` appended `3` running `Broker` cards alongside the `18` directory rows (`18 + 3 = 21`).
4. **Why `You` Showed `(0 accounts, ₹0)`:**
   - All `18` directory rows and `5` persisted portfolio books were tagged under two `familyMemberId` values; `0` rows had `familyMemberId == null` (`primaryTotalValue = 0`).
   - In `am-email-extractor/brokers/_common/identity_match.py`, `resolve_identity_match` classifies an import as `FAMILY` whenever the CAS holder PAN/email/name does not match the logged-in JWT claims (`CasImportService.retagMatchingPrimary` also migrates matching primary CAS docs to the resolved family member).
5. **Why `Portfolio X-Ray` Differed from `User Hub` (`~₹1.41Cr` vs `₹1.57Cr`):**
   - `accounts-hub` uses `booksPlusDirectoryResidual`, which includes a funded Dhan CAS directory account that had no corresponding persisted book in `portfolios[]`, whereas `/v1/portfolios/summary` and `Portfolio X-Ray` aggregate persisted `portfolios[]` books only.

## Local Code Fixes Implemented

### `am-portfolio` (`fix/mapped-accounts-values` worktree)
- `AccountsHubService`:
  - Added `enrichMissingAccountValues(demat, rows)` to safely lift a zero directory `holdingValue` only when matched unambiguously (`1:1`, same persona) to a non-CDSL portfolio book.
  - Hardened `directoryMatchesBook(...)` so exact `portfolioId`, `boid`, and `accountNo` identity mismatches reject broker-name fallback.
  - Guarded primary CDSL-aggregator filtering via `PortfolioKind.isRealBrokerBook(...)` so primary-only CDSL books are not hidden when no real non-CDSL primary broker book exists.
- `PortfolioUpdateConsumerService`:
  - Invalidates the per-owner XIRR cache (`AccountsHubService.invalidateXirrCache(...)`) on `TRADE_SYNC` updates.
- Added unit tests in `AccountsHubServiceTest`.

### `am-modern-ui` (`am_dashboard_ui` on `feature/trade-ui-glassmorphism-theme`)
- Extracted shared persona-aware `directoryMatchesBook(...)` and `liftDirectoryAccountValues(...)`, and scoped `runningBrokersUnionDirectory` deduplication keys by `(familyMemberId, brokerCode)` in `accounts_hub.dart`.
- Updated `DashboardUsersHubWidget._buildMappedItems` to:
  - Lift unambiguous directory values from matched persona books.
  - Suppress duplicate running `Broker` cards when already represented in `dematOnly` via `directoryMatchesBook(...)`, while retaining unmatched running broker cards.
  - Apply an index-preserving sort descending by numeric value (`funded` accounts before `₹0` rows).
- Updated `dashboard_users_page.dart` and `advanced_account_row_mapper.dart` to reuse `liftDirectoryAccountValues(...)`.
- Updated/added regression widget tests in `users_hub_widget_test.dart`.

## Operational / Production Status (Read-Only Checks Only)

- **Branch Isolation & Deployment:** `am-portfolio` changes are isolated in the `am-portfolio-mapped-accounts` worktree (`fix/mapped-accounts-values` over `origin/main`). Production remains untouched (`am-portfolio-prod` Synced/Healthy at `48967836259` with pin `45967805691`; `am-modern-ui-prod` OutOfSync/Healthy at `49019894441` with pin `46010015908`; `am-email-extractor-prod` Synced/Healthy at `47639566098`). Note: `ed71dc9d` on `main` bumped `am-common-data/*/pom.xml` to `1.5.10-SNAPSHOT` while root `pom.xml` still specifies `am.common.version=1.5.9-SNAPSHOT`.
- **Prod Loki / API Telemetry Check Blocked on Auth:** `https://grafana.asrax.in/explore` redirected to `/login` (not authenticated), and Chrome DevTools `evaluate_script` is denied by user policy, so production Loki logs for `DHAN` fanout / `FamilyMember` resolution and direct `fetch` inspection of CAS/family endpoints require interactive Grafana login or CAS re-import in the UI.
