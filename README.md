# DestinedFX Analyzer 5

INSIDE GITHUB ONLY - Open Codespaces, run 1 command, test DEMO APK - No laptop, No VPS, ₦0

LIVE needs persistent host, Codespaces = DEMO ONLY

## GitHub Codespaces DEMO quick start

1. Open the [DestinedFX Codespaces branch](https://github.com/destinedai/DESTINEDFX-ANALYZER5/tree/feat/self-hosted-linux-host-runtime), choose **Code → Codespaces → Create codespace on feat/self-hosted-linux-host-runtime**, and let the automatic container setup finish.
2. Codespaces automatically starts the supervised Bridge, Management API, host agent and isolated MT5 worker when the container opens. To start or verify the same host from the Codespaces terminal, run this **one command**:

   ```bash
   bash deploy/codespaces/start-demo.sh
   ```

3. Wait for **PASS: Codespaces DEMO host is ready**. Ports 8000 (Bridge) and 8010 (Management API) are forwarded by the devcontainer; after the security and HTTPS checks pass, the startup script makes them public automatically. Do not use the Ports tab, copy URLs, or run a port-forward command.
4. In the DestinedFX APK, open **Bot → Codespaces Host**. Tap **AUTHORIZE GITHUB** once and approve the one-time GitHub device request, then tap **START HOST**. The app starts/reuses the Codespace, discovers the verified Bridge URL and Management API URL, and saves the Bridge connection automatically.
5. Select a broker **DEMO** account in Bot and enter that account's own broker-issued credentials. A connected Bridge is not a broker login: DEMO terminal identity and a fresh EA heartbeat must be verified before the app reports the account as ready.

Get the **DEBUG APK — DEMO test only** from the [Build APK GitHub Actions workflow](https://github.com/destinedai/DESTINEDFX-ANALYZER5/actions/workflows/build-apk.yml). Use its verified artifact; CI builds do not prove a real broker login or a filled order.

Codespaces runs with the EPHEMERAL profile. Public ports remain private until the Bridge K3 hardening tests, unauthenticated-request rejection, Management API/PostgreSQL readiness, EdDSA key check, forwarded HTTPS checks and GitHub port inventory all pass. Failed checks leave ports private.

DestinedFX is a native Android application built with Kotlin and Jetpack Compose. It combines market-data analysis, account and risk monitoring, and broker-specific automated execution paths. The Android app, Python analysis module, FastAPI Bridge, managed worker, and MT5 Expert Advisor are separate parts of the system. A file or CI test in this repository does not mean that a public Bridge, terminal, broker account, or trading session is running.

## What the Android app does

The primary workspaces are **Home, Analyzer, Bot, Watchlist, and More**. Settings contains the DestinedFX management account and provider/connection preferences. The Bot workspace contains broker login and account profiles, the remote MT5 Bridge panel, account telemetry, EA controls, and existing-order/position management.

| Workspace | Actual responsibility |
|---|---|
| Home | Account/market overview and current app state |
| Analyzer | Biquote quotes and OHLC candles, deterministic Kotlin signal analysis, multi-timeframe context, strategy evidence, blockers, and native chart display |
| Bot | Broker selection and login flows, account-mode controls, managed MT5 Bridge/EA monitoring, Deriv multiplier service controls, and supported position/order management |
| Watchlist | Selected-market and feed monitoring |
| More / Settings | Management account, preferences, diagnostics, and supporting app workspaces |

The app must distinguish market analysis from broker evidence. A public quote, local signal, HTTP 200, or queued Bridge command is not proof of a logged-in broker account or a filled order.

## Analyzer: how market data becomes a signal

### Data sources

The Analyzer and watchlist use Biquote's anonymous REST and SignalR APIs; no API key, signup, or MT5 login is required. Quote requests batch symbols with repeated `symbols` parameters and cache results for 500 ms. A one-second REST poll continues when the tick hub is unavailable or stops sending updates. Candle history is read from the documented per-symbol OHLC endpoint for M1, M5, M15, H1, or D1 intervals.

The MT5 Bridge is reserved for account login, balance, positions, and order execution. Its ticks and candles are not used by the Analyzer or live-price views. The chart uses the app's native candle renderer with the same Biquote OHLC data; it does not depend on a remote chart widget.

### Analysis sequence

1. The repository refreshes a Biquote quote and requests OHLC history for the selected symbol and timeframe.
2. Invalid, duplicate, future-dated, zero-price, or malformed candles are discarded. The analysis path uses closed candles and validates timestamp order and interval gaps.
3. The Kotlin deterministic SignalEngine evaluates the strategy, market structure, selected higher-timeframe context, spread, session, and authenticated news verdict.
4. A trade plan is displayed only when the engine returns a valid plan with correctly sided entry, stop and target and at least the configured minimum reward/risk. A WAIT, BLOCKED, or incomplete result is not converted into BUY/SELL.
5. The packaged Python quantitative module runs as a secondary, analysis-only check on the same identified candle snapshot. It does not submit orders and does not assign a win probability. Python/Kotlin disagreement is surfaced and blocks execution; Python is not used as a replacement for a missing Kotlin result.

The Analyzer refreshes candle inputs every five seconds and recomputes when a new quote arrives. Closed-market responses retain the last valid price and show a muted **Market Closed** state. If there is no fresh quote or validated history, the Analyzer stays in WAIT and does not substitute broker ticks, demo prices, or sample candles.

### Provider wait budgets

The Biquote quote poll runs once per second and retries with backoff after transient failures. The Analyzer independently refreshes native OHLC candles every five seconds, retaining the last complete candle series while the network recovers.

DATA_UNAVAILABLE remains a valid result when the feed is disconnected, the symbol is unsupported, the provider returns no usable history, the candle series fails integrity checks, or the snapshot is stale. The reason should be visible in the Analyzer diagnostics. It must never be hidden by fabricated prices or an unsafe fallback.

## Bot: login, pairing, orders and controls

### Account and Bridge login

The MT5 managed-account path uses two separate identities:

- The **DestinedFX management account** signs a short-lived management identity assertion. The app stores the management session in encrypted Android storage when secure storage is available.
- The **broker account** is selected separately by broker brand and DEMO/LIVE profile. The owner enters the broker login number, exact broker-issued server, password and MASTER or INVESTOR access type, and explicitly consents to the managed connection. Broker credentials are not management-account credentials.

The MT5 server picker searches the bundled offline Demo/Live catalog; it does not depend on network search. Owners can type a custom server from their broker dashboard, save it to the selected broker/mode profile, and reuse it on the next login.

The management API and MT5 Bridge are separate HTTPS services and require separate origins. Set the public build variable `MANAGEMENT_API_ORIGIN` to the deployed application-management API origin when building the APK. The API must return `/ready` with `status=ready` and publish its Ed25519 Bridge verification public key at `/api/v1/auth/bridge-verification-key` with issuer `destinedfx-management` and audience `destinedfx-bridge`. Never put the backend private signing key in the APK or Bridge.

A debug APK can also be configured without a build-time management URL: open **Settings → Account & Management Service**, enter the management API's bare public HTTPS origin, and select **VERIFY & SAVE MANAGEMENT API**. The app probes readiness and the public key endpoint before saving the origin in Android encrypted storage. It sends no credentials or bearer during this probe. Management sessions are bound to the exact origin that issued them and are cleared when the origin changes. Release APK builds fail unless a real public HTTPS `MANAGEMENT_API_ORIGIN` is configured; a passing APK build alone does not mean the management backend or Bridge has been deployed.

For initial MT5 managed registration, the app checks secure storage, a valid HTTPS Bridge origin, Bridge configuration, and host per-user terminal isolation before submitting broker credentials. It saves each profile separately and binds the request to the selected broker/mode and credential generation.

The app then pairs the selected profile with the Bridge. When the public Bridge reports public_exposure, MT5RemoteBridgeClient requests a one-use, ten-minute owner bootstrap code over HTTPS using the signed management identity. The raw bootstrap code is not saved on the phone. The Bot's bootstrap-code field is a manual recovery fallback; leave it blank for automatic issuance. The resulting app token is stored in encrypted app storage. A pairing token is not a broker password and does not itself verify that MT5 is logged in.

The Bridge provisions an isolated per-pairing worker/terminal slot. The app treats the account as verified only after the terminal reports the exact login, server, company/broker identity and account mode and sends fresh EA heartbeat evidence. A missing or stale heartbeat is OFFLINE/UNVERIFIED, not connected.

### MT5 automated entry path

The app does not expose an unrestricted generic BUY/SELL Bridge command. It does provide a constrained, explicit-confirmation PLACE_MARKET_ORDER path for the first configured EA symbol on a verified persistent host. The phone supplies the requested side, risk, volume, fresh quote, stop and target; the Bridge and MT5 EA revalidate the account, MASTER permission, DEMO/LIVE authorization, quote freshness, risk/news limits, costs, margin, broker volume steps and protective-price constraints before the EA makes the broker call. A queued or acknowledged command is not a fill. Its managed MT5 command contract is:

- START, STOP, PAUSE, RESUME, and EMERGENCY_STOP for EA lifecycle control.
- CANCEL_PENDING_SELECTED, CANCEL_EA_PENDING, CLOSE_POSITION_SELECTED, and CLOSE_ALL for supported management of already-existing orders or positions.

When the owner starts the Bot, the phone queues a profile-scoped command with a UUID, selected strategy and risk configuration. The Bot requests AUTO symbol discovery and its supported scan timeframes. The MT5 EA expands AUTO against up to 32 instruments selected in MT5 Market Watch, then runs its own strategy scanner; Analyzer signals are not involved. The server returns a command ID and queue state. The app does not call a queued command a fill. It polls the Bridge and waits for the matching terminal acknowledgement and fresh heartbeat.

The **MT5 EA** owns the final broker call for both explicit phone-originated market-order requests and automated strategy entries. The phone-originated request is narrowly scoped to the first configured EA symbol and includes the requested volume, which the Bridge and EA revalidate. After START, the EA scan evaluates configured symbols/timeframes and closed-candle setups. For an eligible setup the EA performs its own broker-side trade.Buy() or trade.Sell() call. Before submitting, the EA rechecks account identity and mode, the authenticated Bridge heartbeat (15-second stale boundary), terminal and broker permissions, daily risk, concurrent-position cap, symbol selection, fresh quote, stop/target side and distance, verified commission model, spread, slippage allowance, net reward/risk, available margin, news verdict, signal de-duplication, and persisted order-intent state. It reconciles the broker return code/deal/order and reports FILLED, PARTIALLY_FILLED, ORDER_SUBMITTED, REJECTED, or UNKNOWN as supported by the actual response.

This is EA-managed automated execution, not an Android manual ticket. An EA strategy being present in the registry does not prove that it is profitable or has been tested on a real broker.

### Existing position and pending-order management

The Bot only enables position/order actions from a fresh identity-matched terminal snapshot. It checks exact ticket/position identifiers and EA ownership before sending a change. CLOSE_ALL requires a server-issued one-use confirmation token. After a command, the UI reconciles the server command, EA per-ticket acknowledgement and later terminal snapshot; an uncertain result remains UNKNOWN and is not blindly resent.

STOP and EMERGENCY_STOP stop scanning and start the EA's persisted close-out process. The EA cancels DestinedFX-owned pending orders and closes DestinedFX-owned positions, retrying unresolved exposure on later timer cycles until a fresh terminal snapshot confirms zero Bot-owned positions and orders. Manual trades and positions from other EAs are intentionally untouched. The Android app reports close-out success only after a fresh authenticated MT5 snapshot shows STOPPED with no Bot-owned exposure.

### Other broker execution paths

- **Deriv Options:** a separate Android foreground service implements supported MULTUP/MULTDOWN multiplier flows for supported synthetic underlyings. It requires a verified selected Deriv account, current DEMO acceptance, fresh quotes, strategy/product support and Deriv-specific risk/session checks. The Bot blocks Forex/CFD symbols in this multiplier route. The current service recovery path is DEMO-only; do not treat a saved REAL setting as a restarted LIVE session.
- **cTrader:** OAuth/account and market-data integration is read-only. cTrader order placement is not implemented.
- **Generic MT5 direct adapter / generic Forex/CFD route:** does not bypass the managed EA Bridge path or the common mode/risk policy. The app's generic direct MT5 adapter is not a substitute for the managed MT5 EA order route.

## DEMO, LIVE and host profile safety

ModeArmingPolicy is the shared mode gate. DEMO acceptance is account- and credential-generation-bound. LIVE requires a separate verified LIVE profile, fresh account/terminal evidence, explicit management reauthentication, exact typed confirmation, risk checks and a short-lived process-local lease. Restarting the app or expiring the lease does not silently restore LIVE authorization.

**LIVE requires a persistent host.** The Bridge reports PERSISTENT or EPHEMERAL; missing or unknown host metadata is treated as EPHEMERAL. The app and EA fail closed when the host is not independently verified as persistent. The Bot now displays the observed host profile and the reason LIVE is blocked. This policy has intentionally not been removed.

The production execution target implemented in this repository is the persistent, owner-operated Ubuntu x86-64 host documented in [scripts/linux-host/README.md](scripts/linux-host/README.md). Its systemd deployment runs the Bridge, Management API, root host-attestation agent and isolated per-pairing Linux slot worker; each pairing receives its own non-login Unix identity, Wine prefix and MT5 terminal tree. This is an implemented installation/runtime path, not an assertion that an owner host or genuine MT5 terminal has already been installed, deployed or broker-accepted. CI and source tests do not prove real terminal connectivity or order execution.

GitHub Codespaces remains an EPHEMERAL development/DEMO test host with a finite lifetime and idle shutdown. It reuses the isolated slot-worker code for tests but is not the persistent production host and cannot establish LIVE readiness. The separate owner-operated Windows/Tailscale worker kit remains available as a Windows-specific path. It protects its state with DPAPI and registers password-logon background tasks under the same Windows owner identity, triggered at boot and sign-in. This can run the Bridge supervisor while the owner is signed out, but separate /portable directories do not prove per-account Windows OS isolation; Windows multi-user LIVE remains blocked until process SIDs/tokens and account-specific ACLs are independently verified. The PC must remain powered, awake and network-connected, and actual sign-out/reboot MT5 heartbeat acceptance is still outstanding.

The Azure for Students template creates only a VM/Tailscale bootstrap; it does not install or enable the persistent Linux Bridge/host-agent/isolated-slot systemd runtime, encrypted credentials, or genuine MT5/EA template. Trading remains blocked until the operator separately installs the Linux host stack and completes real-host/DEMO acceptance. The Render Free blueprint is deliberately liveness-only and non-durable; it is not a trading Bridge.

The phone's Codespaces controls authorize GitHub using the GitHub device flow and start/stop the repository Codespace. START HOST now waits for the Codespace, derives the documented port-8000 HTTPS origin, probes `/health/live`, `/health` and `/health/config`, checks the exact forwarded hostname and public-exposure flag, and saves the Bridge origin only after those checks pass. DISCOVER BRIDGE URL repeats the same verification for an already-running Codespace. It never sends the GitHub OAuth token to the forwarded Bridge. The mobile client currently uses GitHub's documented `app.github.dev` forwarding domain; if GitHub changes the forwarding domain or public-port access is blocked, discovery fails closed rather than saving an unverified URL. The public pairing bootstrap can then be obtained automatically using the signed management identity.

## Read-only repository and Bridge audit

Run the project audit from the repository root:

~~~sh
python scripts/destinedfx_readiness_audit.py
python scripts/test_destinedfx_readiness_audit.py
~~~

The audit checks Biquote batch polling and market-data separation, Bot pairing and command paths, EA order safeguards, the persistent-host LIVE gate, and README coverage. It is read-only. It does not deploy or start a host.

To inspect an already-running Bridge, pass its bare HTTPS origin:

~~~sh
python scripts/destinedfx_readiness_audit.py --bridge-url https://your-bridge.example
~~~

This makes read-only GET requests to /health, /health/config, and /health/ready. To also request /v1/app/state, set DESTINEDFX_AUDIT_APP_TOKEN in the local environment and run:

~~~sh
DESTINEDFX_AUDIT_APP_TOKEN='your-app-token' \
  python scripts/destinedfx_readiness_audit.py --bridge-url https://your-bridge.example --authenticated-state
~~~

The token is read from the environment, sent only to /v1/app/state, and is never printed or written to disk. The report omits account login, server, password and token values. A successful health/readiness probe does not prove an MT5 terminal, EA heartbeat, broker login, or accepted broker order.

## Build and test

Requirements depend on the task: a compatible JDK and Android SDK for Android builds, Python 3.12 for the packaged/offline analysis and Python tests, and Windows with MetaEditor for genuine .ex5 EA compilation.

~~~sh
./gradlew testDebugUnitTest --stacktrace
./gradlew assembleDebug --stacktrace
./gradlew connectedDebugAndroidTest --stacktrace  # connected device or emulator
python -m pytest -q bridge scripts/test_deriv_demo_smoke.py
python scripts/test_destinedfx_readiness_audit.py
python scripts/destinedfx_readiness_audit.py
python -m pytest -q managed-worker mt5-ea
~~~

Install bridge/requirements.txt before running the Bridge tests. See [Android setup](docs/development/ANDROID_SETUP.md), [build and test details](docs/development/BUILD_AND_TEST.md), [system architecture](docs/architecture/SYSTEM_ARCHITECTURE.md), and [data provenance](docs/security/DATA_PROVENANCE.md).

## Deployment and verification boundary

The workflows under .github/workflows/ validate source, build artifacts and run offline/unit/emulator tests. Each result applies only to the exact commit and completed jobs. APK metadata records the source SHA, package/version, SDKs, ABIs, size, checksum and signing certificate fingerprint; see docs/deployment/APK_SIGNING.md. A debug APK is not a production-signed release. Owner-host acceptance levels and the real two-user Linux isolation command are defined in docs/deployment/LINUX_HOST_ACCEPTANCE.md.

The following require owner-side runtime evidence and are not established by a green CI run:

- A live Codespace or persistent Bridge host running and externally reachable.
- A compatible Wine/MT5 terminal starting cleanly, with the real EA attached and authenticated.
- A broker-owned DEMO login, verified company/server identity, fresh heartbeat and successful demo order/fill/reconciliation.
- Full Android Bot UI comparison against MT5 Android and physical-device operation.
- Persistent-host deployment, production management-key configuration, provider credentials and independent LIVE verification.

Never add broker credentials, management assertions, pairing tokens, GitHub tokens, TLS private keys, or API secrets to source control, APK resources, issue comments, CI output, audit reports or this README. Do not enable LIVE or remove a safety gate merely to make the UI appear ready.

## Repository map

- app/: Android UI, domain/data layers, services, Python module and tests.
- bridge/: FastAPI relay, pairing, managed-account, worker and command API.
- managed-worker/: Windows managed-worker package and diagnostics.
- mt5-ea/: MQL5 EA source, order journal, strategy scan and tests.
- scripts/: host, build, smoke, deployment-contract and readiness-audit scripts.
- docs/: architecture, security, provider and deployment guides.

## License

No license has been selected. All rights and licensing choices remain with the repository owner.

## Phone-to-MT5 remote controller

DestinedFX's Android workstation controls a separately provisioned MT5 terminal through the authenticated Bridge and EA on a supported host. The persistent Linux per-pairing runtime is the production target; the Windows owner-worker is a separate, limited path. The app supports broker-quote-bound manual market BUY/SELL through the Bridge and EA, as well as the existing managed start/stop and position/order management actions. It is not yet full MT5 Android feature parity: pending-order placement, full TP/SL editing (only tighten-only SL protection is available), broker-native chart/timeframe/indicator controls, Market Depth and the MT5 mailbox/news stream remain unimplemented or unverified. See [the MT5 remote-controller capability matrix](docs/mt5-phone-remote-controller-matrix.md).

Run the read-only Python source preflight with `python scripts/mt5_remote_controller_preflight.py`. After deploying services, add `--management-url` and `--bridge-url` to check management readiness, public-key/Bridge fingerprint parity, persistent-host/news configuration, terminal readiness and per-user isolation. It uses GET only and never reads broker credentials or submits trades.

## Branch status

Feature branch `feat/self-hosted-linux-host-runtime` is archived. `main` is the source of truth. DO NOT merge the feature branch. See [docs/BRANCH_STATUS.md](docs/BRANCH_STATUS.md).

Broker selector: Deriv, Exness, FBS, HFM only, plus Manual / Custom Server.
