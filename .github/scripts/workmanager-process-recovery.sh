#!/usr/bin/env bash
set -euo pipefail

APP_ID="org.atlas.prototype.processrecovery"
TEST_COMPONENT="$APP_ID.test/androidx.test.runner.AndroidJUnitRunner"
TEST_CLASS="org.atlas.prototype.infrastructure.persistence.WorkManagerProcessRecoveryInstrumentedTest"
HARNESS_COMPONENT="$APP_ID/org.atlas.prototype.testing.ProcessRecoveryHarnessActivity"
MARKER_DIR="cache/workmanager-process-recovery"
OUTPUT_DIR="build/reports/workmanager-process-recovery"
mkdir -p "$OUTPUT_DIR"

run_instrumentation() {
  local method="$1"
  shift
  local output="$OUTPUT_DIR/$method.txt"
  echo "=== Instrumentation: $method ==="
  adb shell am instrument -w -r -e class "$TEST_CLASS#$method" "$@" "$TEST_COMPONENT" 2>&1 | tee "$output"
  grep -q "OK (1 test)" "$output"
  adb logcat -d -v threadtime > "$OUTPUT_DIR/$method-logcat.txt"
}

clear_test_app() {
  echo "=== Clearing disposable test package: $APP_ID ==="
  adb shell pm clear "$APP_ID" | tee -a "$OUTPUT_DIR/orchestrator.log"
}

marker_exists() {
  adb shell run-as "$APP_ID" test -f "$MARKER_DIR/$1.marker" >/dev/null 2>&1
}

wait_for_marker() {
  local marker="$1"
  local timeout_seconds="$2"
  local elapsed=0
  while (( elapsed < timeout_seconds )); do
    if marker_exists "harness-failed"; then
      adb shell run-as "$APP_ID" cat "$MARKER_DIR/harness-failed.marker" \
        > "$OUTPUT_DIR/harness-failed-marker.txt" || true
      echo "Harness preparation failed; refusing to continue." >&2
      return 1
    fi
    if marker_exists "$marker"; then
      adb shell run-as "$APP_ID" cat "$MARKER_DIR/$marker.marker" \
        > "$OUTPUT_DIR/$marker-marker.txt"
      echo "MARKER_CONFIRMED name=$marker elapsed_seconds=$elapsed" \
        | tee -a "$OUTPUT_DIR/orchestrator.log"
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  echo "Timed out waiting for marker: $marker" >&2
  return 1
}

read_process_start_ticks() {
  local pid="$1"
  local output
  local remote_command
  local start_ticks

  if [[ ! "$pid" =~ ^[0-9]+$ ]]; then
    printf 'INVALID_PROCESS_PID pid=%s\n' "$pid" >&2
    return 2
  fi

  # Read /proc/<pid>/stat exactly once. If that read races with process exit,
  # use a fresh process-table check to distinguish a vanished PID from a
  # still-existing PID whose stat data is unavailable. Never infer death from
  # a failed cat, an inaccessible proc entry, or an ADB transport error.
  remote_command="if [ -d /proc/$pid ]; then
    if stat_line=\$(cat /proc/$pid/stat 2>/dev/null); then
      printf 'STAT:%s\n' \"\$stat_line\"
    else
      ps_output=\$(ps -A -o PID,NAME 2>&1)
      ps_status=\$?
      if [ \"\$ps_status\" -ne 0 ]; then
        printf '__ATLAS_PROC_PS_PROBE_FAILED__\n'
      elif printf '%s\n' \"\$ps_output\" | awk -v target=\"$pid\" '\$1 == target {found=1} END {exit !found}'; then
        printf '__ATLAS_PROC_STAT_UNREADABLE__\n'
      else
        printf '__ATLAS_PROC_ABSENT__\n'
      fi
    fi
  else
    ps_output=\$(ps -A -o PID,NAME 2>&1)
    ps_status=\$?
    if [ \"\$ps_status\" -ne 0 ]; then
      printf '__ATLAS_PROC_PS_PROBE_FAILED__\n'
    elif printf '%s\n' \"\$ps_output\" | awk -v target=\"$pid\" '\$1 == target {found=1} END {exit !found}'; then
      printf '__ATLAS_PROC_STAT_UNREADABLE__\n'
    else
      printf '__ATLAS_PROC_ABSENT__\n'
    fi
  fi"

  if ! output="$(adb shell "$remote_command" 2>&1)"; then
    printf 'ADB_PROCESS_PROBE_FAILED pid=%s output=%s\n' "$pid" "$output" >&2
    return 1
  fi

  output="${output//$'\r'/}"
  case "$output" in
    "__ATLAS_PROC_ABSENT__")
      printf '%s\n' "$output"
      return 0
      ;;
    "__ATLAS_PROC_STAT_UNREADABLE__")
      printf 'PROC_STAT_UNREADABLE pid=%s; process-table confirms PID still exists\n' "$pid" >&2
      return 1
      ;;
    "__ATLAS_PROC_PS_PROBE_FAILED__")
      printf 'PROC_PROCESS_TABLE_PROBE_FAILED pid=%s\n' "$pid" >&2
      return 1
      ;;
    STAT:*)
      output="${output#STAT:}"
      ;;
    *)
      printf 'INVALID_PROCESS_STAT_PROBE pid=%s output=%s\n' "$pid" "$output" >&2
      return 2
      ;;
  esac

  if [[ "$output" == *$'\n'* ]]; then
    printf 'INVALID_PROCESS_STAT_PROBE_MULTILINE pid=%s\n' "$pid" >&2
    return 2
  fi

  # Linux stat field 22 is the 20th field after the final ") " delimiter,
  # because the process comm field (field 2) may itself contain spaces.
  start_ticks="$(printf '%s\n' "$output" | awk '{sub(/^.*\) /, ""); print $20}')"
  if [[ "$start_ticks" =~ ^[0-9]+$ ]]; then
    printf '%s\n' "$start_ticks"
    return 0
  fi

  printf 'INVALID_PROCESS_STAT_PROBE pid=%s output=%s\n' "$pid" "$output" >&2
  return 2
}

echo "=== Building isolated processRecovery target and instrumentation APKs ==="
gradle --no-daemon --info --stacktrace -PatlasTestBuildType=processRecovery \
  :app:assembleProcessRecovery :app:assembleProcessRecoveryAndroidTest \
  2>&1 | tee "$OUTPUT_DIR/gradle-build.log"

TARGET_APK="$(find app/build/outputs/apk -type f -name '*.apk' ! -path '*/androidTest/*' | grep '/processRecovery/' | head -n 1)"
TEST_APK="$(find app/build/outputs/apk/androidTest -type f -name '*.apk' | grep '/processRecovery/' | head -n 1)"
test -n "$TARGET_APK"
test -n "$TEST_APK"

adb install -r "$TARGET_APK"
adb install -r "$TEST_APK"
adb shell pm list packages "$APP_ID" | grep -q "$APP_ID"
adb shell pm list packages "$APP_ID.test" | grep -q "$APP_ID.test"

# Scenario 1 only: prepare through the target Activity, not an instrumentation session.
clear_test_app
adb logcat -c
echo "=== Launching isolated harness Activity ==="
adb shell am start -W -n "$HARNESS_COMPONENT" \
  --es scenario before-worker-start | tee "$OUTPUT_DIR/harness-activity-start.txt"
wait_for_marker "harness-ready" 30

if marker_exists "worker-started" || marker_exists "worker-completed"; then
  echo "Worker delivery began before the host-controlled process kill." >&2
  exit 1
fi

pid_before="$(adb shell pidof "$APP_ID" | tr -d '\r' | awk '{print $1}')"
if [[ -z "$pid_before" ]]; then
  echo "Harness marker exists but target PID is absent; refusing process-death claim." >&2
  exit 1
fi
if ! start_ticks_before="$(read_process_start_ticks "$pid_before" 2>"$OUTPUT_DIR/process-probe-before-kill.stderr")"; then
  cat "$OUTPUT_DIR/process-probe-before-kill.stderr" | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
  echo "Process identity probe failed before SIGKILL; refusing to continue." | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
  exit 1
fi
process_name_before="$(adb shell "ps -A -o PID,NAME | awk '\$1 == $pid_before {print \$2}'" | tr -d '\r')"
if [[ "$start_ticks_before" == "__ATLAS_PROC_ABSENT__" || -z "$start_ticks_before" || "$process_name_before" != "$APP_ID" ]]; then
  echo "Could not verify the exact target process identity before kill." | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
  exit 1
fi
echo "TARGET_PROCESS pid=$pid_before start_ticks=$start_ticks_before name=$process_name_before" \
  | tee -a "$OUTPUT_DIR/orchestrator.log"
adb shell dumpsys activity activities > "$OUTPUT_DIR/activity-before-kill.txt"
adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-before-kill.txt"

echo "=== App-UID-controlled SIGKILL via run-as (no force-stop) ==="
# The Android shell UID cannot signal an app-owned PID on this API 35 image.
# The ProcessRecovery variant is debuggable, so run-as enters the target package UID
# and sends SIGKILL without force-stopping the package or invoking package-manager state.
adb shell run-as "$APP_ID" kill -9 "$pid_before"
echo "APP_UID_SIGKILL_SENT package=$APP_ID pid=$pid_before" \
  | tee -a "$OUTPUT_DIR/orchestrator.log"

old_process_gone=false
for attempt in 1 2 3 4 5 6 7 8 9 10; do
  probe_stderr="$OUTPUT_DIR/process-probe-after-kill-$attempt.stderr"
  if ! start_ticks_after="$(read_process_start_ticks "$pid_before" 2>"$probe_stderr")"; then
    cat "$probe_stderr" | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
    echo "PROCESS_IDENTITY_PROBE_ERROR attempt=$attempt pid=$pid_before; refusing to infer process death." \
      | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
    exit 1
  fi

  if [[ "$start_ticks_after" == "__ATLAS_PROC_ABSENT__" ]]; then
    echo "PROCESS_IDENTITY_PROBE attempt=$attempt result=PROC_ABSENT" \
      | tee -a "$OUTPUT_DIR/orchestrator.log"
    old_process_gone=true
    break
  fi
  if [[ "$start_ticks_after" != "$start_ticks_before" ]]; then
    echo "PROCESS_IDENTITY_PROBE attempt=$attempt result=PID_REUSED old_ticks=$start_ticks_before new_ticks=$start_ticks_after" \
      | tee -a "$OUTPUT_DIR/orchestrator.log"
    old_process_gone=true
    break
  fi

  echo "PROCESS_IDENTITY_PROBE attempt=$attempt result=ORIGINAL_PROCESS_PRESENT start_ticks=$start_ticks_after" \
    | tee -a "$OUTPUT_DIR/orchestrator.log"
  sleep 1
done
if [[ "$old_process_gone" != "true" ]]; then
  echo "The original target process identity is still present after SIGKILL." >&2
  exit 1
fi
# Use the process table instead of pidof: toybox pidof returns status 1
# when no matching process exists, which would abort this strict-mode script.
# A successful empty process-table match means the package has no live process;
# adb/ps failures and malformed snapshots remain fatal.
process_snapshot_after="$(adb shell ps -A -o PID,NAME | tr -d '\r')"
pid_after="$(printf '%s\n' "$process_snapshot_after" | awk -v target="$APP_ID" '
  NR == 1 {
    if ($1 != "PID" || $2 != "NAME") exit 2
    next
  }
  $2 == target {
    if ($1 !~ /^[0-9]+$/) exit 3
    printf "%s%s", separator, $1
    separator = ","
  }
  END {
    if (NR < 1) exit 4
    print ""
  }
')"
if [[ -z "$pid_after" ]]; then pid_after="absent"; fi
echo "OLD_PROCESS_IDENTITY_GONE pid_before=$pid_before start_ticks_before=$start_ticks_before pid_after=$pid_after" \
  | tee -a "$OUTPUT_DIR/orchestrator.log"
adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-after-kill.txt"

# The delivery-start marker must appear only after JobScheduler starts the Worker in the
# post-kill process. Both marker reads use run-as and do not launch the target package.
wait_for_marker "worker-started" 180
wait_for_marker "worker-completed" 180
echo "HOST_PACKAGE_LAUNCHES_AFTER_KILL=0" | tee -a "$OUTPUT_DIR/orchestrator.log"
adb shell pidof "$APP_ID" > "$OUTPUT_DIR/pid-after-worker-completion.txt" || true
adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-after-worker-completion.txt"
adb logcat -d -v threadtime > "$OUTPUT_DIR/post-kill-before-verification-logcat.txt"

# Instrumentation is intentionally launched only after scheduler-driven completion is proven.
run_instrumentation verifyRecoveryAfterProcessDeath -e scenario before-worker-start

echo "WORKMANAGER_PROCESS_RECOVERY_SCENARIO_1_RESULT=PASS" \
  | tee -a "$OUTPUT_DIR/orchestrator.log"
