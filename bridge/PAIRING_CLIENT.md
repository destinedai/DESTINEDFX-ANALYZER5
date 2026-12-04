# Automatic Bridge pairing

The Bridge initializes an encrypted auto-pairing vault at startup when durable storage and
`CREDENTIALS_FERNET_KEY` are available. The first authenticated Android startup requests
an owner/device/broker-profile pairing using the signed Management identity already stored
in Android Keystore-backed encrypted preferences. The Bridge creates the pairing once,
stores the app token and terminal-claim code encrypted in its database, and returns them
only over HTTPS to that authenticated owner session. Later starts reuse the same app token.
An expired, unclaimed terminal-claim code is renewed without rotating the app identity.
Revoked identities are never silently recreated.

There is no pairing-code entry screen and no pairing secret in GitHub, the APK, CI
fixtures, or process arguments. The app retains its returned credentials only in encrypted
Android storage. The signed Management session is the bootstrap trust anchor: a clean
installation without an existing authenticated Management session cannot silently claim
an owner identity, so the Bridge fails closed instead of exposing a public token-minting
endpoint.

Permanent state requires a genuinely persistent Bridge database (Render disk mounted at
`/data`, durable execution enabled) and the same server-side `CREDENTIALS_FERNET_KEY`
across restarts. Loss of either makes the service fail closed.
