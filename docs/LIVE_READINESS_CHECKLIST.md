# LIVE Readiness Checklist

Status meanings: ✅ ready in source or CI; ⚠️ needs owner configuration or a manual test; ❌ blocked or not implemented.

## 1. Safety gates

| Item | Status | Evidence / action |
|---|---|---|
| DEMO is the default mode | ✅ | `MT5_MODE` defaults to `demo`; LIVE needs an explicit mode and live authorization. |
| LIVE is off by default | ✅ | `live_authorized_until` starts empty; `live_session_challenges` must be consumed by an explicit confirmation. |
| LIVE toggle cannot be flipped by a UI-only switch | ✅ | `ModeArmingPolicy` and the Bridge LIVE challenge require a fresh authenticated REAL account. |
| Close-all has a one-use confirmation token | ✅ | `/v1/app/close-all-confirmation`; token is hashed, bound to account/login/server, and expires. |
| STOP and EMERGENCY STOP verify broker closeout | ✅ | `stopManagedMt5AndConfirm` is used by both paths. |
| Stale broker quote blocks a market order | ✅ | Bridge rejects quotes older than `BROKER_QUOTE_MAX_AGE_MS`; app also checks 15 s freshness. |
| Daily-loss / risk-cap / news gates | ✅ | EA and Bridge reject a market order without fresh CLEAR news and clear risk controls. |
| Position/pending modification | ❌ | `MODIFY_POSITION` and `MODIFY_PENDING_ORDER` are not implemented. Only `TIGHTEN_POSITION_SL` exists. Do not expose a modify button as working. |
| Partial close | ❌ | No partial-close Bridge/EA action. Full close and close-all exist. |

## 2. Keys, secrets, and credentials

| Item | Status | Evidence / action |
|---|---|---|
| No broker password in the repository | ✅ | Secret scan passes; `.data/secrets` is not committed. |
| Fernet key and worker token are not regenerated on restart | ✅ | `start_bridge_lightning.sh` reuses non-empty key files. |
| MT5 login file is not committed | ✅ | `.data/secrets/mt5_login.ini` stays local. |
| Owner must supply the real DEMO login/server/password | ⚠️ | Put them in `.data/secrets/mt5_login.ini` (legacy DERIV) or `.data/secrets/<broker>-<mode>.ini`. Never send them in chat. |
| LIVE credentials | ❌ | Do not add LIVE credentials until the owner explicitly enables LIVE and completes a physical-device test. |

## 3. Host and Render discovery

| Item | Status | Evidence / action |
|---|---|---|
| Bridge health endpoint | ✅ | `GET /health` and `GET /health/ready` exist. |
| Render Support registration | ⚠️ | Needs `LIGHTNING_REGISTRATION_SECRET`; check `.data/logs/registrar.log` for `register_lightning 200`. |
| Public Lightning URL resolves by DNS | ⚠️ | Check `/health` `bridge_public_url` and `proof.sh`; a saved URL that does not resolve is rejected. |
| Durable execution storage | ✅ on Lightning local disk | `EXECUTION_STORAGE_DURABLE=true` for the local `.data` database; Render Free remains non-durable. |
| Render Free used for trading | ❌ | Render Free is discovery/health only; it is non-durable and must not execute trades. |

## 4. Broker / MT5 terminal

| Item | Status | Evidence / action |
|---|---|---|
| Exact broker brand and server | ⚠️ | Must match the login file and installed terminal. A Deriv server must never be used for FBS. |
| Account identity match | ✅ | Bridge checks login/server/mode against the fresh heartbeat. |
| MT5 terminal installed and running under Wine | ⚠️ | `./drive.sh` installs/starts it; `proof.sh` must show `mt5: running`. |
| MT5 login proven from terminal log | ⚠️ | `drive.sh` prints `MT5 LOGGED IN - ...` only when the terminal log confirms it. |
| Fresh quote and candle feed | ⚠️ | Check `/health` and `proof.sh`; no fake prices are shown. |
| Physical-phone test | ❌ | Not done in CI. Install the release APK on the owner phone and test DEMO login, Quotes, Charts, ticket, History. |

## 5. Android app

| Item | Status | Evidence / action |
|---|---|---|
| INTERNET permission | ✅ | `AndroidManifest.xml`. |
| POST_NOTIFICATIONS permission | ✅ | Declared; runtime permission is requested where needed. |
| Foreground service permission and type | ✅ | `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_SPECIAL_USE`. |
| Notification channels | ✅ | Trades, terminal, account, errors, risk. |
| Notification polling | ✅ source / ⚠️ runtime | Polls authenticated Bridge history; needs notification permission and a paired profile. Delivery is not proven on a physical phone. |
| Quotes / Charts / Trade / History source | ⚠️ | Broker quote and broker candles are preferred when logged in; public feed is the fallback and is labelled. Verify on the phone. |
| Full MT5 parity | ❌ | Quotes, charts, ticket, positions and history are MT5-style but not a complete MT5 Android clone. Missing: pending-order ticket, modify SL/TP, partial close, DOM, mailbox, full news/journal/settings. |
| Clean English, no user-facing Codespaces wording | ✅ source | User-facing host text is generic; internal class names are not shown. |

## 6. Release gate

| Item | Status | Evidence / action |
|---|---|---|
| JVM unit tests | ✅ | Build APK workflow. |
| Emulator instrumentation | ✅ | 10 tests plus lifecycle evidence and 8 screenshots at 320/430 dp. |
| Python / Bridge / EA tests | ✅ | Build APK workflow. |
| Release APK signed | ✅ | Owner release keystore in CI; `apksigner verify` passes. |
| APK source/signer consistency | ✅ | Workflow job verifies metadata and signer. |
| Public GitHub Release | ✅ | Upload the APK and SHA-256 asset. |
| LIVE release | ❌ | Do not publish LIVE as ready. LIVE requires the explicit toggle, real login, and physical-phone acceptance. |

## Owner sign-off

- [ ] DEMO login tested on the owner phone.
- [ ] Quotes, Charts, Trade ticket and History tested on the owner phone.
- [ ] Notification permission and one real notification tested.
- [ ] Render registration shows `200`.
- [ ] Owner explicitly enables LIVE and confirms the real account/server.
