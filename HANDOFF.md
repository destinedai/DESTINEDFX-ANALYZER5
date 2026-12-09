# DestinedFX - Analyzer5 handoff

**DO NOT GO LIVE YET BECAUSE:** this branch still allows MT5 LIVE on EPHEMERAL, the slot worker crashes on start (fix not merged), EdDSA=0, host readiness is failing, and no broker login or EA heartbeat is proven.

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
| #49 | PR-03a slot worker `host_lifecycle` import | working branch | Open. PR run green, push run failed in a shutdown check (under investigation). |

Remaining: PR-03 full (readiness, controller, host agent, generation), PR-04 (MT5/Wine/provisioning), PR-05 (Management API/DB/security), PR-06 (risk, emergency stop), PR-07 (broker execution, reconciliation), PR-08 (supervisor, recovery), PR-09 (`live-readiness.py` gate).

## Last log proof (owner's Codespace, 2026-12-09)
`linux-slot-worker.log` line 5: `ModuleNotFoundError: No module named 'host_lifecycle'`
This proves the worker crashed. It does not by itself prove every cause of `MT5_TERMINAL_PROCESS NOT_RUNNING`.

## Urgent
- A tracked database under `data/` is in this public repo. Replace the credentials it was created with and remove it (owner approval needed) before any merge to main.
- `install-self-hosted.sh --check` stops here: `scripts/linux-host/host_lifecycle.py` is listed but absent. #42 fixes this on main.
