# Real notifications (Bridge)

The Bridge sends notifications from committed database events. It never reports
a delivery that did not happen. Each attempt is stored with the channel, status,
attempt count and provider response.

## Events

| Event | Trigger |
| --- | --- |
| `pairing.created` | a new permanent auto-pairing is stored |
| `account.enrolled` | managed account + PROVISION job committed |
| `worker.ready` | worker job moves to READY |
| `job.failed` | worker job moves to FAILED (with safe error code) |
| `terminal.claimed` | terminal claim consumed the pairing code |
| `terminal.connected` | first fresh heartbeat after a stale/missing period |
| `terminal.disconnected` | heartbeat reports `terminal_connected=false` |
| `terminal.heartbeat_stale` | watchdog: no fresh heartbeat for 15 s on a READY job |
| `trade.opened` | new trade-ledger OPEN event |
| `trade.closed` | trade-ledger CLOSED event, with real P&L from the deals |
| `pairing.revoked` | app revocation queued |
| `live.authorized` | LIVE confirmation consumed |
| `risk.daily_loss_breach` | LIVE heartbeat fails the daily-loss / risk-cap check |

Payloads never include a password, pairing code, app token, terminal token,
worker token, signature or key. Sensitive keys are dropped before storage.

## Channels

Set the variables on the Bridge host (Codespaces Main or any durable Main).

### WhatsApp Cloud API (Meta)

1. Create a Meta app, add the WhatsApp product, and get a permanent token.
2. Add a recipient number to the test list, or use an approved sender.
3. Set:
   - `WHATSAPP_TOKEN` - permanent access token (use `WHATSAPP_TOKEN_FILE` to read it from a file)
   - `WHATSAPP_PHONE_NUMBER_ID` - the sender phone-number id
   - `WHATSAPP_TO` - your number in E.164 form, for example `447700900123`

### Any HTTPS webhook (Slack, Zapier, n8n, your own relay)

- `NOTIFY_WEBHOOK_URL` - must be `https://` in production
- `NOTIFY_WEBHOOK_TOKEN` - optional bearer token

Body: `{"text": "...", "event": "...", "payload": {...}}`

### Email (SMTP)

- `SMTP_HOST`, `SMTP_PORT` (default 587), `SMTP_FROM`, `SMTP_TO`
- `SMTP_USER`, `SMTP_PASSWORD` (use `SMTP_PASSWORD_FILE`)
- `SMTP_SSL=true` for port 465, or `SMTP_STARTTLS=false` to disable STARTTLS

## Verify

```
curl -s http://127.0.0.1:8000/v1/app/notifications \
  -H "Authorization: Bearer <app token from local file>"
```

`configuration.channels` lists the enabled channels. Add `?` none: history is
always filtered to the caller's pairing.

Send one real test message now (the response contains the provider status):

```
curl -s -X POST http://127.0.0.1:8000/v1/app/notifications/test \
  -H "Authorization: Bearer <app token from local file>"
```

If no channel is configured the route returns HTTP 503
`NOTIFICATIONS_NOT_CONFIGURED` with the missing channel names. It never fakes a
"sent" status.
