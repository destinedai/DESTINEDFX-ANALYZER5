# Run DESTINEDFX on Lightning AI Studio

This page is for `/teamspace/studios/this_studio/DESTINEDFX-ANALYZER5`.
Codespaces still works. The scripts detect the host.

## Quick start

```bash
cd /teamspace/studios/this_studio/DESTINEDFX-ANALYZER5
git apply lightning-auto-pair-autowake.patch
./drive.sh
```

That is the only command. `./drive.sh` runs these steps:

1. Python environment, `.env`, keys
2. VNC, XFCE, noVNC packages
3. Wine and MT5, installed without a click
4. Bridge on port 8000, in the background
5. VNC on 5901, noVNC on 6080, MT5 on the desktop
6. Auto-pairing, auto-wake and keepalive
7. Public URL detection, saved to `.data/bridge_public_url.txt`
8. A start hook in `~/.bashrc` and `~/.studiorc`, so a studio restart resumes
   everything by itself

It returns to the prompt and prints one line:

```
READY — Open this link: https://6080-<studio-id>.cloudspaces.litng.ai/vnc.html?autoconnect=1&resize=scale · App: open DestinedFX, tap Bot, it auto-connects.
```

`./drive.sh stop` stops everything. `./drive.sh status` shows the state.

`./start_all_lightning.sh` still works and does the same steps without the
URL detection and the start hook.

## Automatic pairing

The Bridge creates the pairing token itself. You do not copy a token by hand.

- On boot it creates the token, or rotates it when `AUTO_PAIR_ROTATE_ON_BOOT`
  is on (default `true`).
- The token lives 24 hours (`AUTO_PAIR_TOKEN_TTL_SECONDS=86400`).
- The old token keeps working for 1 hour after a rotation
  (`AUTO_PAIR_ROTATE_GRACE_SECONDS=3600`).
- State is saved in `.data/pairing/pairing.json`, mode 600. The token inside is
  encrypted with the Fernet key.

Endpoints:

```
GET  /v1/pairing/auto      pairing token for the owner app
POST /v1/pairing/rotate    rotate now (needs the current token as Bearer)
```

`GET /v1/pairing/auto` answers:

```json
{"paired":true,"auto_pairing":"ENABLED","bridge_url":"https://...",
 "pairing_id":"...","pairing_token":"...","expires_at":"2026-12-11T13:00:56Z"}
```

The endpoint is **off** when `BRIDGE_PUBLIC_EXPOSURE=true`: it answers
`403 AUTO_PAIRING_PUBLIC_MODE_BLOCKED`. A public host must never hand a token to
an open GET. On a studio host it is on, because the studio is a private box.

## Auto-wake

| Script | What it does |
|---|---|
| `scripts/lightning/autowake.sh` | Every 60 s: ping `/health`, restart the Bridge after 3 fails, restart VNC and MT5 if they were running |
| `scripts/lightning/keepalive.sh` | Every 60 s: one real HTTP request, so the studio stays busy |
| `./status_lightning.sh` | Show state. If the Bridge is dead, restart it first |
| `./stop_all_lightning.sh` | Stop Bridge, auto-wake, VNC, noVNC, MT5 |
| `./on_studio_start.sh` | Run once after a studio start; starts everything in the background |

`AUTO_WAKE=true` (default in `start_bridge_lightning.sh`) disables the 12 hour
guard and sets the idle sleep to 0:

```json
"auto_wake": true, "host_lifecycle_status": "AUTO_WAKE", "auto_sleep_idle_seconds": 0
```

To keep the old 12 hour limit, start with `AUTO_WAKE=false`. To keep the guard
but raise the limit, set `HOST_MAX_LIFETIME_SECONDS` (max 43200).

Logs: `.data/logs/bridge.log`, `vnc.log`, `mt5.log`, `autowake.log`,
`keepalive.log`. PIDs: `.data/run/*.pid`.

### Wake after a studio start

Add this line to `~/.bashrc`, or paste it in the studio start hook when the
studio offers one:

```bash
[ -x /teamspace/studios/this_studio/DESTINEDFX-ANALYZER5/on_studio_start.sh ] && \
  /teamspace/studios/this_studio/DESTINEDFX-ANALYZER5/on_studio_start.sh
```

`on_studio_start.sh` returns at once, so a shell start does not block.

Lightning stops a studio that nobody uses and its machine is released. No
script inside it can wake it then. Keep the studio running from the Lightning
panel, and the auto-wake script keeps it active while it runs.

## Stable public URL

`start_all_lightning.sh` saves the public origin to
`.data/bridge_public_url.txt` (mode 600) and `/health` reports it as
`bridge_public_url`. A restart reuses the saved value.

```bash
export BRIDGE_PUBLIC_URL="https://8000-<studio-id>.cloudspaces.litng.ai"
```

`scripts/lightning/register_public_url.py` tries to send this URL to the Render
Support relay. Two limits are real and not hidden:

- Render Support accepts only a GitHub Codespaces forwarded URL.
- Android checks that the discovered host is a Codespaces host.

So the Render discovery path does not carry a Lightning URL today. The URL is
still saved locally and printed, and the app keeps the URL you saved once.

## Ports

| Port | Use |
|---|---|
| 8000 | Bridge API and `/health` |
| 6080 | noVNC desktop page |
| 5901 | VNC client |

Public URL format:

```
https://8000-<studio-id>.cloudspaces.litng.ai
https://6080-<studio-id>.cloudspaces.litng.ai/vnc.html?autoconnect=1&resize=scale
```

## Android

1. Open **Bot**. The app checks the saved Lightning URL, calls `/health`, then
   calls `GET /v1/pairing/auto` and saves the token. No tap is needed after the
   first connection.
2. If no URL is saved yet, tap **CONNECT** once. The app tries the saved URL,
   then the discovery relay, then pairs.
3. The screen shows `READY · Lightning Bridge /health passed`.

No token copy is needed. The app retries once if the Bridge rotated the token
while the app was offline. HTTPS is still required, and a real token is still
required for every request.

The first connection needs the Bridge URL on the phone one time, because a
Lightning host name is random and cannot be guessed. `./drive.sh` prints an app
link:

```
destinedfx://bridge?url=https://8000-<studio-id>.cloudspaces.litng.ai
```

Send that link to the phone and tap it once. The app checks the host, saves it,
and pairs. No typing. After that the app reconnects by itself, including after a
studio restart. The link is also saved in `.data/bridge_link.txt`.

### Build the APK

```bash
cd /teamspace/studios/this_studio/DESTINEDFX-ANALYZER5
./gradlew assembleDebug
```

The APK is at:

```
app/build/outputs/apk/debug/app-debug.apk
```

Install it on the phone with `adb install -r app/build/outputs/apk/debug/app-debug.apk`,
or copy that file to the phone.

## Health fields

| Field | Meaning |
|---|---|
| `pairing_vault` | `READY`, or `FAILED_<CODE>` |
| `auto_pairing` | `ENABLED` or `DISABLED` |
| `paired_app` | `true` when a host token exists |
| `pairing_expires_at` | token expiry |
| `bridge_public_url` | saved public origin, or empty |
| `auto_wake` / `host_lifecycle_status` | auto-wake state |
| `mt5_status` / `wine_status` | Wine MT5 link and process |

## Check by hand

```bash
curl -s http://localhost:8000/health
curl -s http://localhost:8000/v1/pairing/auto
./status_lightning.sh
```

The first two must answer 200. `/health` must show
`"pairing_vault":"READY"` and `"auto_pairing":"ENABLED"`.

## Vault `FAILED_...` codes

| Code | Fix |
|---|---|
| `FAILED_AUTO_PAIR_ENCRYPTION_KEY_REQUIRED` | `chmod 600 .data/secrets/CREDENTIALS_FERNET_KEY`; run `./lightning_setup.sh` |
| `FAILED_AUTO_PAIR_ENCRYPTION_KEY_INVALID` | delete the key file, run setup again (old vault is lost) |
| `FAILED_NON_DURABLE_STORAGE` | use `./start_bridge_lightning.sh`, it sets `EXECUTION_STORAGE_DURABLE=true` |
| `FAILED_AUTO_PAIR_VAULT_UNREADABLE` | the key changed; restore the key, or delete `.data/bridge.sqlite3` |
| `DISABLED_BY_ENV` | remove `AUTO_PAIR_ON_BOOT=false` |
| `DISABLED_ROLE_SUPPORT` | remove `BRIDGE_ROLE=SUPPORT` |

Manual pairing still works in every case:

```bash
.venv-bridge/bin/python scripts/lightning/manual_pairing.py
```

## VNC and MT5

- noVNC page: open the 6080 URL, click Connect, use the password in
  `.data/secrets/vnc_password`.
- MT5 starts on the desktop with the host. If it is missing, run
  `DISPLAY=:1 ./scripts/lightning/start_mt5.sh`.
- If the MT5 installer asked for a click, finish it once on the desktop, then
  run `./scripts/lightning/setup_wine_mt5.sh` again.
- Link the Bridge to Wine MT5 with `MT5_BRIDGE_HOST` and `MT5_BRIDGE_PORT`
  (or `MT5_BRIDGE_SOCKET`). `/health` shows `mt5_status.reachable`.
