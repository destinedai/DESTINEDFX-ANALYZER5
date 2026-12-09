# DestinedFX - Analyzer5 handoff

**DO NOT GO LIVE YET BECAUSE:** this branch still allows MT5 LIVE on EPHEMERAL, the slot worker crashes on start (fix not merged), forwarded self-check fails (no-token=404), host readiness is failing, and no broker login or EA heartbeat is proven.

- Repo: destinedai/DESTINEDFX-ANALYZER5
- Working branch: `fix/codespaces-metaeditor-terminal-root-fallback`
- Codespace: musical-fortnight (4-core / 16 GB). Owner has 1.5-2 hours per day to run commands.

## Owner rules
- Small PRs, one blocker each. No force-push, no new repo, no deleting work, no bypassing guards.
- No unproven PASS. Commit and push after each small step.
- Every commit message states: what was fixed, what was verified, what is UNVERIFIED, next step.
- Update this file after every push.

## PRs
| PR | What | Base | Status |
|----|------|------|--------|
| #42 | PR-01 persistent-host enforcement | main | Open, CI green on 29d589a. Not on the working branch. |
| #48 | PR-02 shared RAM/CPU/disk rules | working branch | Open, offline CI green. Merging changes start.sh, which triggers Keep-Alive. |
| #49 | PR-03a slot worker `host_lifecycle` import | working branch | Open. Owner log confirms the crash. Push-run failure was the race fixed by #50. |
| #50 | PR-03b shutdown race (exiting process read as "changed") | working branch | Open. |
| #51 | PR-03c retry forwarded Bridge probes (no-token=404) | #50 branch | Open, CI green. |
| #52 | PR-04a require WoW64 / `rundll32.exe` (from #42) | #50 branch | Open. Pin check red until #53. |
| #53 | CI Bridge dependencies for pin check (from #44) | #52 branch | Open, pin check green. |

Suggested merge order: #50, #49, #48, #51, #53 into #52, then #52. Retarget stacked PRs to the working branch after #50 merges. Nothing is merged yet, so the Codespace has none of these fixes. Merges here trigger workflows that touch the live Codespace.

Remaining: PR-03 full (readiness, controller, host agent, generation), PR-04 (MT5/Wine/provisioning), PR-05 (Management API/DB/security), PR-06 (risk, emergency stop), PR-07 (broker execution, reconciliation), PR-08 (supervisor, recovery), PR-09 (`live-readiness.py` gate).

## Last log proof (owner's Codespace, 2026-12-09)
`linux-slot-worker.log` line 5: `ModuleNotFoundError: No module named 'host_lifecycle'`
This proves the worker crashed. It does not by itself prove every cause of `MT5_TERMINAL_PROCESS NOT_RUNNING`.

## Correction to earlier notes
`EdDSA=0` in the self-check message means the key check PASSED. The failing value was `no-token=404`.

## Next step
Owner runs this read-only check and shares the output:
```bash
dpkg-query -W -f='${binary:Package} ${Version} ${Status}\n' 'wine*' | grep ' installed'; ls -l ~/.mt5/drive_c/windows/syswow64/rundll32.exe ~/.wine/drive_c/windows/syswow64/rundll32.exe
```
Why: the Codespace reports wine-9.0 but `.devcontainer/Dockerfile` pins wine-staging 11.21.
Do not run `wine-guard.sh --fix` before this: it purges WineHQ packages and recreates the prefix.

Still open in PR-03: host agent ready, controller verified, generation matching (not yet investigated).
Still open in PR-04: slot WINEPREFIX, MetaEditor/EA compile, credentials, broker identity, EA heartbeat.

## Urgent
- A tracked database under `data/` is in this public repo. Replace the credentials it was created with and remove it (owner approval needed) before any merge to main.
- `install-self-hosted.sh --check` stops here: `scripts/linux-host/host_lifecycle.py` is listed but absent. #42 fixes this on main.
