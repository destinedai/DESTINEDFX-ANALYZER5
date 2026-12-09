# Addendum to HANDOFF.md: PR-04z tail-pinned adopt route (2026-12-09, agent)

This file is an addendum. HANDOFF.md is not rewritten, because this environment cannot push with git and the whole file is too large to send through the API tool.

## PR-04z: tail-pinned ADOPT route (owner-approved ~15:10 WAT)
- Why it exists: the owner proved on the real host that the pinned 112-byte tail is the ONLY defect. Stripped copies verify with MetaQuotes Ltd, originals untouched, exit 0. The exit-1 adopt route therefore has a real use. It is an EXPLICIT opt-in flag, not a weaker default guard.
- `record_completion` is UNCHANGED: it still accepts only `gui`/`headless` with exit status 0. Adoption is a SEPARATE record, `$STATE/installer-adopted.json`.
- New `scripts/linux-host/adopt-tail-pinned-install.sh` (dry run by default, `--apply` writes the record): needs the provenance file, the installer log, and a real nonzero `INFO: setup ended ... status N` line from the LAST run. Refuses exit 0. Needs terminal64.exe, MetaEditor64.exe and metatester64.exe, not symlinks, and runs strip_mt5_tail.py on a COPY of each. Writes the record only when all three stripped copies verify. Never touches the originals, never writes installer-verified.
- `installer_completion.py`: added `TAIL_LEN`, `TAIL_SHA256`, `ADOPT_MODE`, `ADOPT_FILES`, `_tail_pinned_hashes`, `_adoption_manifest`, `_adoption_checks`, `record_adoption`, `verify_adoption`, CLI `verify-adoption`. Verification re-runs the strip on a copy and re-checks the pinned tail hash for every file. It does not trust the record alone.
- `finalize-mt5-install.sh`: new `--adopt-tail-pin` flag; unknown arguments now exit 2. Order: a valid installer-completed.json wins; else the adopt flag runs the adopt script and `verify-adoption`; else it fails as before.
- The marker `$STATE/installer-verified` on the adopt route records `installer_completion=adopted-tail-pinned`, the REAL `installer_exit_code`, `tail_pin_sha256`, and `metatester=verified`. It never says the installer exited 0.
- Tests: new `scripts/test_adopt_tail_pinned_install.py`, 10 tests with a synthetic PE and a fake osslsigncode. In a clean worktree of the branch head: 36 passed, 1 skipped (the real osslsigncode round trip; not installed there). `bash -n` OK on both shell scripts.
- Commits on this branch: `8b525be` (adopt script), `c8dd574` (installer_completion.py), `e902404` (finalizer flag), `29c5f96` (tests).

## PR #56 and the main-branch restore
- PR #56 is a DRAFT, marked DO NOT MERGE until the readiness gate PASSes.
- `data/bridge.db`, `-shm`, `-wal` were removed from this branch at `c66c395`. The committed DB could hold broker credentials. Deleting the file does NOT remove it from history.
- ACCIDENT DISCLOSED: a mistyped branch name sent the one-byte content `x` to `scripts/linux-host/installer_completion.py` on `main` (`dcca80a`). It was restored in `1404a91`. The restored blob sha `809c0bb110a04be6541110c22effbf2a9edd1ab7` equals the blob from `cc1ebb7`, so `main` is byte-identical to before. No force-push was used.

## History purge and credential rotation (owner action, not done by the agent)
- Rotate EVERY broker login, password, server name and token that was inside `data/bridge.db` BEFORE the purge. Purging history does not un-leak a secret. Answer to the owner: YES, rotate first.
- Purge command:
`cd /workspaces/DESTINEDFX-ANALYZER5 && python3 -m pip install --user git-filter-repo && git pull --ff-only && git filter-repo --force --invert-paths --path data/bridge.db --path data/bridge.db-shm --path data/bridge.db-wal && git remote add origin https://github.com/destinedai/DESTINEDFX-ANALYZER5.git && git push --force --all && git push --force --tags`
- This rewrites every commit id. Every clone must be re-made. Branch protection and open PRs on old ids need attention.

## Readiness gate: NOT PASS
- Step 1 (finalizer) has a route that can pass on the owner's host, but it has not run there yet. Steps 2-4 (EA compile, broker login, heartbeat) need the owner's Wine host and have never run. Step 5 (PR-03 #49/#50/#51, #52/#53/#55, PR-05 to PR-09 merge/retarget) is not done. No go-live.
- The agent cannot run MT5, Wine, MetaEditor or a broker login. Broker credentials go into the MT5 window over the private VNC, never into chat.

## Next command for the owner
`cd /workspaces/DESTINEDFX-ANALYZER5 && git pull --ff-only && python3 -m pytest scripts/test_adopt_tail_pinned_install.py -q && bash scripts/linux-host/adopt-tail-pinned-install.sh && bash scripts/linux-host/finalize-mt5-install.sh --adopt-tail-pin`
- Expect: 10 passed (1 skipped without osslsigncode), adopt PASS on all three binaries, EA compile `0 errors`, then `PASS: installer acceptance marker created`.
- Check the marker: `cat ~/.local/share/destinedfx-codespaces/installer-verified` must show `installer_completion=adopted-tail-pinned` and a nonzero `installer_exit_code`.
- After that: EA attach by template/profile, WebRequest allowlist for http://127.0.0.1:8000, durable bridge DB (`/health/ready` 200), broker login in the MT5 window only, then heartbeat.
