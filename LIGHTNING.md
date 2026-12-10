## Vault `FAILED_...` codes

| Code | Fix |
|---|---|
| `FAILED_AUTO_PAIR_ENCRYPTION_KEY_REQUIRED` | `chmod 600 .data/secrets/CREDENTIALS_FERNET_KEY`; run `./lightning_setup.sh` |
