# DestinedFX - Analyzer5 handoff (updated 2026-12-09 ~07:55 WAT, PR-04v self-explaining GUI re-run)

**DO NOT GO LIVE YET BECAUSE:** the branch still allows LIVE on EPHEMERAL, MT5 is not running, readiness is failing, and no broker login or EA heartbeat is proven.

- Repo: destinedai/DESTINEDFX-ANALYZER5
- Branch: `fix/codespaces-metaeditor-terminal-root-fallback`
- Codespace: musical-fortnight (4-core / 16 GB). Owner has 1.5-2 hours per day.

## Owner rules
Small PRs, one blocker each. No force-push, no new repo, no deleting work, no bypassing guards, no unproven PASS.
Commit and push each small step. Commit message: Fixed / Verified / UNVERIFIED / Next. Update this file after pushes.

## PRs (all open, none merged: the Codespace has none of these fixes)
| PR | What | Base | CI |
|----|------|------|----|
| https://github.com/destinedai/DESTINEDFX-ANALYZER5/pull/42 | PR-01 persistent-host enforcement | main | green |
| https://github.com/destinedai/DESTINEDFX-ANALYZER5/pull/48 | PR-02 shared RAM/CPU/disk rules | working branch | green |
| https://github.com/destinedai/DESTINEDFX-ANALYZER5/pull/49 | PR-03a slot worker host_lifecycle import | working branch | PR run green; push run hit the race fixed by #50 |
| https://github.com/destinedai/DESTINEDFX-ANALYZER5/pull/50 | PR-03b shutdown race | working branch | green |
| https://github.com/destinedai/DESTINEDFX-ANALYZER5/pull/51 | PR-03c retry forwarded Bridge probes | #50 branch | green |
| https://github.com/destinedai/DESTINEDFX-ANALYZER5/pull/52 | PR-04a require WoW64 / rundll32.exe | #50 branch | pin check red until #53 |
| https://github.com/destinedai/DESTINEDFX-ANALYZER5/pull/53 | CI deps for installer pin check | #52 branch | pin check green |

Merge order: #50, #49, #48, #51, #53 into #52, then #52. Retarget stacked PRs after #50 merges.
Merges into the working branch can trigger workflows that touch the live Codespace.

## Proof from the owner's Codespace
- linux-slot-worker.log line 5: `ModuleNotFoundError: No module named 'host_lifecycle'`
- Installed: wine and wine64 9.0~repack-4build3; wine-staging, -amd64, -i386:i386 11.21~noble-1; winetricks. Ubuntu `wine32:i386` was not in the list.
- `~/.mt5/drive_c/windows/syswow64/rundll32.exe`: MISSING. `~/.wine/.../rundll32.exe`: exists (196521 bytes).

## Correction
`EdDSA=0` means PASS. The real failure was `no-token=404` (expected 401).

## Wine: leading hypothesis (NOT proven)
`~/.mt5` was probably created or run with Ubuntu Wine 9.0, which has no 32-bit support here, while the image pins staging 11.21.
`~/.mt5` is the installer prefix, not a per-slot prefix; it is not yet checked whether it exists at all or which `wine` binary start.sh, the installer and the slot worker resolve (`command -v wine`, `WINE_BIN`).
Next agent: check that first. Do not delete a prefix or run `wine-guard.sh --fix` (it purges WineHQ staging) without owner approval.

## Still UNVERIFIED
Host agent readiness, controller verification, generation matching, per-terminal Wine init, MetaEditor, EA compile, broker login, EA heartbeat, PR-04 (rest) to PR-09.

## Urgent
- data/bridge.db committed to public repo: DO NOT merge to main until credentials are replaced and the file is removed.
- `install-self-hosted.sh --check` stops on this branch (missing `scripts/linux-host/host_lifecycle.py`); #42 fixes it on main.

## PR-04c (pushed directly to this branch, owner instruction)
- ROOT CAUSE (code-proven, machine part owner-proven): .devcontainer/Dockerfile sets WINE_BIN=/opt/wine-staging/bin/wine and PATH, but the owner's shell has WINE_BIN empty and wine 9.0 first in PATH, so `start.sh` (`WINE_BIN="$(command -v wine)"`) and install-mt5.sh used Ubuntu wine 9.0 (no wine32:i386) -> `~/.mt5` got no syswow64/rundll32.exe.
- FIX: scripts/linux-host/wine-bin.sh `resolve_wine_bin` (WINE_BIN if executable -> /opt/wine-staging/bin/wine -> PATH wine; sibling tools from same dir). Used by start.sh (before wine-guard) and install-mt5.sh. Slot worker already reads WINE_BIN exported by start.sh.
- NOT done on purpose: `~/.mt5` is NOT deleted/repaired (owner approval needed). wine-guard.sh --fix NOT run.
- UNVERIFIED: that /opt/wine-staging/bin/wine exists on the Codespace; that a fresh prefix made with it contains syswow64/rundll32.exe (owner probe command below).
- CORRECTION: an earlier note said #52's text was wrong. On #52's branch `wine-guard.sh --fix` DOES install wine32:i386 (I had only read the working-branch copy). The real issue is that --fix also purges WineHQ staging. #52's message now says that and offers the explicit staging binary first (commit 353e069 on fix/pr04a-wow64-check).

## PR-04d: ~/.mt5 repair (owner approved the repair on 2026-12-09)
- OWNER PROOF: /opt/wine-staging/bin/wine = wine-11.21 (Staging); a fresh prefix made with it HAS syswow64/rundll32.exe (196521 bytes). Ubuntu wine 9.0 is the cause. (The "X connection to :99 broken" lines are just xvfb exiting.)
- Added scripts/linux-host/repair-mt5-prefix.sh: dry-run by default; `--apply` MOVES ~/.mt5 to ~/.mt5.wine9-backup-<UTC stamp> (never deletes), builds a fresh prefix with the explicit staging binary, verifies rundll32.exe, and moves the backup back on any failure. Refuses Wine 9.x and refuses while a process uses the prefix. No `rm` in the script.
- Verified locally only: 4 tests with a fake wine (dry-run no-op, apply+backup, rollback on 2 failure modes, wine-9 refused); negative control fails.
- NOT done: the script has NOT been run on the Codespace; MetaTrader is NOT reinstalled in the new prefix (the old install lives in the backup); install-mt5.sh must be rerun, then MetaEditor/EA compile, broker login, EA heartbeat. wine-guard --fix not run.

## PR-04e: first `--apply` FAILED safely (owner log, 2026-12-09 01:18 UTC)
- Owner output: backup made, `wine: could not load kernel32.dll, status c0000135`, `wineboot failed`, old prefix restored to ~/.mt5, failed attempt kept at ~/.mt5.new-failed-20261209T011841Z. Rollback proven on the real host; nothing lost.
- Probable cause (NOT proven): the script differed from the owner's successful probe (`WINEDEBUG=-all WINEPREFIX=$P xvfb-run -a /opt/wine-staging/bin/wine wineboot -u`) by adding WINEARCH=win64, pre-creating the prefix dir (chmod 700), and prepending the staging dir to PATH. Script now runs the exact probe command (caller PATH, no WINEARCH, no pre-made dir).
- Verified locally only (fake wine rejects WINEARCH / pre-made dir; negative controls fail). UNVERIFIED: real retry on the Codespace. If it fails again, paste the full output; do not guess further.
- Leftovers on the owner's disk: ~/.mt5.new-failed-20261209T011841Z (safe to inspect/delete by owner only) and ~/.mt5-probe (probe prefix).

## PR-04f: `--apply --force` (owner hit a kill loop, 2026-12-09)
- Owner log: killing services.exe (pid 27443, PPID 1) made the script BLOCK on the respawned pid 27451; Wine respawns it every time.
- Answer to "does the script start Wine?": in code order, nothing before the check sets WINEPREFIX to the prefix (only `wine --version` runs), so the script does not spawn it. NOT identified: what respawns services.exe (no `while true`/supervisor for ~/.mt5 found in the repo). Do not claim more.
- Fix: BLOCKED now says to re-run once with `--apply --force`. --force MOVES the prefix to the backup FIRST, then asks the old wineserver to exit via the backup path (`WINEPREFIX=<backup> wineserver -k`, every wineserver found), SIGTERM/SIGKILLs the user's leftover holders once, prints the wine process list, and does NOT re-check holders. If something recreates ~/.mt5 during the repair, it rolls back (old prefix restored) and says a supervisor is launching Wine on that path.
- Verified locally only (24 tests; fake wineserver; real `sleep` holder; negative control fails). UNVERIFIED: real run on the Codespace; stale-socket/kill behaviour of the real wineserver 9.0 vs 11.21.
- Needs approval already given for killing Wine processes of this prefix by the owner's message; nothing else is killed (own-uid processes naming this prefix only).

## PR-04g: repair PROVEN on the real host; reinstall wrapper added
- OWNER PROOF (2026-12-09 ~01:35 UTC): `repair-mt5-prefix.sh --apply --force` -> `PASS: ~/.mt5/drive_c/windows/syswow64/rundll32.exe (196521 bytes)`; old Wine-9 prefix kept at ~/.mt5.wine9-backup-20261209T013454Z. ~/.mt5 is now a staging-11.21 prefix. (Still there to inspect/delete by owner only: ~/.mt5.new-failed-20261209T011841Z, ~/.mt5-probe.)
- Added scripts/linux-host/reinstall-mt5.sh (4 steps: preflight -> install-mt5.sh --headless with the pinned hashes -> finalize-mt5-install.sh -> prove files on disk). Refuses Wine 9.x, refuses a prefix without rundll32.exe, no PASS unless terminal64.exe, MetaEditor, AnalyzerMarketFeedEA.mq5/.ex5 and the installer-verified marker exist.
- finalize-mt5-install.sh now resolves Wine explicitly (wine-bin.sh); before it used bare `wine`/`winepath` for BOTH EA compiles.
- What "compile both EAs" means in code: finalize compiles DestinedFXTraderEA.mq5 and AnalyzerMarketFeedEA.mq5 with MetaEditor and requires `0 errors` in each log. Only the Analyzer EA is installed into MQL5/Experts; the Trader EA .ex5 is a compile-verification artifact in a temp dir. HOW the Trader EA reaches terminals/slots is UNVERIFIED (not changed).
- Verified locally only: scripts/test_reinstall_mt5.py (stub install/finalize, 6 tests) + related suites = 45 passed; negative control fails.
- UNVERIFIED: real run (headless `/auto` setup on the new prefix, MetaEditor under staging 11.21, 0-error compile); terminal launch; broker login; EA heartbeat; `.devcontainer/postCreate.sh` still calls wine-guard/installer without the explicit binary (rebuild path, not fixed yet).
- If headless `/auto` fails: owner fallback is `bash deploy/codespaces/gui.sh` (wizard), then the installer finalizes itself.

## PR-04h: reinstall HUNG in `rundll32 setupapi InstallHinfSection ... wine.inf` (owner, 2026-12-09)
- Owner ps: pid 52708 `C:\windows\system32\rundll32.exe setupapi InstallHinfSection DefaultInstall 128 \\?\Z:\opt\wine-staging\share\wine\wine.inf`, state SL+, CPU 0:02; ~/.mt5 had only Common Files / Internet Explorer / Windows Media Player / Windows NT (01:34), no MT5. By the clocks (started 01:41 UTC, owner message ~02:09 UTC) it had hung ~28 min, not 1.5 h.
- This is the PREFIX update (installer's 2nd `wineboot -u`), not the MetaTrader download/setup.
- Likely cause (NOT proven): the repair's wine processes outlived their Xvfb (owner saw `X connection to :99 broken`); the installer's next `wineboot -u` under a NEW xvfb-run talked to that leftover wineserver whose display was gone. Checked in code: no WINEARCH, WINEDLLOVERRIDES is set empty (= unset), each step has xvfb-run -> env settings are not evidently the cause.
- Fix: wine-bin.sh `wine_step` (hard `timeout`, default 600 s; setup 1800 s via DESTINEDFX_MT5_SETUP_TIMEOUT; on timeout prints the wine process list, stops ONLY that prefix with its own `wineserver -k`, returns 124), `wine_settle` (wait for the prefix's wineserver to exit after each step), `wine_stop_prefix`. Used for wineboot/winecfg/setup in install-mt5.sh and wineboot in repair-mt5-prefix.sh (same proven command, now bounded). reinstall-mt5.sh preflight refuses if a terminal64/metaeditor PROCESS (by name, own uid) is running, otherwise clears the prefix's stale wineserver first.
- Possible merge conflict: PR #52 also edits install-mt5.sh near these lines; keep BOTH (its require_wow64_prefix and these wine_step calls).
- Verified locally only: 61 tests incl. a hung wineboot (fails in ~1 s with a 1 s timeout, restores old prefix), timeout negative control fails. UNVERIFIED: real Codespace; whether a stale wineserver is really the cause; headless /auto setup on the new prefix; everything after (MetaEditor compile, launch, broker login, heartbeat).
- The half-initialised prefix is moved to ~/.mt5.wine9-backup-<stamp> (name is cosmetic; it is NOT a Wine 9 prefix).

## PR-04i: owner result after PR-04h (reported 2026-12-09, relayed in chat; log not seen)
- Timeout works, reinstall still FAILS every time: `FAIL: wineboot -u hung or failed (prefix /home/vscode/.mt5). Nothing finalized.` (600 s). wineboot -u / `rundll32 setupapi InstallHinfSection DefaultInstall wine.inf` hangs, CPU 0:02, state SL+.
- Still running after the failure: wineserver, services.exe, winedevice.exe x2 (which prefix they belong to is not yet checked).
- So the PR-04h "stale wineserver" hypothesis is NOT confirmed and a timeout alone is not a fix. Root cause OPEN.
- DO NOT GO LIVE: no MT5 installed, no EA compile, no terminal launch, no broker login, no EA heartbeat, live-readiness gate never run, data/bridge.db still in the public repo.

## PR-04j: stop forcing wine.inf; add debug script
- Changed install-mt5.sh: `wineboot --init` when syswow64/rundll32.exe exists (else `-u`); wineboot/winecfg run with `WINEDLLOVERRIDES=mscoree,mshtml=` (vendor setup env unchanged).
- Added scripts/linux-host/debug-wineboot.sh: A/B `wineboot -u`, 60 s each, on COPIES of the prefix; records windows/processes at 50 s.
- Root cause NOT proven. Suspect: Mono/Gecko popup under Xvfb. It did NOT reproduce on Ubuntu Wine 9.0 (WineHQ staging is unreachable from the agent sandbox). Proven there only: `-u` re-runs the update (9 s), `--init` on a current prefix returns in 1 s.
- Run repair first: the killed runs may have left ~/.mt5 half-updated, and --init might then skip the update.
- If a conflict with #52 appears in install-mt5.sh, keep its require_wow64_prefix and these lines.
- Merging: unchanged, still DO NOT GO LIVE.

## PR-04k: headless setup exit 1; one persistent Xvfb + setup log (owner result 2026-12-09 ~05:50 WAT)
- Owner: `--init`/Mono-Gecko fix WORKED (wineboot passes). NEW: `MetaQuotes headless setup exited with status 1`. Screenshot was not visible to the agent.
- "X connection to :99 broken" x4 = xvfb-run shutting its own server after each finished command (normal, the same lines the owner saw earlier). "no Wine version is established as compatible" = a static notice in check-wine-mt5-compat.sh, not a check; reworded to NOTE. Neither is the cause of exit 1. Xvfb crash is NOT proven.
- Setup exit 1 cause: UNKNOWN. Before this change the setup ran with WINEDEBUG=-all and no log, so there was nothing to read.
- Fix: wine-bin.sh xvfb_start/xvfb_ensure/xvfb_stop: ONE Xvfb for the whole install (own display, log in /tmp/destinedfx-xvfb.*.log), checked before every step, restarted once, step NOT run if it cannot start. Setup now logs to ~/.local/share/destinedfx-codespaces/mt5-setup-<stamp>.log (WINEDEBUG=err+all) and on failure prints Xvfb status, both log tails and the MT5 dir listing.
- Verified here: Xvfb helper start / kill / detect / restart works. Not verified: real setup (Wine 11.21 unreachable from the agent).
- Wine version verified for the current MT5 build: NONE. Only proven: staging 11.21 builds a prefix with syswow64 (owner). The pinned setup.exe hash is from 2026-11-09 and MetaQuotes does not publish old setup versions, so a "version that works with 11.21" cannot be pinned; the pin is an integrity check only.
- 3 pre-existing test failures unchanged (same on base).

## PR-04l: setup still exit 1, no MetaTrader 5 folder (owner 2026-12-09 ~06:00 WAT)
- Owner setup log tail holds ONLY: `err:ntoskrnl:ZwLoadDriver ... winebth c00000e5`, `err:wgl:egl_init Failed to load libEGL.so.1`, `err:sync:RtlLeaveCriticalSection section ... not acquired`. No install file was ever written.
- libEGL.so.1 = Ubuntu 24.04 package `libegl1` (+ libgl1-mesa-dri). Added to .devcontainer/Dockerfile (needs image rebuild) and a WARN with the apt command in install-mt5.sh. Whether it is the cause: NOT proven (the wgl error is usually non-fatal).
- winebth = Wine's Bluetooth driver failing to load; normally harmless and NOT proven as the cause. NOT disabled: the vendor setup is deliberately run with WINEDLLOVERRIDES empty.
- Display :90 is intentional: xvfb_start picks its own free display from :90 so it cannot clash with the :99 the devcontainer/VNC uses. Not a bug.
- Why setup exits 1: still UNKNOWN. The `RtlLeaveCriticalSection` error hints at a crash/odd exit inside setup. New knob: `DESTINEDFX_SETUP_WINEDEBUG` (default err+all,fixme-all) to get exception detail.
- Verified: bash -n only. Wine 11.21 not reachable from the agent.

## PR-04m: the one access violation in the setup log (owner grep, 2026-12-09 ~06:05 WAT)
- Only fault: `handle_syscall_fault ... returning to user mode ip=00006ffffda83cc4 ret=c0000005`. NOT proven to be a crash or the cause of exit 1.
- Facts from the line itself: (1) `handle_syscall_fault` is Wine's ntdll catching a bad pointer INSIDE a syscall (rsi/rdi = copy pointers); it returns STATUS_ACCESS_VIOLATION to the caller, which a program may handle. Routine, not a crash. (2) 0x00006fff... is the range Wine maps its BUILTIN dlls into; mt5setup.exe loads low (0x140000000-style). So "in mt5setup.exe" is NOT supported by the address; module unknown until a +loaddll log is read.
- Wine 11.21 regression / downgrade to 9.0 / older mt5setup.exe / GPU override: NO evidence for any; none changed. mt5setup.exe older builds are not published.
- Added scripts/linux-host/wine-ip-module.py (address -> module from a +loaddll log; 2 tests, pass).
- Next run logs +loaddll,+seh,+winhttp: shows the module for the ip and whether the web installer's HTTPS download from inside Wine (separate from the shell curl that works) fails.

## PR-04n: faults are in win32u/unix side, returns land in mt5setup; cause still unknown (owner 2026-12-09 ~06:08 WAT)
- Owner module finder: first fault ip 0x6ffffda83cc4 = C:\windows\system32\win32u.dll (builtin), offset 0x13cc4. Later faults: ip 0x7293f93... (a HOST-native address, i.e. Wine's unix side during a syscall) -> returning ip 0x140a0c6e6 and 0x1407095f0 (inside mt5setup.exe image, base 0x140000000), ret c0000005.
- Meaning (from the log lines): mt5setup.exe passed a bad pointer to win32u-type syscalls and got STATUS_ACCESS_VIOLATION back. Whether setup handles that and fails later, or the status is fatal: NOT proven. Not proven to be the cause of exit 1.
- winhttp lines: owner did not paste any, agent has not seen the log: UNKNOWN (not "none").
- A GUI-syscall fault under Xvfb hints at the window/GUI side (win32u) rather than the download, but this is a guess; the next log decides.
- Added scripts/linux-host/wine-setup-summary.py (faults by caller ip, network lines or explicit NONE, process lines, last 15 lines; 2 tests pass). install-mt5.sh failure path now lists files setup wrote under drive_c (Temp/logs) and tails any new *.log, in case setup keeps its own log.
- +relay backtrace of 0x140a0c6e6: not attempted. +relay on a whole setup run is huge; the summary and process lines come first. No unwinder/winedbg run done.

## PR-04o: setup makes no download; <5% disk (owner 2026-12-09 ~06:15 WAT, screenshots, 1461-line log)
- Summary: 2 faults c0000005 (returns to 140a1d96e, 140a1ed6e); network lines 15 = only wininet InternetOpenW (PRECONFIG, no proxy) + close/release; NO connect/request, NO winhttp, NO secur32/TLS. Last lines: dbghelp unloaded, RtlLeaveCriticalSection not acquired, X connection to :90 broken x2. Codespaces warns disk < 5% free.
- Fault IPs differ per run but all are in the same image (0x1400....). That is NOT ASLR of the image: they are different call sites in mt5setup.exe that receive the AV status. Not one fixed bug; not proven harmful.
- "Setup never downloaded, so it exited 1": consistent with the log, NOT proven as cause. Why setup opens and closes an Internet handle and stops: UNKNOWN. That /auto needs a GUI click: UNKNOWN (no MetaQuotes doc read for it; only the repo comment that /auto /path is the documented pair).
- Disk < 5%: plausible blocker (prefix + backups + debug copies), not proven. The agent cannot see the Codespace disk. ~/.mt5.wine9-backup-*, ~/.mt5.new-failed-*, ~/.mt5-probe, ~/wineboot-debug-* (two prefix copies per run of debug-wineboot.sh) are the likely users. NOTHING deleted: owner decides.
- Added check_free_space (wine-bin.sh): reinstall-mt5.sh now BLOCKS below 2048 MB free (DESTINEDFX_MIN_FREE_MB; rough allowance, not measured) and prints df + sizes of the leftovers; install-mt5.sh failure prints df. 2 tests pass.
- NOT done: offline installer / direct terminal64.exe download (no verified official URL; MetaQuotes pin is mt5setup.exe only). GUI wizard fallback exists: bash deploy/codespaces/gui.sh.

## PR-04p: disk block confirmed; cleanup is OWNER-run (owner 2026-12-09 ~06:18 WAT)
- Owner sizes: .mt5.new-failed-20261209T011841Z 898M; .mt5.wine9-backup-20261209T013454Z 1.5G; .wine 1.7G; .mt5-probe 1.8G; .mt5.wine9-backup-20261209T045022Z 1.8G; .mt5.wine9-backup-20261209T022015Z 1.9G; .local/share/destinedfx-codespaces 2.1G; .mt5 (current) 2.1G; .mt5-wine11-test 2.3G. reinstall-mt5.sh: FAIL not enough free disk.
- Agent did NOT confirm which backup to keep: it cannot see the Codespace. Per this file, 013454Z is the first repair's backup = the ORIGINAL prefix, and the old MT5 install lived in it (PR-04d/04g). The later ones (022015Z, 045022Z) are half-initialised prefixes from failed reinstalls (PR-04h: name cosmetic). Contents decide, not the timestamp.
- Added scripts/linux-host/disk-leftovers.sh: READ-ONLY. Per leftover: size, age, KEEP if it holds terminal64.exe / MQL5 / MT5 config / MetaQuotes user data, else prints a suggested `rm -rf` line (not run). Never lists ~/.mt5, ~/.wine, or ~/.local/share/destinedfx-codespaces for removal. Tested on a fake HOME (3 cases). Not run on the real Codespace.
- Not recommended: deleting ~/.wine (default prefix, 1.7G, use by anything else not checked) or the destinedfx-codespaces folder (holds the venv and the installer-verified markers; only mt5-setup-*.log inside is trimmable).
- ~/wineboot-debug-*: not in the owner's list, so not present or not shown.
- Free space target: reinstall needs >= 2048 MB (rough, not measured). Candidates total about 8 GB if none is KEEP.

## PR-04q: ~/.mt5-wine11-test already has terminal64.exe (owner disk-leftovers output, 2026-12-09 ~06:22 WAT)
- Owner output: free 1.2G (97% used). KEEP: .mt5-wine11-test (2.3G, terminal64.exe + MetaQuotes user data), .mt5.wine9-backup-20261209T013454Z (1.5G, same). No MT5 inside: .mt5.new-failed-20261209T011841Z 898M, .mt5-probe 1.8G, .mt5.wine9-backup-20261209T022015Z 1.9G, .mt5.wine9-backup-20261209T045022Z 1.8G (~6.4G). Owner deletes these 4 himself, one by one.
- ~/.mt5-wine11-test appears nowhere in this file: the agents did not know it. Whether its terminal works: UNVERIFIED (nobody started it). Who made it, with which Wine, and whether MT5 was installed by MetaQuotes setup: unknown until inspected.
- Why a reinstall instead of reuse: reinstall-mt5.sh/finalize-mt5-install.sh refuse "pre-existing terminal files" without a successful-setup completion record (installer-completed.json; finalize line 20). A copied prefix has no such record, so reuse would need that guard changed: NOT done, no bypass without owner decision.
- Added scripts/linux-host/inspect-mt5-prefix.sh: READ-ONLY, does not start Wine or the terminal (a saved broker login could connect), does not print config contents. Shows arch, Wine version string, syswow64, terminal/MetaEditor size+hash+signer, EAs present, config file NAMES. Tested on a fake prefix only.
- Do NOT launch a copied terminal that holds accounts.dat/common.ini: possible saved broker login. DO NOT GO LIVE.

## PR-04r: decision on ~/.mt5-wine11-test (owner inspector output, 2026-12-09 ~06:30 WAT; 7.4G free after the 4 deletions)
- Inspector: 013454Z and ~/.mt5-wine11-test hold the SAME terminal64.exe (131588328 bytes, same sha256 prefix, mtimes 2026-11-12 12:20 / 13:30), both with AnalyzerMarketFeedEA. wine11-test Wine version string came back BLANK (not determined). The owner did not paste syswow64/rundll32 or the signer lines for it: UNKNOWN.
- Reading: the same binary in a prefix made an hour later suggests wine11-test was derived from the old Wine-9 install, not a clean Wine 11 install. NOT proven. Nothing shows the terminal runs: nobody started it. A 2026-11-12 build may also be older than the current auto-updating build.
- DECISION (agent recommendation, owner decides): REINSTALL first, no guard change. Reasons: (1) the likely blocker (disk 97%) is now removed; the earlier setup failures ran at <5% free; (2) the guard exists so that "installed" means "a verified MetaQuotes setup exited 0 here" (installer_completion.py: only modes gui/headless, exit 0); reuse needs a NEW "adopted" mode, which weakens that proof; (3) the reuse source is unproven.
- Order if the reinstall fails again: (a) `bash deploy/codespaces/gui.sh` (same pinned installer through the noVNC wizard; it records completion itself); (b) only then a separate PR for an explicit adopt path.
- If adopt is ever built (NOT built): copy, never move, the source; require staging-11.21 prefix with syswow64/rundll32; osslsigncode signer MetaQuotes Ltd on terminal64.exe and MetaEditor; stash config/accounts.dat and common.ini login lines in the COPY by RENAMING them (never delete); never start the terminal before that; how MT5 reacts to a missing accounts.dat is UNVERIFIED here.
- Nothing changed in code. Do NOT launch the wine11-test terminal. DO NOT GO LIVE.

## PR-04s: headless setup STILL exit 1 with 7.4G free (owner 2026-12-09 ~06:35 WAT) -> gui.sh
- Owner: reinstall-mt5.sh FAIL again: `MetaQuotes headless setup exited with status 1`, Xvfb alive, disk free, same first fault ip=00006ffffda83cc4 (win32u.dll) ret=c0000005, no MetaTrader 5 folder. Summary: 1470 lines, 15 network lines (wininet only), 667 process lines. So disk and Xvfb are RULED OUT as the cause of headless exit 1. Cause still unknown.
- Fallback = deploy/codespaces/gui.sh (same pinned mt5setup.exe, wizard over noVNC, port 6080 private, noVNC password in ~/.local/share/destinedfx-codespaces/runtime/vnc.pass; the owner reads it, it is not pasted anywhere).
- Fixed gui.sh: a stray literal `\n` before a printf swallowed the INFO line; now prints the noVNC password-file location. GUI setup now logs with WINEDEBUG=err+all (was -all) so a wizard failure is diagnosable: installer log = runtime/installer-gui.log.
- The MetaQuotes wizard screens were NEVER seen by any agent: click guidance is general, UNVERIFIED. Install path must stay C:\Program Files\MetaTrader 5 (scripts check that path). Do not enter a broker login in the wizard or terminal. No terminal start is part of this step.
- If the wizard also fails or shows blank: owner screenshots + `tail -n 60 runtime/installer-gui.log`; the same win32u fault may then point to Wine 11.21 / Xvfb GUI, still unproven.

## PR-04t: gui.sh ran, noVNC connected but the screen is BLACK (owner screenshots, 2026-12-09 ~07:40 WAT)
- Owner state (screenshots): `gui.sh` returned; installer-gui.log tail = signer PASS, `wine-11.21 (Staging)`, `initializing Wine prefix at /home/vscode/.mt5`, `OWNER STEP: complete the MetaTrader setup wizard`. ps: Xvfb :99, x11vnc -display :99, websockify 127.0.0.1:6080, `mt5setup.exe` pid 65152 (387 s+), `winedevice.exe`. noVNC accepts the password, says Connected, shows the sidebar, but the framebuffer is black; no wizard draws.
- Image facts (read in .devcontainer/Dockerfile + vnc-up.sh): NO `x11-utils` (xwininfo), xdotool, wmctrl, ImageMagick and NO window manager. Xvfb is `Xvfb :99 -screen 0 1280x800x24 -nolisten tcp`; x11vnc has `-noxdamage -noxfixes -noxrecord -wait 5 -defer 5`. So the usual tools do not exist on the Codespace.
- Added `scripts/linux-host/x11-inspect.py` (read-only, only libX11 via ctypes, no packages): prints the window tree (id, size+pos, mapped/unmapped, name), counts non-black pixels of the whole root framebuffer (what VNC would send) and ends with a `VERDICT:` line: no windows / hidden / off-screen / mapped-but-black / X shows content. `--show <id>` maps + moves to 0,0 + raises ONE window (no kill, no input).
- Verified locally: `scripts/test_x11_inspect.py` 7 tests against a REAL Xvfb (empty display, painted window, mapped-black window, unmapped, off-screen, `--show` fixes both, unknown id, unreachable display) pass; negative control (`--show` without the move) fails.
- Decision tree (UNVERIFIED on the real host, nothing was run there by an agent):
  1. `VERDICT: X shows content` but noVNC black -> x11vnc/noVNC problem only: `DISPLAY=:99 bash deploy/codespaces/vnc-up.sh` (adopts Xvfb, restarts only x11vnc; the installer is not signalled). Reload the noVNC tab.
  2. `hidden/unmapped` or `OFF-SCREEN` -> `DISPLAY=:99 python3 -I scripts/linux-host/x11-inspect.py --show <id of the MetaTrader window>`.
  3. `X has NO windows` or `mapped but ALL BLACK` -> the wizard never painted: mt5setup is stuck. That matches the earlier headless failure (first access violation in win32u.dll, ret c0000005, cause never found). Stopping it means killing pid 65152 and that prefix's wineserver; say so to the owner first. Do not guess further: next evidence is `ps -o pid,etimes,time,stat,wchan:24,args -p 65152` (CPU time, state, wait channel) plus installer-gui.log.
- Wizard steps are the owner's general expectation and were never seen by an agent: accept license -> Next -> keep `C:\Program Files\MetaTrader 5` -> Install -> wait -> UNCHECK "Launch MetaTrader 5" -> Finish -> close/cancel any login dialog. NO broker login, no passwords in chat. `start.sh` only AFTER the installer runner prints the shared finalizer PASS.
- Note: the full-rewrite HANDOFF drafted by the previous agent turn was never pushed; this file (PR-04h..PR-04s from other turns) is the live one. The pending-commit story is above, not lost.

## PR-04u: x11-inspect result + installer pid gone (owner screenshots, 2026-12-09 ~09:08 WAT)
- Owner pulled 3741f1f OK. `x11-inspect.py`: DISPLAY=:99, root 0x21f 1280x800 depth 24, **19 windows, none named or visible-sized**, framebuffer **0 of 1024000 pixels non-black**, VERDICT = windows exist but none mapped. So the wizard never painted (not an x11vnc/noVNC fault: X itself is all black). The 19 windows are unnamed helper windows (Wine); `--show` had nothing to target.
- `ps -p 65152` printed the header only: mt5setup.exe (pid 65152) is GONE. NOT yet known whether it exited with a status, was killed, or the Codespace restarted (the log was only tailed before it ended).
- Added `scripts/linux-host/installer-status.sh` (read-only, kills nothing): looks only at the LAST run in runtime/installer-gui.log, lists runner/wine processes, outcome lines, the MetaTrader folder and the installer-verified marker, then ONE `VERDICT:` (finalizer PASS / wizard exited with failure status N / run FAILED / still running / runner gone with no outcome line). If it did not pass and nothing is running it appends wine-setup-summary.py facts for that run.
- Verified locally: scripts/test_installer_status.py 7 passed (incl. last-run-only logic, old success/failure not hiding a new run, a real running process); negative control (whole log instead of last run) fails.
- UNVERIFIED: the verdict on the real host (owner has not run it); WHY the wizard never painted (earlier headless run hit a win32u.dll c0000005 fault, cause unknown); wizard screens; finalizer PASS.
- FIXED in the follow-up commit: the first version matched process NAMES anywhere in the command line, so a shell line that merely mentioned `mt5setup` looked like a running installer (this made 2 tests fail once, in the agent sandbox, when the tool's own bash -c text contained that word). It now matches the PROGRAM (first token) only; regression tests keep the text in a live `bash -c` and fail on the old matching.
- Do NOT re-run gui.sh until the verdict is read; if the runner is gone gui.sh will retire the stale identity itself (`process_identity.py retire`).

## PR-04v: installer-status result; GUI runner vanished with no outcome (owner screenshots, 2026-12-09 ~09:17 WAT)
- Owner pulled 9a74a43. installer-status.sh: last run = **6 log lines** (Authenticode PASS, Wine 11.21 Staging, `initializing Wine prefix at /home/vscode/.mt5`, `OWNER STEP: complete the wizard`, the completion INFO). **0 syscall faults, 0 network lines, 0 process lines**, no `FAIL`/`PASS`. No MetaTrader 5 folder, marker `installer-verified` absent. VERDICT: runner GONE, no outcome line, did not finish.
- So the prefix init (wineboot --init + winecfg) PASSED in that run, `wine mt5setup.exe` started (pid 65152 seen running 387 s+ with winedevice.exe), the wizard never painted (x11-inspect: 0 non-black pixels, no mapped window), and the runner shell later vanished without writing anything. Not a win32u fault this time (0 faults logged). **Cause UNKNOWN.** Candidates NOT distinguished yet: SIGHUP/SIGTERM to the runner (e.g. terminal/session closed), SIGKILL/OOM, Codespace stop/restart. Note Xvfb :99 + 19 Wine helper windows were still alive at ~09:05 so a full container restart before then looks unlikely (not proven).
- Repo rule to keep: `test-codespaces.sh` line 69 forbids `pgrep|pkill|killall|kill -KILL|wineserver -k` in `deploy/codespaces/gui.sh`. Do NOT add prefix cleanup there; cleanup lives in repair-mt5-prefix.sh / reinstall-mt5.sh.
- Changed (so the NEXT run explains itself): `install-mt5.sh` GUI branch now runs setup in the background + `wait`, logs `INFO: setup started: pid N at <UTC> (WINEDEBUG=...)` and `INFO: setup ended: pid N status S at <UTC>`, and traps HUP/TERM/INT -> `SIGNAL: installer runner received SIGx ...` (exit 128+n; the setup process is NOT signalled). `installer-status.sh` adds `== host facts` (container pid-1 start vs last log write -> FACT line if the Codespace restarted in between, `free -m`) and a SIGNAL verdict.
- Verified locally: scripts/test_install_mt5_gui_launch.py (5, runs the REAL block cut from install-mt5.sh with a stub wine: clean exit, failing exit never records completion, SIGTERM -> 143, SIGHUP -> 129, setup pid left alive) + status/x11 suites; negative control (TERM trap removed) fails. SIGKILL / OOM / container stop cannot be trapped by design.
- UNVERIFIED: everything on the real host; why mt5setup draws nothing; whether `setsid -w` (owner command below) matters (it only removes the controlling terminal; a precaution, NOT a diagnosis).
- Whether to clean the prefix first: NOT proven necessary. The prefix init passed. gui.sh retires the stale installer identity itself (PID gone). If a stale wineserver for ~/.mt5 is suspected, the supported clean-up is `repair-mt5-prefix.sh --apply --force` (backs up + rebuilds, ~2 min); not required before this run.

## PR-04w: gui.sh refused "previously owned Xvfb PID changed" (owner, 2026-12-09 ~12:10 WAT)
- Cause (read in deploy/codespaces/vnc-up.sh): `runtime/xvfb.ownership` = `started` for an Xvfb PID that is gone, while a different Xvfb :99 is running and passed check-xvfb. The record is in THIS Codespace's `~/.local/share/destinedfx-codespaces/runtime`; "new account" is not proven and not needed to explain it.
- Fixed (PR #55, also pushed here): dead recorded PID -> WARN, adopt the verified live Xvfb as borrowed (stop.sh never kills adopted displays). Live-but-different PID still fails closed. 3 tests + negative control. Do NOT pkill Xvfb: test-codespaces.sh forbids it in gui.sh.
- UNVERIFIED: on the owner host. test-codespaces.sh here still hits the shutdown race fixed by unmerged #50 (same on base).

## Owner screenshot 2026-12-09 ~12:18 WAT: MT5 terminal PAINTED (owner-reported, not agent-verified)
- Title `114983654 - MetaQuotes-Demo - Netting - EURUSD,H1`; MT5 x64 build 6380 on Wine 11.21; 4 charts drawing; MCP on 127.0.0.1:22346. Journal: `'114983654': authorization on MetaQuotes-Demo failed (Invalid account)`.
- Owner logged into NO broker and placed NO trade. The failed login is the terminal's own default demo account; it is not an error to fix and no credentials may be entered by hand.
- Meaning: the GUI installer wizard worked this time. It does NOT prove: finalizer PASS, MetaEditor/EA compile (finalize-mt5-install.sh runs only after the wizard exits successfully, install-mt5.sh:323), saved launch proof, broker login, EA heartbeat.
- `scripts/linux-host/live-readiness.py` does not exist on any branch yet (PR-09). Do not ask the owner to run it.
- Read-only next step: `bash scripts/linux-host/installer-status.sh`. PASS verdict = finalizer + EA compile done. Anything else: owner sends the last 12 lines it prints.
- Then (separate PRs): host agent readiness / controller / generation (PR-03), start.sh against the installed terminal (PR-04), real broker identity + EA heartbeat only with owner-approved DEMO credentials (PR-04/07), PR-05..PR-09.

## installer-status result 2026-12-09 ~12:20 WAT: CONTRADICTS the painted-terminal screenshot (owner output)
- Verdict: runner GONE, no outcome line, container restarted after the last log write (05:37 UTC). Last run = 6 lines (Authenticode PASS, OWNER STEP). `~/.mt5/drive_c/Program Files/MetaTrader 5` does NOT exist; installer-verified marker absent. Memory 13 GiB available. No syscall faults, no network lines.
- Log was not written since 05:37 UTC: the ~12:10 gui.sh re-run failed in vnc-up.sh BEFORE the installer started, so no new installer run exists. The painted terminal did NOT come from a finished run of this installer.
- Running now: wineserver pid 1694 and services.exe pid 1701 (low PIDs = started after the container restart). Their WINEPREFIX is unknown.
- Hypotheses, NONE proven: (a) a terminal is running from another prefix (e.g. an older `~/.wine` install; rundll32 there is dated Nov 12) started outside gui.sh; (b) the screenshot was a stale browser tab. A terminal from an unpinned/unverified prefix proves nothing for this installer: finalizer, EA compile, marker all still missing.
- Do not run gui.sh again until the prefix of the running wine processes is known (a second wineserver on the same prefix would be reused).

## Prefix mystery solved (owner output 2026-12-09 ~12:31 WAT): the painted terminal is the OLD test install
- wineserver pid 1694 and terminal64.exe pid 1861 run on `WINEPREFIX=/home/vscode/.mt5-wine11-test`, command `Z:\home\vscode\mt5-wine11-runtime-test\terminal64.exe /portable`. No terminal64.exe in `~/.wine` or `~/.mt5`. Container up since 10:55 UTC. The screenshot was real, not stale.
- That is the Nov-12 terminal (same binary as the wine9 backup, see PR-04q/04r). It was started by `scripts/linux-host/resume-mt5-desktop.sh` (launches `terminal64.exe /portable` from `~/mt5-wine11-runtime-test` in that prefix with a fixed-version WebView2 via WEBVIEW2_BROWSER_EXECUTABLE_FOLDER, on :99). NOT by gui.sh, not by the pinned installer. Who ran it: unknown.
- Proven by the owner's screenshot (not agent-verified): a MetaTrader 5 build 6380 terminal RUNS on Wine 11.21 + Xvfb :99 with that WebView2 runtime, and paints charts. NOT proven: that it is the pinned, installer-verified terminal (it is not), EA compile, broker login, heartbeat. Its `114983654` MetaQuotes-Demo login fails with Invalid account: stale saved demo account in that user data; nobody typed credentials.
- Probable cause of the earlier gui.sh refusal (PR-04w): resume-mt5-desktop.sh starts its own Xvfb :99 and an UNAUTHENTICATED `x11vnc -nopw` on 5900 if none is listening. vnc-up.sh did not own that display. Unproven but fits.
- New lead, UNVERIFIED: the working test terminal needed a fixed WebView2 runtime; install-mt5.sh / gui.sh never set one, and the pinned mt5setup wizard painted nothing (0 non-black pixels). WebView2 may be why the wizard is blank. Check only if the next gui.sh run is blank again.
- No clash: Wine uses one wineserver per prefix, so gui.sh on `~/.mt5` does not touch `.mt5-wine11-test`. They share display :99, so the wizard window appears next to the running terminal. There is no supported stop for the test terminal (stop.sh does not track it): leave it; never pkill it. Do not log it in.
- Adopting the test prefix as the real terminal is a separate decision (PR-04r: later PR), not taken here.

## gui.sh WORKED; wizard running (owner output 2026-12-09 ~12:50 WAT)
- PR-04w confirmed on the real host: `WARN stale Xvfb ownership record PID 64776 gone, adopting live Xvfb PID 1118 as borrowed`; VNC password handshake PASS; private installer GUI started.
- x11-inspect: 852701 of 1024000 pixels non-black, VERDICT X shows content. installer-status: STILL RUNNING, mt5setup.exe pid 21971, setup started 11:47:37Z. `~/.mt5` MetaTrader folder not yet created, marker absent.
- So the earlier blank wizard did NOT need a WebView2 fix here (the lead in the previous section is dropped unless it goes blank again). Why it painted this time is unknown: UNVERIFIED.
- The owner's wizard screenshot was NOT visible to the agent: what the wizard shows is unverified. Click guidance is general: accept license -> Next -> keep `C:\Program Files\MetaTrader 5` -> Install -> wait -> UNCHECK "Launch MetaTrader 5" -> Finish. No broker login; skip any account/demo-account step. Never click in the old test terminal (also on :99).
- A wizard "Finish" starts the shared finalizer (install-mt5.sh:323: terminal/MetaEditor hash check, EA compile). PASS shows as `VERDICT: installer finished and the shared finalizer reported PASS`.

## Wizard finished with exit 1 (owner output 2026-12-09 ~12:58 WAT)
- Log: `setup started pid 21968 11:47:37Z`, `setup ended pid 21968 status 1 11:57:30Z`, `FAIL: MetaTrader GUI installer exited with status 1; no completion marker was written.` Folder `~/.mt5/drive_c/Program Files/MetaTrader 5` NOW exists (terminal64.exe 125 MB, MetaEditor64.exe 71 MB, MQL5, Bases, Config, logs...). marker installer-verified: absent. Wine log 1299 lines, no syscall faults, 0 network lines.
- Owner reported the VERDICT as "runner GONE, no outcome line" next to a FAIL line. Checked: installer-status.sh run on a synthetic log with exactly those lines prints `VERDICT: the wizard EXITED WITH FAILURE`, so the logic is right. The owner's "GONE" text was probably from an earlier run or paraphrase: UNVERIFIED which.
- Meaning of status 1: UNKNOWN. mt5setup.exe returned 1 after files were written. Not shown to be an owner mistake (unticked Launch, clicked Finish).
- WHY there is no safe manual finalizer: `installer_completion.py` accepts only exit_code 0 (lines 125, 170); `finalize-mt5-install.sh` refuses without that record ("pre-existing terminal files are not accepted"); `install-mt5.sh` records it only after exit 0. A re-run of gui.sh on this prefix is also blocked: `capture_installer_baseline` + `record_successful_installer_completion` reject an unchanged terminal binary. Writing the record by hand would forge evidence: do not.
- DECISION FOR THE OWNER (not taken): a new explicit "adopt" path that records the real exit code (1), requires MetaQuotes Authenticode on terminal64.exe and MetaEditor64.exe and a pinned-hash/version check, then runs the same EA compile in finalize. It changes a safety guard, so it needs the owner's approval and its own PR + tests. Alternative: delete `~/.mt5` MetaTrader folder and re-run gui.sh to try for exit 0 (costs another wizard run; owner approval needed to delete).

## Inspector result (owner output 2026-12-09 ~13:05 WAT): signatures NOT extractable; no decision taken yet
- `~/.mt5` prefix: win64, rundll32 present, wine version string blank. terminal64.exe 125286200 bytes sha256 41acf5992af678ca..., MetaEditor64.exe 71163424 bytes sha256 460dcbc05f1ad6f1..., both modified 11:57 (= when setup ended). For both, osslsigncode said `Unable to extract existing signature`. No AnalyzerMarketFeedEA (finalizer never ran). Log tail: only repeated `err:toolbar:ToolbarWindowProc unknown msg 0465`, no FAIL/crash line. Terminal never started.
- The owner's reply still contained the unfilled template `[TYPE HERE: I APPROVE ADOPT PATH / I CHOOSE REINSTALL]`. NO decision was made. Do not build the adopt path and do not delete anything until the owner answers in words.
- Cause of "Unable to extract existing signature" is UNKNOWN: (a) the files carry no Authenticode signature (then they are not proven MetaQuotes files), or (b) osslsigncode cannot read this signature format. Control experiment needed: same tool on the old Nov-12 terminal (installed by MetaQuotes) and via `scripts/linux-host/verify-mt5-signature.sh` (the helper the installer uses for setup.exe).
- CORRECTION to the adopt design above: the repo has integrity pins only for `mt5setup.exe` and `mt5linux.sh` (deploy/codespaces/installer-pins.env). There is NO pinned hash for terminal64.exe / MetaEditor64.exe (the terminal self-updates), so a "pinned-hash check" on them cannot be built. An adopt path would have to rest on the signature alone, which currently cannot be read. If the control shows terminal binaries are not Authenticode-readable, adopt has no proof at all and REINSTALL (or another provenance proof) is the only route that satisfies the guard.

## Signature control result (owner output 2026-12-09 ~13:27 WAT): new binaries report a corrupt certificate table (TRUNCATION INFERENCE WITHDRAWN, see next section)
- osslsigncode 2.8. Old Nov-12 terminal (`~/mt5-wine11-runtime-test/terminal64.exe`): PE checksum 0777E8B1, signature index 0 SHA256 readable (control works).
- NEW `~/.mt5` terminal64.exe: `Current PE checksum 0777E8B1` (identical to the old terminal) but `Calculated 0777B96A` -> `invalid PE checksum`, `Corrupted attribute certificate table` (size 0x23E8). NEW MetaEditor64.exe: current 043E7BF3 vs calculated 043E4CAC, same corruption message.
- Size evidence: new terminal64.exe = 125286200 bytes; the old signed one = 131588328 bytes (PR-04r), i.e. 6.3 MB shorter. Same header checksum as the old build + shorter file + cut certificate table => the file looks CUT OFF at the end. This is an INFERENCE, not proven. It fits setup exit status 1.
- Cause of the cut-off: UNKNOWN. Disk space is the first suspect (the owner's disk was at 97% earlier today); not checked.
- OWNER DECISION 13:27 WAT: "ADOPT, do not delete anything, do not forge the marker". The adopt path was approved on the condition that it requires a valid MetaQuotes signature. These two files FAIL that condition, so adopt would refuse them. Agent did NOT build it: a path that can only refuse today adds guard-weakening code for no gain. Build it only if the owner still wants it for a future exit-1-with-good-files case.
- Do NOT run EA compile / finalize on these files and do NOT write a completion record.
- Likely route: check disk, then re-run gui.sh over the same prefix WITHOUT deleting (baseline check accepts a changed terminal hash). Whether MetaQuotes setup will repair/overwrite an existing install: UNVERIFIED.

## Disk/size result (owner output 2026-12-09 ~13:35 WAT): the truncation inference was WRONG
- df: 32G, 23G used, 6.9G free (77%). No `no space / disk full / c000007f / enospc` lines in the installer log. Sizes: portable `~/mt5-wine11-runtime-test/terminal64.exe` 125286088, `MetaEditor64.exe` 71163312; NEW `~/.mt5` terminal64.exe 125286200 (+112), MetaEditor64.exe 71163424 (+112).
- The earlier "6.3 MB shorter" compared against 131588328 bytes from PR-04q/04r. That figure came from the OLD PREFIX copy (`~/.mt5-wine11-test` / wine9 backup), a different file from the portable copy that actually runs. Disk-full truncation does not fit. Retracted.
- Facts now: both new files are exactly +112 bytes vs the portable copies; header checksum equals the portable terminal (0777E8B1) but the calculated checksum differs; osslsigncode reports a corrupted attribute certificate table; the portable copy's signature is readable (only its first 6 output lines were seen, so whether it VERIFIES is unknown).
- Cause UNKNOWN. A same +112 on both files looks systematic (extra bytes after/inside the signature, or a different signing), not random damage. NOT proven. Guard unchanged: do not finalize, do not write a marker, no delete.
- Added read-only `scripts/linux-host/pe-compare.py` (PR-04x): size, header checksum, certificate-table end vs file end, first differing byte, differing-byte count.

## PE comparison result (owner output 2026-12-09 ~13:41 WAT)
- Reference portable terminal64.exe and MetaEditor64.exe (runtime-test copies): osslsigncode shows digest MATCH, signer MetaQuotes Ltd., Sectigo CA, Certum timestamp. The owner's loop used `head -40`, so the final "Signature verification" verdict line was NOT seen (exit 141 = SIGPIPE). Chain verdict still UNVERIFIED.
- New ~/.mt5 files: 1 differing byte (offset 292 = low byte of the certificate directory size) in the first 125286088 bytes; the certificate blob dwLength (9080 / 9072) is unchanged; the directory size is raised by 112 and the file ends 112 bytes later. The 112 appended bytes are byte-for-byte IDENTICAL in terminal64.exe and MetaEditor64.exe (hex starts 34ea1d75c0cc...). osslsigncode on the new terminal: invalid PE checksum, corrupted attribute certificate table, cannot extract signature.
- Not known: what the tail is, who appended it (installer, Wine, other), or whether it is harmless. NOT a known Wine/MetaQuotes stamp to my knowledge. Policy: the tail is a blocker; do not ignore it; pinning its SHA-256 is an owner decision, only after origin is known.
- Claim "fails only because of the tail" is a strong inference, not proven until a stripped COPY verifies.

## PROVEN (owner output 2026-12-09 ~13:43 WAT): the tail is the ONLY difference
- Copies of the new terminal64.exe / MetaEditor64.exe with the 112-byte tail removed and the directory size reset have sha256 EQUAL to the reference portable files (terminal b647454e..., MetaEditor 0f1f2386...). osslsigncode on all 4 (2 refs, 2 stripped): "Signature verification: ok / verified signatures: 1 / Succeeded".
- Originals in ~/.mt5 untouched; scratch copies in ~/pe-strip-test.
- Still unknown: WHO appended the tail. Decision rule unchanged: find the source before any pin; a pin (exact tail SHA-256) is an explicit owner decision. No finalizer, no marker, no delete, no gui.sh re-run.

## Tail scan (owner output 2026-12-09 ~13:48 WAT)
- Only 3 exe/dll files under ~/.mt5 MetaTrader 5 contain the 112-byte tail, all END with it: terminal64.exe (mtime 11:57:10), MetaEditor64.exe (11:57:09), metatester64.exe (11:57:08). Scan covered .exe/.dll only.
- Reading: written during the install, by the install step, to the 3 main MetaQuotes exes. Writer (MetaQuotes installer vs Wine) still UNPROVEN. The reference portable copies (same version, same digests) have NO tail, so it is not part of every copy of these files; they came from a different earlier route.
- metatester64.exe has no reference copy; not yet checked whether it verifies when stripped.
- Pin: still NOT done. Owner decision only, after origin is known.

## PR-04y: tail-pin tool (owner-approved 2026-12-09 ~14:15 WAT; agent wrote and pushed it)
- Owner instruction: strip EXACTLY 112 bytes from a COPY, copy must verify "Signature verification: ok", tail must match the pin, fail on anything else, no silent ignore, no finalizer, no marker, no delete.
- NOTE on the pin: the 224-hex string the owner sent is the 112 tail BYTES, not a SHA-256. SHA-256 of those bytes = e1411de98f47f6648bde3153940e6ff26a157c6f957ab247cad1598fffeddf2a (computed here; the pin checks BOTH this hash and the exact bytes). The agent has NOT seen the owner's real binaries, so a match against the real file is UNVERIFIED until the owner runs it.
- Added scripts/linux-host/strip_mt5_tail.py: refuses unless the last 112 bytes equal the pin AND the PE certificate directory ends at the file end AND the blob dwLength == directory size - 112. Writes input[:-112] with the directory size reduced by 112, verifies the copy with verify-mt5-signature.sh (osslsigncode ok + signer MetaQuotes Ltd.), removes the copy and exits 4 if that fails. Never overwrites, never the same file as the input, original opened read-only.
- Tests (scripts/test_strip_mt5_tail.py): 10 pass incl. a REAL osslsigncode round trip: a signed PE + the tail + directory size +112 reports "invalid PE checksum" (the owner's symptom), strip gives back the signed file byte-for-byte and it verifies.
- Does NOT run the finalizer, does NOT write installer-completed.json / installer-verified, does NOT delete anything. The finalizer is still blocked by the exit-1 guard (installer_completion.py accepts only exit 0): a stripped copy proves the binaries are genuine, it does not by itself change that guard.

## PR-04z: tail-pinned ADOPT route (owner-approved 2026-12-09 ~15:10 WAT; agent wrote and pushed it)
- Why now: the owner proved on their own host that the pinned 112-byte tail is the ONLY defect (stripped copies verify, originals untouched, exit 0). The exit-1 adopt route therefore has a real use. It is an EXPLICIT opt-in flag, not a weaker default guard.
- `record_completion` is UNCHANGED: it still accepts only `gui`/`headless` with exit status 0. Adoption is a SEPARATE record, `$STATE/installer-adopted.json` (next to installer-completed.json).
- New `scripts/linux-host/adopt-tail-pinned-install.sh` (dry-run by default, `--apply` writes the record): requires the provenance file, the installer log, and a real nonzero `INFO: setup ended ... status N` line from the LAST run. It refuses exit 0. It requires terminal64.exe, MetaEditor64.exe and metatester64.exe, non-symlink, and runs strip_mt5_tail.py on a COPY of each. Only if all three stripped copies verify with osslsigncode (MetaQuotes Ltd) does it write the record. It never touches the originals and never writes installer-verified.
- `installer_completion.py`: added `TAIL_LEN`, `TAIL_SHA256`, `ADOPT_MODE`, `ADOPT_FILES`, `_tail_pinned_hashes`, `_adoption_manifest`, `_adoption_checks`, `record_adoption`, `verify_adoption`, and CLI `verify-adoption --manifest --provenance --terminal --metaeditor --metatester`. Verification re-runs the strip on a copy and re-checks the pinned tail hash for every file; it does not trust the record alone.
- `finalize-mt5-install.sh`: new `--adopt-tail-pin` flag; unknown arguments now fail with exit 2. Route order: a valid installer-completed.json wins; else the adopt flag runs the adopt script (if `installer-adopted.json` is missing) and then `verify-adoption`; else it fails as before.
- Marker `$STATE/installer-verified` on the adopt route records `installer_completion=adopted-tail-pinned`, the REAL `installer_exit_code`, `tail_pin_sha256`, and `metatester=verified`. It never says the installer exited 0.
- Tests: new `scripts/test_adopt_tail_pinned_install.py`, 10 tests (synthetic PE + fake osslsigncode). Clean worktree of the branch head: 36 passed, 1 skipped (skip = real osslsigncode round trip, not installed in that sandbox). `bash -n` OK on both shell scripts.
- Commits on branch `fix/codespaces-metaeditor-terminal-root-fallback`: `8b525be` (adopt script), `c8dd574` (installer_completion.py), `e902404` (finalizer flag), `29c5f96` (tests). Pushed through the GitHub contents API (this sandbox has no git push credentials).

## PR #56 and the main-branch restore (2026-12-09)
- PR #56 is a DRAFT and marked DO NOT MERGE until the readiness gate PASSes.
- `data/bridge.db`, `-shm`, `-wal` were deleted from the branch at `c66c395`, because the committed DB could hold broker credentials. Deleting the file does NOT remove it from history.
- ACCIDENT DISCLOSED: a mistyped branch name sent the one-byte content `x` to `scripts/linux-host/installer_completion.py` on `main` (`dcca80a`). It was restored in `1404a91`; the restored blob sha `809c0bb110a04be6541110c22effbf2a9edd1ab7` equals the blob from `cc1ebb7`, so `main` is byte-identical to before. No force-push was used.

## History purge and credential rotation (owner action, not done by the agent)
- Required before this repo can be treated as public: rotate EVERY broker login, password, server name and token that was inside `data/bridge.db`. Purging history does not un-leak a secret. The agent's answer to the owner: YES, rotate first.
- Purge command (owner machine, after the rotation):
`cd /workspaces/DESTINEDFX-ANALYZER5 && python3 -m pip install --user git-filter-repo && git pull --ff-only && git filter-repo --force --invert-paths --path data/bridge.db --path data/bridge.db-shm --path data/bridge.db-wal && git remote add origin https://github.com/destinedai/DESTINEDFX-ANALYZER5.git && git push --force --all && git push --force --tags`
- This rewrites every commit id. Everyone with a clone must re-clone. Branch protection and open PRs on old ids need attention.

## Status of the goal (unchanged): readiness gate = NOT PASS
- Step 1 (finalizer) has a path that can now pass on the owner's host, but it has NOT run there yet. Steps 2-4 (EA compile, broker login, heartbeat) need the owner's Wine host and have never run. Step 5 (PR-03 #49/#50/#51, #52/#53/#55, PR-05 to PR-09 merge/retarget) is not done. No go-live.
- The agent cannot run MT5, Wine, MetaEditor or a broker login: this sandbox has none of them. Broker credentials must be entered in the MT5 window over the private VNC, never in chat.

## Next command for user
Full PR-04z check on the owner's host: unit tests, adopt dry run, then the adopt finalizer (dry run first, then apply):
`cd /workspaces/DESTINEDFX-ANALYZER5 && git pull --ff-only && python3 -m pytest scripts/test_adopt_tail_pinned_install.py -q && bash scripts/linux-host/adopt-tail-pinned-install.sh && bash scripts/linux-host/finalize-mt5-install.sh --adopt-tail-pin`
- Expect: 10 passed (1 skipped without osslsigncode), adopt PASS on all three binaries, EA compile `0 errors`, then `PASS: installer acceptance marker created`.
- Then check the marker: `cat ~/.local/share/destinedfx-codespaces/installer-verified` must show `installer_completion=adopted-tail-pinned` and a nonzero `installer_exit_code`.
- After that: EA attach (template/profile), WebRequest allowlist for http://127.0.0.1:8000, durable bridge DB (`/health/ready` 200), broker login in the MT5 window only, then heartbeat.

## PR-MT5B: one branded terminal per broker (FBS, EXNESS, HFM, DERIV)

**Root cause (same for all four):** the generic MetaQuotes terminal ships
`config/servers.dat` with only "Copyright MetaQuotes". MT5 connects only to
servers listed there, so `/login: /password: /server:` are ignored and the log
never shows an authorization line. Each broker needs its own branded terminal,
which carries that broker's server list.

**Official installers (verified 2026-12-12: HTTP 200, application/exe, >1 MB,
PE32+ x86-64, link taken from the broker's own Windows download button):**

| Broker | Installer | Size | Windows folder |
|--------|-----------|------|----------------|
| FBS | https://download.mql5.com/cdn/web/fbs.markets.inc/mt5/fbs5setup.exe | 5,740,392 | C:\Program Files\FBS MT5 |
| EXNESS | https://download.metatrader.com/cdn/web/exness.technologies.ltd/mt5/exness5setup.exe | 5,897,168 | C:\Program Files\Exness MT5 |
| HFM | https://download.terminal.free/cdn/web/12018/mt5/hfmarketsglobal5setup.exe | 7,062,264 | C:\Program Files\HFM MT5 |
| DERIV | https://download.mql5.com/cdn/web/deriv.com.limited/mt5/deriv5setup.exe | 5,273,504 | C:\Program Files\Deriv MT5 |

The old `C:\Program Files\MetaTrader 5` folder is never touched.

**Code:**
- `scripts/lightning/mt5_brokers.sh` — the only four accepted brands, their
  folders, installer URLs, server-label prefixes, and discovery of one login
  file per broker/account in `.data/secrets` (by `Broker=`/`Mode=`, or by
  brand and demo/live in the file name, or by the server name).
- `scripts/lightning/setup_broker_mt5.sh BROKER` — silent `/auto /path:` install
  into that broker's own folder, then proves `servers.dat` has the broker's
  servers. `setup_deriv_mt5.sh` is now a thin wrapper.
- `scripts/lightning/mt5_login.sh --broker X --mode DEMO|LIVE` — writes a
  mode-600 config in that broker's folder, starts that terminal with
  `/portable /config:`, refuses when the exact server is absent from
  `servers.dat`, and proves the login from that broker's own log:
  `MT5 LOGGED IN: <login> @ <server> [BROKER]`.
- `drivesh`/`drive.sh` — `--broker`, `--mode`, `--list-brokers`; installs the
  chosen broker terminal when missing, then prints the proof line.

**Verified here:** 10 tests (`scripts/test_mt5_brokers.py`) run the real login
script against a fake Wine prefix and a fake MT5 log for all four brokers:
per-broker folder and config, servers.dat guard (refuses an unknown server and
writes no config), refusal when the terminal is missing, unknown broker
rejected, only the four brands present, official URLs, installer guards, and
`--list-brokers`.

**NOT verified here:** real Deriv/FBS/Exness/HFM logins (no Wine, no MT5, no
broker network in this environment). Each login must be proven by one run on
the Studio; the script prints the exact broker answer when it fails.

**Do not:** add a fifth brand, add a generic-broker path, or edit servers.dat
by hand.

## PR-MT5C — bounded MT5 install: it cannot hang (2026-12-12)

The install stopped responding on the Studio. Every step now has a hard limit
and prints the exact reason when it stops. Nothing is guessed and nothing is
deleted except a broken broker folder that this same run made.

| Broker | Old hang cause found? | Fixed how? | Install time? |
|--------|----------------------|------------|---------------|
| FBS, EXNESS, HFM, DERIV (same shared code path) | Found by audit, not yet observed on the Studio: old MT5/wineserver holds the prefix lock; `DISPLAY=:1` dead; mixed Wine; <2 GB free; modal EULA/WebView2 dialog; 100 MB web download that looks frozen; one broken folder poisoning later runs | stop MT5/MetaEditor/wineserver (10 s, then kill hard) and clear stale Wine locks; check the display and start Xvfb on :1; use only the Wine that owns the prefix; need 2 GB free; `/auto /norestart` + Return key + 180 s limit; print download percent every 5 s with a 60 s stall check and one resumed retry; delete the broken folder and retry once, then print the log to paste back | **not measured here** (no Wine, no MT5, no X on this machine) |

**Code:**
- `scripts/lightning/setup_broker_mt5.sh BROKER [--force]` — rewritten. It stops
  old Wine/MT5 (`terminal64.exe`, `metaeditor64.exe`, wineserver, stale locks),
  checks `rundll32.exe` (64-bit part), needs 2 GB free, ensures a live X server,
  checks WebView2, downloads with a 120 s limit, a percent every 5 s and one
  resume retry, verifies HTTP 200 / `application/exe` / MZ / PE32+ / >1 MB,
  installs with `/auto /path: /norestart` under a 180 s limit and a 60 s stall
  check, proves `terminal64.exe` and the broker server in `servers.dat`, and
  deletes a broken folder and retries once. It always prints
  `Install <BROKER> took Xs` or the step where it stopped plus the log lines.
- `scripts/lightning/wine_prefix.sh` — `wine_owned_bin` (only the Wine that owns
  the prefix), `ensure_display`/`try_start_xvfb` (dead `:1`, stale X lock).
- `scripts/lightning/mt5_login.sh`, `start_mt5.sh` — use that one Wine, check the
  display, and only count this broker's own terminal process.
- `drive.sh`/`drivesh` — uses the bounded installer for every broker, adds
  `--force-reinstall [BROKER]`.
- `.devcontainer/postCreate.sh` — puts `/opt/wine-staging/bin` first before any
  Wine call.

**Tests:** 16 in `scripts/test_mt5_brokers.py` (all pass here). The new ones use
a fake Wine: a fake installer that sleeps forever is killed by the limit; a
stuck wineserver lock is killed and the locks are cleared; a dead `:1` starts
Xvfb; a 404 link is never installed; `--force-reinstall` replaces a broken
folder; a clean install works for all four brokers.

**Still needed from the Studio:** one real run per broker. The code prints the
exact log lines and file state to paste back when a step fails.
