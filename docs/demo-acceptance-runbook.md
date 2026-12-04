# DESTINEDFX Managed MT5 DEMO Acceptance Runbook

This procedure is for one authorized broker DEMO account only. It must be executed on the real Windows host with the genuine MT5 terminal, MetaEditor, the deployed HTTPS bridge, and a broker DEMO account. It must never be run against a LIVE account and must never be reported as complete from fake terminal tests.

This file covers managed MT5 only. Direct Android Deriv acceptance, including its account-readiness gate and finite REAL authorization lease, is documented separately in [`deriv-acceptance-runbook.md`](deriv-acceptance-runbook.md).

## Preconditions

Record the bridge base URL, worker ID, MT5 terminal build, EA source/compiled build hash, broker company, exact server, login, currency, and account mode. Confirm that no broker password, worker token, Fernet key, or hosting secret is written into this record. Configure the MT5 terminal WebRequest allowlist manually with the exact bridge origin; the worker marker records this as an operator-required condition because MT5 does not reliably configure the allowlist through the startup INI.

Confirm `DESTINEDFX_WORKER_ID` is stable and present in the Windows service environment. Confirm the bridge `/health` liveness endpoint and `/health/ready` readiness endpoint, persistent database path, worker token authentication, and database backup policy. Confirm the app's Bot → Remote MT5 EA Bridge URL or embedded `MT5_MANAGED_SERVICE_URL` is the exact HTTPS origin; never insert a placeholder URL.


## Android login and real-balance data path

The automatic pairing and account registration path is:

1. Android obtains a short-lived signed assertion from the already authenticated DestinedFX Management session using POST /api/v1/auth/bridge-identity.
2. Android creates or reuses the permanent owner/device/broker/mode pairing with POST /v1/app/auto-pair, then verifies the returned app identity with POST /v1/app/pairing/verify. The generated pairing material is stored in Android Keystore-backed encrypted preferences; the user never enters a pairing code or Bridge token.
3. After the user selects FBS, Exness, HFM or Deriv MT5 and DEMO or LIVE, Android submits the broker-issued login, master password, exact server, access type, mode, and consent to POST /v1/app/login. This registers encrypted credentials and queues worker provisioning; HTTP 202 is **not** a successful broker login.
4. The Windows worker claims the queued provisioning job through POST /v1/worker/jobs/claim, launches the genuine MT5 terminal, and waits for the EA. The worker supplies the EA's generated pairing code and expected account identity internally. It does not ask the phone user to paste a code, API key, or terminal token into the EA.
5. The EA reads the actual terminal account using MT5 account APIs and sends POST /v1/terminal/heartbeat. Its account object must contain login, server, company, currency, account_mode, balance, equity, margin, free_margin, margin_level, and leverage. The account mode comes from ACCOUNT_TRADE_MODE (DEMO or REAL), not the Android mode selector.
6. Android reads GET /v1/app/state. The Bridge accepts only a recent, authenticated heartbeat (default maximum age 15 seconds) whose login, server, company, currency, and account mode match the registered account. The balance displayed by the Bot is this terminal-reported value; Render does not calculate, seed, or substitute a balance.

The critical distinction is that POST /v1/app/login queues setup, while the accepted terminal heartbeat completes broker login and supplies the real account snapshot. The Bot must remain AUTHENTICATING/waiting while the worker or EA is offline; it must not show a fake balance or treat a queued job as connected. A real broker account with an actual zero balance is still zero; the app must never invent a positive value.

### Health and log evidence

- GET /health: Bridge process liveness only.
- GET /health/config: durable database and configuration; confirm status=configured, automatic_pairing_ready=true, worker_bootstrap_configured=true, a non-empty management_step_up_key_fingerprint_sha256, and no automatic_pairing_blockers.
- GET /health/ready: durable execution and host readiness. Before a terminal is connected, NO_VERIFIED_TERMINAL_PAIRING is expected; after the worker and EA are ready, it should return status=ready.
- Render Bridge logs: check for startup vault-initialization errors and HTTP requests for /v1/app/auto-pair, /v1/app/login, /v1/terminal/claim, /v1/terminal/heartbeat, and /v1/app/state. A rejected request's HTTP status and safe error code matter more than the service's Live badge. Do not enable request-body or Authorization-header logging.
- Windows worker logs: expect the same job to move through PROVISIONING and AUTHENTICATING, then a message that the terminal authenticated and a fresh heartbeat was observed. Check safe failure codes such as WRONG_CREDENTIALS, SERVER_NOT_FOUND, NO_CONNECTION, WEBREQUEST_NOT_ALLOWED, or EA_OFFLINE.
- MT5 terminal Experts and Journal tabs: confirm the EA initializes, claims the generated pairing, and reports the same login/server/company/currency/mode as the account shown in MT5. Never share raw logs if they contain account identifiers or private network details.

Do not enter WORKER_BOOTSTRAP_TOKEN, DESTINEDFX_WORKER_TOKEN, the encrypted pairing secret, or a broker password into the EA. The worker handles terminal startup values and short-lived pairing internally.

## Execution checklist

1. Pair the selected DEMO profile from the native Android app and submit the exact login, broker server, password, `MASTER` or `INVESTOR` access level, and DEMO consent. Confirm DEMO and LIVE credentials remain independent.
2. Claim the job with the Windows worker. Confirm the stable worker ID, lease ownership, per-account portable terminal directory, executable identity marker, access type, expected login/server/mode, `startup_requires_start_command`, and `webrequest_allowlist_required` fields. Confirm no marker, log, or startup artifact contains the password.
3. Apply the MT5 WebRequest allowlist manually, launch the genuine terminal and EA, and confirm the terminal remains `AUTHENTICATING` until a fresh EA heartbeat is accepted.
4. Verify the heartbeat account exactly matches login, server, company, currency, and DEMO mode. Verify the bridge reports a fresh heartbeat, eligible EA state, connected terminal, and correct trade permission. Verify an INVESTOR profile remains read-only.
5. Send START once. Record the request ID. Confirm the bridge and Android UI show queued, then acknowledged, then strategy activated only after the matching acknowledgement and fresh heartbeat. Repeat the same request ID after an induced HTTP timeout and confirm no duplicate command or order is produced.
6. Observe a genuine strategy cycle. Confirm the EA reports the order lifecycle separately: submitted/pending, partially filled if applicable, filled with actual executed volume, rejected/cancelled, position reconciled, actual SL/TP, and closed deal history. `TRADE_RETCODE_PLACED` must remain submitted/pending, never filled.
7. Compare the heartbeat active-order list, open-position list, and closed-deal list against the MT5 terminal and broker history. Record order ticket, deal ticket, position ID, requested volume, executed volume, actual entry, SL, TP, commission, swap, realized P/L, and timestamps.
8. Confirm risk behavior using broker-supported volume step, minimum stop distance, fresh quotes, free margin, daily loss, concurrent-position limits, and the selected cost model. Choose this in the Android Bot account form before registration; the selected model and values must travel through the bridge to the worker and generated EA settings. For `OBSERVED_ROUND_TURN`, confirm at least three representative same-symbol deal samples exist in the 30-day history. For a commission-charging account, use `CONFIGURED_ROUND_TURN` or `CONFIGURED_PER_SIDE` only with the correct amount verified against official broker pricing, in account currency per standard lot, plus a genuine evidence reference. For an account whose official terms confirm zero commission, use `ZERO_COMMISSION_SPREAD_ONLY`; the EA must still calculate positive live spread and slippage costs before placing an order. If the model/reference is invalid, or costs cannot be calculated, confirm that the EA blocks entry. A reference string alone is not independently verified by the app.
9. Send STOP and confirm new entries are blocked while existing positions, pending orders, and broker SL/TP remain untouched. Separately test each explicit destructive action in DEMO: selected order cancellation, EA-magic-only bulk pending cancellation, selected position closure, and close-all after the account-bound confirmation prompt. Include partial closure, broker rejection, timeout and terminal restart. Compare each item's result with fresh MT5 order/position snapshots and broker history; never retry an unknown outcome with a new request ID.
10. Induce heartbeat loss or terminal crash. Confirm START/RESUME and destructive actions are blocked immediately, the worker enters bounded recovery, a restarted terminal remains AUTHENTICATING, and READY returns only after a fresh account-matched heartbeat. Confirm no duplicate order or destructive operation appears after recovery.
11. Test a pending or partially filled order if the broker supports one in DEMO. Confirm reconciliation uses the same order/deal identifiers and actual remaining/executed volume.
12. Revoke pairing. Confirm the worker verifies process identity, terminates only the owned terminal, quarantines or deletes only after definite process death, and the bridge rejects subsequent authenticated operations.

## News-provider and report acceptance gates

Before START, configure `NEWS_PROVIDER_URL` to an authorized HTTPS provider that returns the bridge news-verdict contract: `status`, `source`, `retrieved_at_ms`, `coverage_from_ms`, `coverage_to_ms`, `affected_currencies`, and, when applicable, `event`, `currency`, `event_time_ms`. `NEWS_PROVIDER_TOKEN` is optional and must be supplied only through the service environment. The provider is not bundled and no API key is embedded in this repository; if it is unset, unreachable, stale, incomplete, malformed, or unable to map the instrument, the bridge and EA must report `NEWS UNKNOWN — TRADING BLOCKED`. This is a deployment blocker, not a clear-calendar result.

For the genuine DEMO run, record a fresh `NEWS CLEAR` verdict for the exact symbol immediately before entry, including source, UTC retrieval time, coverage interval, affected base and quote currencies, and blackout start/end. Repeat with a relevant high-impact event and verify `HIGH-IMPACT NEWS — TRADING BLOCKED` before and after the 30-minute boundaries. Verify an unrelated-currency event does not block a mapped FX pair, while an unmapped instrument remains blocked. Verify an EA-owned pending entry is cancelled and confirmed in broker order history, while a manually placed order and existing position remain untouched.

After the first broker-confirmed fill, wait for the Android Bot screen to synchronize `/v1/app/trades` and verify an `OPEN_TRADE_DEMO_...pdf` appears under `Downloads/DestinedFX/TradeReports/DEMO/`. Confirm requested versus cumulative executed volume, order/deal/position identifiers, floating P/L, actual SL/TP verification, news evidence, and unavailable values are labelled `UNAVAILABLE`. After all closing deals reconcile, verify one stable `FINAL_TRADE_REPORT_DEMO_...pdf` aggregates every closing deal, gross P/L, commission, swap, fees and net P/L. Repeat the same heartbeat and reconnect to prove no duplicate PDF or double-counted money. This runbook's acceptance scope remains DEMO; any LIVE use requires separate explicit authorization and a distinct approved procedure.

## Evidence to retain

Retain timestamped redacted bridge health/readiness responses, worker lifecycle markers without secrets, Android screenshots, EA heartbeat samples, MT5 terminal journal excerpts, order/deal/position exports, and the final bridge command history. Redact login if organizational policy requires it, and always remove passwords, tokens, encryption keys, and private URLs before sharing.

## Server-recorded DEMO soak evidence

The Bridge records daily DEMO telemetry only from fresh authenticated heartbeats belonging to the current READY MASTER pairing. Each daily row is bound to the exact login/server/company/currency/mode digest, broker-credential generation, worker ID and generation, and host generation. A changed identity in the same UTC day invalidates that day's row.

Acceptance compares the submitted `accepted_days` with the Bridge's own consecutive UTC daily rows. Each selected day requires at least 12 heartbeats, a sample span of at least 60 seconds, a clear risk sample, a clear news sample, and a reconciliation snapshot. The accepted record also requires at least two distinct EA process instance IDs observed in those days and at least one fully closed trade in the Bridge trade ledger for that same DEMO pairing.

`bridge_proof` is a canonical SHA-256 checksum of the evidence JSON fields (excluding `bridge_proof`). It detects document mismatch; it is **not** a broker signature, a host signature, or independent verification of external files. `evidence_paths` must identify retained redacted owner-side artifacts. The Bridge validates these as safe relative path references but does not read arbitrary files from the owner's PC. The owner must inspect and retain the terminal journal, broker history, reconciliation export, restart proof, and final report described above.

Automated tests seed synthetic daily rows and a synthetic closed ledger record to exercise the contract. They do not count as a real soak, broker confirmation, or DEMO acceptance.

## All four MT5 broker DEMO acceptances

The Bot supports four MT5 terminal broker profiles. Execute a separate acceptance for each profile; do not copy an identity, server, heartbeat, acceptance digest, or order result between brokers.

| Broker profile | Exact Bot route | Actual broker DEMO account | Acceptance |
|---|---|---|---|
| FBS | `FBS_MT5` | Owner must select the exact FBS-issued DEMO server | NOT RUN |
| Exness | `EXNESS_MT5` | Owner must select the exact Exness-issued DEMO server | NOT RUN |
| HFM | `HFM_MT5` | Owner must select the exact HF Markets-issued DEMO server | NOT RUN |
| Deriv MT5 | `DERIV_MT5` | Owner must select the exact Deriv MT5 DEMO server | NOT RUN |

For each row, independently: (1) provision that broker's own MT5 terminal mapping on the host; (2) enter the broker-issued DEMO login/password/server only in the authenticated Bot login flow; (3) verify terminal-reported company, login, exact server and DEMO mode; (4) wait for the identity-bound fresh EA heartbeat and worker READY; (5) inspect a fresh quote and symbol specification; (6) only after explicit owner approval, run one minimum-validity DEMO order through the EA with broker-valid SL/TP and reconcile the exact order/deal; (7) verify close, closed history, restart/reconnect, duplicate suppression and STOP; and (8) retain a redacted report with commit/APK/EA/host checksums, broker brand, server, timestamps, terminal build, heartbeat age, broker ticket/deal, SL/TP and reconciliation verdict. Never include passwords, tokens, access assertions or private network URLs.

CI, source audits, broker-name aliases, successful login forms, fixture tests and an EA compiler result are not DEMO acceptance. A brand remains NOT VERIFIED until its own genuine terminal and broker-side evidence exists. No credentials are requested or accepted in repository issues or chat.


## Current environment and shortest safe first-DEMO path

The Render Blueprint in this branch is deliberately **Render Free**: it has no persistent disk, stores SQLite at `/tmp/bridge.sqlite3`, sets `EXECUTION_STORAGE_DURABLE=false`, and uses `BRIDGE_HOST_PROFILE=EPHEMERAL`. Render Free storage can be lost on restart or redeploy. `/health` may report that the Bridge process is responding, but `/health/ready` correctly returns `503 NON_DURABLE_STORAGE`. Public account registration, automatic pairing, worker job claiming, terminal pairing, real MT5 balance reporting, and managed execution therefore remain disabled. Do not submit broker credentials or launch the managed worker against this Free deployment. The Windows worker, MT5 terminal, and MetaEditor remain separate and are not hosted by Render.

The Management API public verification key and worker bootstrap configuration do not override the Free storage guard. The matching `MANAGEMENT_STEP_UP_PUBLIC_KEY` is a prerequisite only for a future durable deployment. A permanent pairing or real-balance acceptance must not be claimed while this branch remains on Render Free.

For the shortest safe first DEMO acceptance, do not skip any gate: (1) verify service storage/backup and configure the exact HTTPS origin and MT5 WebRequest allowlist; (2) register one explicitly consented DEMO `MASTER` account in the native app using the broker-matched cost model and documented commission units; (3) let the paired Windows worker claim/provision the account, then verify the genuine terminal's identity, DEMO mode, fresh heartbeat, `READY` eligibility, trade permission, and fresh `NEWS CLEAR`; (4) verify the EA and selected strategy's closed-candle rationale and all live quote, spread, slippage, cost, stop, margin, risk, and net-2R gates before sending START once; (5) confirm any submitted order, fill, deal and reconciliation directly against broker/terminal records and the Android state; and (6) send STOP, verify no duplicate command/order, then revoke pairing. Keep the detailed checks below for every acceptance run and retain redacted evidence. Abort without placing an order whenever a required status or cost is unknown.

This sandbox has no authorized Windows MT5 terminal, MetaEditor, broker login, DEMO account, or Android emulator/ADB. The local Android SDK is also unavailable. Automated coverage validates protocol, lifecycle, cost contract, URL safety, telemetry schema, Android unit tests when Gradle dependencies/tooling permit, EA source contracts, and failure handling only. It does **not** verify a genuine broker connection, MetaEditor compilation, DEMO order, fill, partial fill, cancellation, position closure, close-all, SL/TP, closed deal, official MT5 visibility, WebRequest allowlist, or recovery against a real terminal. Those items remain unverified until the bridge is restored and this runbook is executed by an authorized operator on genuine DEMO infrastructure.

## All-strategy parity acceptance

The EA now accepts the same eight managed identifiers as the Android registry and dispatches each to a deterministic closed-candle path: SMC confluence, ICT Silver Bullet, Wyckoff, Supply and Demand, Volatility Breakout, Mean Reversion, Multi-EMA Trend Following, and Liquidity/Stop Hunts. For each selected identifier, record the strategy ID/version in the START configuration, heartbeat, signal, ledger record, and PDF report. Verify at least one positive fixture and one invalidation or insufficient-data WAIT/REJECT result per strategy before enabling it on DEMO. Do not infer success from the Android signal engine; the genuine MT5 terminal must show the corresponding EA rationale and broker-reconciled result.

For every strategy, verify decisions use closed candles only, reject stale quotes or insufficient history, deduplicate the same signal bar, and retain the reason when news, cost, risk, margin, minimum volume, or broker constraints reject an entry. Breakout volume is broker tick activity and must never be described as centralized exchange volume. Unsupported instruments or missing provider mappings remain `NEWS UNKNOWN — AUTOMATED ENTRY BLOCKED`.

## Audit findings and resolution

The repository audit found that the Android registry and deterministic Kotlin engine exposed eight strategies, but the managed EA validator and scanner accepted only ICT Silver Bullet. The EA now validates and dispatches all eight identifiers through closed-candle, strategy-specific setup functions; the runbook still requires genuine MT5 DEMO evidence for each path. The audit also found a six-hour EA-side news acceptance window; it is now bounded by the bridge-provided freshness value, capped at 120 seconds, with strict source, coverage, relevance, and event evidence checks. Separate broker fees were absent from the closed-deal/PDF net calculation; fee fields now remain nullable when unavailable and net P/L is reported as `UNAVAILABLE` rather than silently assuming zero.

Still unavailable in this repository environment are Windows MetaEditor compilation, a genuine broker news provider, MT5 WebRequest configuration, broker DEMO credentials, real fills/partial fills, and broker-confirmed report reconciliation. These are acceptance gates, not claims of completion.

## Direct Android Deriv acceptance

Follow [`deriv-acceptance-runbook.md`](deriv-acceptance-runbook.md) for the direct Deriv path. It covers the exact authenticated account/session, fresh balance and portfolio, unresolved-execution gate, the 60-minute process-memory REAL lease, pre-purchase revalidation, and DEMO-only broker acceptance. Do not infer Deriv acceptance from the MT5 checks in this file.

## Render durable Bridge deployment and LIVE safety boundary

The Render Blueprint on this branch stays on the Free plan: it has no disk, uses `/tmp/bridge.sqlite3`, sets `EXECUTION_STORAGE_DURABLE=false`, and reports an `EPHEMERAL` host profile. No paid plan, disk, or Render sync is part of this change. This is health/diagnostics-only: the Bridge must continue rejecting public account registration, pairing, worker claims and managed execution with `NON_DURABLE_STORAGE`. To restore permanent pairing and real-balance operation later would require durable storage and explicit owner approval; do not bypass the guard by setting the durable flag to true on ephemeral storage.

The existing Render service must also receive MANAGEMENT_STEP_UP_PUBLIC_KEY from the Management API's matching Ed25519 verification-key endpoint. On an existing Render service, a newly introduced sync:false variable is not automatically populated by Blueprint sync; add it in the service's Environment dashboard. The Android APK must be built with the public Bridge origin in GitHub Actions variable MT5_MANAGED_SERVICE_URL and the matching Management origin in MANAGEMENT_API_ORIGIN.

The owner-operated Windows worker and genuine MT5 terminal are still required for both DEMO and LIVE account login and actual account telemetry. This Windows worker can provision and report a LIVE account snapshot, but Windows process isolation has not been independently verified for LIVE order authorization; do not interpret LIVE login/balance visibility as permission to place real orders. LIVE arming and trading remain fail-closed until the required host isolation evidence is implemented and accepted.

A successful /health response, a Render Live badge, a queued job, or a terminal process launch is not account acceptance. Require a fresh authenticated heartbeat with matching login, server, company, currency and account mode, then compare the balance shown in the app with the same account in the genuine MT5 terminal.
