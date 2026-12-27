#!/usr/bin/env bash
set -Eeuo pipefail

collect_ui_screenshots() {
  local destination="app/build/reports/ui-screenshots"
  local source="/sdcard/Pictures/DESTINEDFX-Test-UI-Review"
  local valid=0
  mkdir -p "$destination"
  rm -f "$destination"/*.png
  # DestinedFXScreen.allScreens = primaryScreens (Analyzer, Bot, Trade Review)
  # since the three-tab UI (258177f); CoreWorkspaceScreenshotTest captures
  # analyzer/bot/trade_review at 320/360/390/430dp = 12 files.
  for width in 320 360 390 430; do
    for screen in analyzer bot trade_review; do
      local name="${screen}_${width}dp.png"
      local output="$destination/$name"
      local magic
      if adb pull "$source/$name" "$output" >/dev/null 2>&1; then
        magic="$(od -An -tx1 -N8 "$output" | tr -d ' \n')"
        if [ "$magic" = "89504e470d0a1a0a" ] && [ "$(wc -c < "$output")" -gt 2000 ]; then
          valid=$((valid + 1))
        else
          rm -f "$output"
        fi
      else
        rm -f "$output"
      fi
    done
  done
  find "$destination" -type f -name '*.png' -printf '%f %s bytes\n' || true
  if [ "$valid" -ne 12 ]; then
    echo "Expected 12 valid PNG screenshots from the emulator, found $valid." >&2
    return 1
  fi
}

collect_bot_ui_screenshots() {
  local destination="app/build/reports/ui-screenshots"
  local source="/sdcard/Pictures/DESTINEDFX-Bot-UI-Review"
  local valid=0
  mkdir -p "$destination"
  for name in bot_trade_390dp.png bot_history_390dp.png bot_ticket_390dp.png bot_account_390dp.png; do
    local output="$destination/$name"
    if adb pull "$source/$name" "$output" >/dev/null 2>&1; then
      local magic
      magic="$(od -An -tx1 -N8 "$output" | tr -d ' \n')"
      if [ "$magic" = "89504e470d0a1a0a" ] && [ "$(wc -c < "$output")" -gt 2000 ]; then
        valid=$((valid + 1))
      else
        rm -f "$output"
      fi
    else
      rm -f "$output"
    fi
  done
  find "$destination" -type f -name 'bot_*.png' -printf '%f %s bytes\n' || true
  if [ "$valid" -ne 4 ]; then
    echo "Expected 4 valid Bot screenshots from the emulator, found $valid." >&2
    return 1
  fi
}

collect_lifecycle_evidence() {
  local remote="/sdcard/Download/DestinedFX/bot-lifecycle-evidence.json"
  local destination="app/build/reports/bot-lifecycle/bot-lifecycle-evidence.json"
  mkdir -p "$(dirname "$destination")"
  if ! adb pull "$remote" "$destination" >/dev/null 2>&1; then
    echo "Missing emulator-written bot-lifecycle-evidence.json at $remote." >&2
    return 1
  fi
  if [ ! -s "$destination" ]; then
    echo "Emulator-written bot-lifecycle-evidence.json is empty." >&2
    return 1
  fi
}

capture_failure() {
  local rc=$?
  collect_lifecycle_evidence || true
  collect_ui_screenshots || true
  collect_bot_ui_screenshots || true
  if [ "$rc" -ne 0 ]; then
    mkdir -p "$RUNNER_TEMP/emulator-diagnostics"
    adb devices -l > "$RUNNER_TEMP/emulator-diagnostics/adb-devices.txt" 2>&1 || true
    adb shell getprop > "$RUNNER_TEMP/emulator-diagnostics/getprop.txt" 2>&1 || true
    adb shell df -h > "$RUNNER_TEMP/emulator-diagnostics/storage.txt" 2>&1 || true
    adb shell pm list packages > "$RUNNER_TEMP/emulator-diagnostics/packages.txt" 2>&1 || true
    adb logcat -d -v threadtime > "$RUNNER_TEMP/emulator-diagnostics/logcat.txt" 2>&1 || true
    echo "Instrumentation failed with exit code $rc. Device diagnostics captured; this is not a passing runtime test." >> "$GITHUB_STEP_SUMMARY"
  fi
  return "$rc"
}

trap capture_failure EXIT
adb wait-for-device
for attempt in $(seq 1 120); do
  booted="$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  state="$(adb get-state 2>/dev/null || true)"
  if [ "$booted" = "1" ] && [ "$state" = "device" ]; then break; fi
  if [ "$attempt" -eq 120 ]; then echo "Emulator did not complete boot within 120 checks." >&2; exit 1; fi
  sleep 5
done
wait_for_package_service() {
  for attempt in $(seq 1 90); do
    if adb shell service check package 2>/dev/null | grep -q ": found" \
      && adb shell pm path android >/dev/null 2>&1; then
      return 0
    fi
    sleep 2
  done
  echo "Package manager service did not become ready." >&2
  return 1
}
wait_for_package_service
adb devices -l
adb shell getprop ro.build.version.sdk
adb shell df -h /data
# Retry only the infrastructure install failure caused by a restarting
# system_server; any real test failure fails immediately.
instrumentation_log="$(mktemp)"
for run in 1 2 3; do
  wait_for_package_service
  if ./gradlew :app:connectedDebugAndroidTest --stacktrace 2>&1 | tee "$instrumentation_log"; then
    break
  fi
  if [ "$run" -lt 3 ] && grep -q "Can't find service: package" "$instrumentation_log"; then
    echo "Package service unavailable during install (attempt $run); waiting for system_server and retrying." >&2
    adb wait-for-device
    sleep 20
    continue
  fi
  exit 1
done
collect_lifecycle_evidence
python scripts/validate-bot-lifecycle-evidence.py \
  --evidence app/build/reports/bot-lifecycle/bot-lifecycle-evidence.json \
  --test-results app/build/outputs/androidTest-results/connected
collect_ui_screenshots
collect_bot_ui_screenshots

run_in_place_upgrade_test() {
  local previous="$RUNNER_TEMP/upgrade/previous.apk"
  local current="$RUNNER_TEMP/upgrade/current.apk"
  local pkg="com.aistudio.destinedfx.qwvzxp"
  local marker="upgrade-marker-$GITHUB_RUN_ID"
  test -s "$previous" || { echo "Upgrade test: previous APK missing." >&2; return 1; }
  test -s "$current" || { echo "Upgrade test: current APK missing." >&2; return 1; }
  adb uninstall "$pkg" >/dev/null 2>&1 || true
  wait_for_package_service
  adb install "$previous"
  # adb shell re-splits its arguments on the device, so the remote command must be one quoted string.
  adb shell "run-as $pkg sh -c 'mkdir -p files && echo $marker > files/upgrade-marker.txt'"
  wait_for_package_service
  # -r keeps app data; a different signer fails with INSTALL_FAILED_UPDATE_INCOMPATIBLE.
  adb install -r "$current"
  local preserved
  preserved="$(adb shell "run-as $pkg cat files/upgrade-marker.txt" | tr -d '\r')"
  if [ "$preserved" != "$marker" ]; then
    echo "Upgrade test: app data NOT preserved (got '$preserved')." >&2
    return 1
  fi
  adb shell monkey -p "$pkg" -c android.intent.category.LAUNCHER 1 >/dev/null
  sleep 10
  if ! adb shell pidof "$pkg" >/dev/null; then
    echo "Upgrade test: upgraded app is not running 10s after launch." >&2
    return 1
  fi
  echo "In-place upgrade test PASSED: same signer, install -r succeeded, data preserved, app launched." | tee -a "$GITHUB_STEP_SUMMARY"
}
run_in_place_upgrade_test
