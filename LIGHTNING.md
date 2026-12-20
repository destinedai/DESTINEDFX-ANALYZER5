# Run DESTINEDFX on Lightning AI Studio

For `/teamspace/studios/this_studio/DESTINEDFX-ANALYZER5`. Codespaces still works.

## Quick start

```bash
cd /teamspace/studios/this_studio/DESTINEDFX-ANALYZER5
git fetch origin lightning-drive
git checkout lightning-drive
./drive.sh
```

`./drive.sh` is the only command. It sets up Python and keys, starts the Bridge
(8000), VNC (5901), noVNC (6080), Wine + MT5, auto-pairing, auto-wake and
keepalive, finds the public URL, and adds a start hook to `~/.bashrc` and
`~/.studiorc`. Then it prints one line:

```
READY - Open this link: <public URL printed by drive.sh>/vnc/vnc.html?autoconnect=1&resize=scale
```

If the public host does not resolve by DNS, `drive.sh` prints `PUBLIC URL INVALID` instead of a READY link.

`./drive.sh stop` stops everything. `./drive.sh status` shows the state.

## Python: no venv

A Lightning studio allows one conda environment and blocks
`python -m venv`. The scripts never need a venv:

- `lightning_setup.sh` uses the conda python (`$CONDA_PREFIX/bin/python`), then
  the system python, then an old `.venv-bridge` on a local box.
- It saves the choice in `.data/python_bin`. All other scripts use that file.
- A refused venv is a note, not an error. Setup continues.

Switches: `SKIP_VENV=1`, `USE_CONDA=1`, `FORCE_SETUP=1`,
`PYTHON_BIN=/path/python`. Example: `SKIP_VENV=1 ./drive.sh`.

## Automatic pairing

The Bridge creates the pairing token itself. You do not copy a token by hand.
The token lives 24 hours, and it is saved encrypted in
`.data/pairing/pairing.json` (mode 600).

- `GET /v1/pairing/auto` gives the owner app a token.
- `POST /v1/pairing/rotate` rotates now (needs the current token as Bearer).
- The endpoint is **off** when `BRIDGE_PUBLIC_EXPOSURE=true` and answers
  `403 AUTO_PAIRING_PUBLIC_MODE_BLOCKED`. A studio host is a private box, so it
  is on there.

## Auto-wake

| Script | What it does |
|---|---|
| `scripts/lightning/autowake.sh` | Every 60 s: ping `/health`, restart the Bridge after 3 fails, restart VNC and MT5 if they were running |
| `scripts/lightning/keepalive.sh` | Every 60 s: one real HTTP request, so the studio stays busy |
| `./status_lightning.sh` | Show state. If the Bridge is dead, restart it first |
| `./stop_all_lightning.sh` | Stop Bridge, auto-wake, VNC, noVNC, MT5 |
| `./on_studio_start.sh` | Run once after a studio start; starts everything in the background |

`AUTO_WAKE=true` (default) removes the 12 hour guard and sets the idle sleep to
0. `AUTO_WAKE=false` keeps the old limit; `HOST_MAX_LIFETIME_SECONDS` raises it
(max 43200).

Logs: `.data/logs/` (`bridge.log`, `vnc.log`, `mt5.log`, `autowake.log`,
`keepalive.log`). PIDs: `.data/run/*.pid`.

Lightning stops a studio that nobody uses and releases the machine. No script
inside it can wake it then. Keep the studio running from the Lightning panel.

## Public URL

The public URL is built from env only. No host is ever guessed.

Order:

1. `BRIDGE_PUBLIC_URL` or `LIGHTNING_PUBLIC_URL` (set by hand).
2. `VSCODE_PROXY_URI` with `{{port}}` replaced by `8000`.
3. `LIGHTNING_CLOUDSPACE_HOST` with the `8000-` prefix (`studios.litng.ai`, not `cloudspaces`).

The URL is used only when its host resolves by DNS (`nslookup` / `getent hosts`).
A saved URL that does not resolve is dropped. The public origin is saved in
`.data/bridge_public_url.txt` (mode 600) and `/health` reports it as
`bridge_public_url`. A restart reuses it. To pin it:

```bash
export BRIDGE_PUBLIC_URL="https://8000-<your-studio-id>.studios.litng.ai"
```

Version 8000 is the Bridge, 6080 is noVNC, 5901 is VNC. The desktop page is also served through port 8000: `/vnc/vnc.html`, so no Ports panel step is needed (see below).

## Android

Open **DestinedFX**. On first launch there is one screen: paste the READY
pairing link printed by `./drive.sh` (or tap the deep link on the phone).
The link is `destinedfx://pair?url=<https-url>&token=<token>&broker=DERIV&mode=DEMO&login=<login>&server=<server>`;
`./drive.sh` also prints the plain `HTTPS fallback: <https-url>` line.

The app verifies `GET /health` and `GET /mt5/status` with a hard 10-second
budget. It opens the Bot only when `connected=true` and `trade_allowed=true`,
and it shows the exact URL, HTTP status, and error when the check fails. The
Render wake loop and GitHub sign-in are not used on this path. After a
successful pair, reopening the app rechecks the saved Lightning token and goes
straight to the Bot.

Build the APK with `./gradlew assembleDebug`; it lands in
`app/build/outputs/apk/debug/app-debug.apk`.

## Health fields

| Field | Meaning |
|---|---|
| `pairing_vault` | `READY`, or `FAILED_<CODE>` |
| `auto_pairing` | `ENABLED` or `DISABLED` |
| `paired_app` | `true` when a host token exists |
| `pairing_expires_at` | token expiry |
| `bridge_public_url` | env-built public origin (host must resolve by DNS), or empty |
| `auto_wake` / `host_lifecycle_status` | auto-wake state |
| `mt5_status` / `wine_status` | Wine MT5 link and process |
| `GET /mt5/status` | Authenticated `login`, `server`, `connected`, `trade_allowed` for the paired account |
| `mt5_status.broker_login` | broker login set by env: `configured`/`server`/`missing` (never the password) |
| `vnc_status` | desktop proxy on this Bridge: `enabled`, `reachable`, `path` |

## Check by hand

```bash
curl -s http://localhost:8000/health
curl -s http://localhost:8000/v1/pairing/auto
./status_lightning.sh
```

## Vault `FAILED_...` codes

| Code | Fix |
|---|---|
| `FAILED_AUTO_PAIR_ENCRYPTION_KEY_REQUIRED` | `chmod 600 .data/secrets/CREDENTIALS_FERNET_KEY`; run `./lightning_setup.sh` |
| `FAILED_AUTO_PAIR_ENCRYPTION_KEY_INVALID` | delete the key file, run setup again (old vault is lost) |
| `FAILED_NON_DURABLE_STORAGE` | use `./start_bridge_lightning.sh` |
| `FAILED_AUTO_PAIR_VAULT_UNREADABLE` | restore the key, or delete `.data/bridge.sqlite3` |
| `DISABLED_BY_ENV` | remove `AUTO_PAIR_ON_BOOT=false` |
| `DISABLED_ROLE_SUPPORT` | remove `BRIDGE_ROLE=SUPPORT` |

Manual pairing: `python scripts/lightning/manual_pairing.py`.

## VNC and MT5

- Desktop (VNC), no Ports panel needed: Lightning exposes port 8000 only,
  so the old 6080 link returns 000 here. Use the Bridge link instead:
  `<public URL printed by drive.sh>/vnc/vnc.html?autoconnect=1&resize=scale`.
  The Bridge proxies the page and the websocket to the local noVNC on
  127.0.0.1:6080. The VNC password still protects the desktop. `/vnc/status`
  and `/health` (`vnc_status`) show whether it is reachable. `./drive.sh`
  step 8 checks locally (Bridge `/health` + `/vnc/status`) and by DNS only.
  It never curls its own public name from inside the studio, so it never
  prints `VNC NOT PUBLIC` from an inside-Studio curl.
- MT5 broker login, no VNC click: set `MT5_LOGIN`, `MT5_SERVER`,
  `MT5_PASSWORD` once, then run `./drive.sh`. `scripts/lightning/mt5_login.sh`
  writes the official MT5 config (mode 600, password never printed) and
  starts `terminal64.exe` with `/config:`. `/health` shows it under
  `mt5_status.broker_login`. Note: `mt5_status.configured` is about the
  local MT5 socket link, a different thing from the broker login.
- MT5 starts on the desktop with the host. If it is missing, run
  `DISPLAY=:1 ./scripts/lightning/start_mt5.sh`.
- If the MT5 installer asked for a click, finish it on the desktop, then run
  `./scripts/lightning/setup_wine_mt5.sh` again.
- Link the Bridge to Wine MT5 with `MT5_BRIDGE_HOST` and `MT5_BRIDGE_PORT`
  (or `MT5_BRIDGE_SOCKET`). `/health` shows `mt5_status.reachable`.
