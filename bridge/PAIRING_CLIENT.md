# DestinedFX Bridge pairing smoke client

`pairing_client.py` checks an existing pairing without creating another one.

It reads these environment variables:

| Variable | Required | Purpose |
|---|---:|---|
| `DESTINEDFX_BRIDGE_URL` | No | Bridge HTTPS origin. If omitted, the script uses `BRIDGE_BASE_URL` or Render's `RENDER_EXTERNAL_URL`. |
| `DESTINEDFX_PAIRING_CODE` | Yes | One-time code returned by `POST /v1/pairings`. |
| `DESTINEDFX_APP_TOKEN` | Yes | App bearer token returned by the same pairing response. |
| `DESTINEDFX_PAIRING_EXPIRES_AT` | Yes | Exact `expires_at` timestamp returned by the same response, including its timezone. |

Do not put real values in Git, `.env.example`, APK build variables, logs or issue comments. Set the credential and expiry variables as secret environment variables in Render only when you deliberately want to run this smoke client from the Bridge container. They are not needed by the Android Settings import; the Android app saves its own copy in Keystore-backed encrypted storage.

Run it from the Bridge container shell:

```sh
python pairing_client.py
```

The client first calls `POST /v1/app/pairing/verify` with the supplied code and app token, proving both values belong to the same pairing. It then calls `GET /v1/app/state` with the same app token. It deliberately does not call `POST /v1/pairings` because that endpoint creates a new pairing and requires a signed Management identity.

The Bridge's `expires_at` is the 10-minute expiry for the one-time terminal-claim code. The `app_token` is looked up independently and remains accepted by Bridge until the pairing is revoked. Therefore, an expired code can be reported alongside a successfully authenticated app token. A `401` from the authenticated state endpoint is reported as “Pairing expired or was revoked; re-pair”.

Output includes only the first four app-token characters followed by `...`; it never prints the full token, pairing code or raw Bridge state.
