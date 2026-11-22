#!/usr/bin/env bash
set -euo pipefail

APP_ID="org.atlas.prototype.processrecovery"
TEST_COMPONENT="$APP_ID.test/androidx.test.runner.AndroidJUnitRunner"
TEST_CLASS="org.atlas.prototype.infrastructure.persistence.WorkManagerProcessRecoveryInstrumentedTest"
HARNESS_COMPONENT="$APP_ID/org.atlas.prototype.testing.ProcessRecoveryHarnessActivity"
MARKER_DIR="cache/workmanager-process-recovery"
OUTPUT_DIR="build/reports/workmanager-process-recovery"
PRE_EMULATOR_MARKER="$OUTPUT_DIR/pre-emulator-marker.txt"
mkdir -p "$OUTPUT_DIR"


RUN_STARTED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
PRE_EMULATOR_STARTED_AT=""
SCENARIO_RESULT="NOT_RUN"
BOOT_ONLY="${ATLAS_BOOT_ONLY:-false}"
CURRENT_PHASE="script-initialization"
PHASE_EVENTS="$OUTPUT_DIR/phase-events.tsv"
: > "$PHASE_EVENTS"

phase_event() {
  local event="$1"
  local exit_code="${2:-}"
  local timestamp
  timestamp="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  printf '%s\t%s\t%s\t%s\n' "$timestamp" "$event" "$CURRENT_PHASE" "$exit_code" >> "$PHASE_EVENTS"
}

phase_start() {
  CURRENT_PHASE="$1"
  phase_event "started"
  printf 'PHASE_STARTED name=%s timestamp=%s\n' "$CURRENT_PHASE" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" | tee -a "$OUTPUT_DIR/orchestrator.log"
}

phase_complete() {
  phase_event "completed"
  printf 'PHASE_COMPLETED name=%s timestamp=%s\n' "$CURRENT_PHASE" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" | tee -a "$OUTPUT_DIR/orchestrator.log"
}

capture_adb() {
  local output_name="$1"
  shift
  local status
  if ! command -v adb >/dev/null 2>&1; then
    printf 'adb executable unavailable\n' > "$OUTPUT_DIR/$output_name"
    return 127
  fi
  timeout 20s adb "$@" > "$OUTPUT_DIR/$output_name" 2>&1
  status=$?
  printf 'CAPTURE name=%s exit_code=%s\n' "$output_name" "$status" >> "$OUTPUT_DIR/diagnostic-collection.log"
  return 0
}

collect_diagnostics() {
  local final_exit_code="$1"
  local logcat_file="logcat-tail.txt"

  : > "$OUTPUT_DIR/diagnostic-collection.log"
  capture_adb "adb-devices.txt" devices -l
  capture_adb "device-build-fingerprint.txt" shell getprop ro.build.fingerprint
  capture_adb "device-api-level.txt" shell getprop ro.build.version.sdk
  capture_adb "package-state-target.txt" shell dumpsys package "$APP_ID"
  capture_adb "package-state-test.txt" shell dumpsys package "$APP_ID.test"
  capture_adb "process-state.txt" shell ps -A -o PID,NAME
  capture_adb "jobscheduler-final.txt" shell dumpsys jobscheduler
  capture_adb "activity-state-final.txt" shell dumpsys activity activities

  if [[ "$final_exit_code" -ne 0 ]]; then
    logcat_file="logcat-full-on-failure.txt"
    capture_adb "$logcat_file" logcat -d -v threadtime
  else
    capture_adb "$logcat_file" logcat -d -t 2000 -v threadtime
  fi

  {
    while IFS= read -r -d '' apk; do
      printf 'APK_PATH=%s\n' "$apk"
      if [[ -f "$apk" ]]; then
        sha256sum "$apk"
        stat -c 'APK_SIZE_BYTES=%s APK_MTIME=%y' "$apk"
      fi
    done < <(find app/build/outputs/apk -type f -name '*.apk' -print0 2>/dev/null | sort -z)
  } > "$OUTPUT_DIR/apk-inventory-and-sha256.txt" 2>&1

  printf 'DIAGNOSTIC_COLLECTION_FINISHED exit_code=%s logcat_file=%s\n' "$final_exit_code" "$logcat_file" >> "$OUTPUT_DIR/diagnostic-collection.log"
}

on_exit() {
  local original_exit_code="$1"
  local finished_at
  trap - EXIT
  set +e

  finished_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  phase_event "script-exit" "$original_exit_code"
  collect_diagnostics "$original_exit_code"

  python3 - "$OUTPUT_DIR/phase-summary.json" "${GITHUB_RUN_ID:-}" "${GITHUB_REF_NAME:-}" "${GITHUB_SHA:-}" \
    "$original_exit_code" "$CURRENT_PHASE" "$RUN_STARTED_AT" "$finished_at" "$PHASE_EVENTS" \
    "$PRE_EMULATOR_STARTED_AT" "$SCENARIO_RESULT" "$BOOT_ONLY" <<'PY'
import json
import os
import sys

(
    output_path, run_id, branch, commit_sha, exit_code_text,
    final_phase, started_at, finished_at, events_path,
    pre_emulator_started_at, scenario_result, boot_only_text,
) = sys.argv[1:]
boot_only = boot_only_text.lower() == "true"

events = []
try:
    with open(events_path, encoding="utf-8") as source:
        for line in source:
            timestamp, event, phase, status = line.rstrip("\n").split("\t", 3)
            item = {"timestamp": timestamp, "event": event, "phase": phase}
            if status:
                item["exitCode"] = int(status)
            events.append(item)
except (OSError, ValueError):
    events.append({"event": "phase-history-unavailable"})

exit_code = int(exit_code_text)
summary = {
    "schemaVersion": 1,
    "workflow": "WorkManager Process Recovery",
    "runId": run_id,
    "branch": branch,
    "testedCommitSha": commit_sha,
    "scenario": "boot-only" if boot_only else "scenario-1-before-worker-start",
    "runMode": "boot_only" if boot_only else "scenario",
    "scenarioResult": "NOT_APPLICABLE" if boot_only else scenario_result,
    "result": "PASS" if exit_code == 0 else "FAIL",
    "exitCode": exit_code,
    "failurePhase": None if exit_code == 0 else final_phase,
    "preEmulatorStartedAtUtc": pre_emulator_started_at or None,
    "startedAtUtc": started_at,
    "finishedAtUtc": finished_at,
    "phaseEvents": events,
}
temporary_path = output_path + ".tmp"
with open(temporary_path, "w", encoding="utf-8") as destination:
    json.dump(summary, destination, indent=2)
    destination.write("\n")
os.replace(temporary_path, output_path)
PY
  local summary_status=$?
  if [[ "$summary_status" -ne 0 ]]; then
    printf 'PHASE_SUMMARY_WRITE_FAILED exit_code=%s\n' "$summary_status" >&2
  fi

  printf 'ORCHESTRATOR_EXIT exit_code=%s final_phase=%s\n' "$original_exit_code" "$CURRENT_PHASE" | tee -a "$OUTPUT_DIR/orchestrator.log"
  exit "$original_exit_code"
}

trap 'on_exit "$?"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

if [[ ! -s "$PRE_EMULATOR_MARKER" ]]; then
  echo "Required pre-emulator marker is missing: $PRE_EMULATOR_MARKER" >&2
  exit 1
fi
IFS= read -r PRE_EMULATOR_STARTED_AT < "$PRE_EMULATOR_MARKER"
if [[ ! "$PRE_EMULATOR_STARTED_AT" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]]; then
  echo "Pre-emulator marker has an invalid UTC timestamp." >&2
  exit 1
fi
printf '%s\tstarted\tpre-emulator\t\n' "$PRE_EMULATOR_STARTED_AT" >> "$PHASE_EVENTS"

run_instrumentation() {
  local method="$1"
  shift
  local output="$OUTPUT_DIR/$method.txt"
  echo "=== Instrumentation: $method ==="
  phase_event "instrumentation-started:$method"
  adb shell am instrument -w -r -e class "$TEST_CLASS#$method" "$@" "$TEST_COMPONENT" 2>&1 | tee "$output"
  grep -q "OK (1 test)" "$output"
  adb logcat -d -v threadtime > "$OUTPUT_DIR/$method-logcat.txt"
  phase_event "instrumentation-passed:$method"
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

phase_start "preflight"
ATLAS_INJECT_FAILURE="${ATLAS_INJECT_FAILURE:-false}"
case "$ATLAS_INJECT_FAILURE" in
  true|false) ;;
  *) echo "ATLAS_INJECT_FAILURE must be true or false." >&2; exit 2 ;;
esac
case "$BOOT_ONLY" in
  true|false) ;;
  *) echo "ATLAS_BOOT_ONLY must be true or false." >&2; exit 2 ;;
esac
if [[ "$BOOT_ONLY" == "true" && "$ATLAS_INJECT_FAILURE" == "true" ]]; then
  echo "ATLAS_INJECT_FAILURE cannot be enabled in boot-only mode." >&2
  exit 2
fi
for required_command in adb find sort sha256sum python3 timeout; do
  if ! command -v "$required_command" >/dev/null 2>&1; then
    echo "Required command is unavailable: $required_command" >&2
    exit 1
  fi
done

if [[ "$BOOT_ONLY" == "true" ]]; then
  echo "RUN_MODE=boot_only; APK manifest validation and installation will be skipped."
else
  MANIFEST_PATH="$OUTPUT_DIR/validated-apks.json"
  if [[ ! -s "$MANIFEST_PATH" ]]; then
    echo "Host-validated APK manifest is missing: $MANIFEST_PATH" >&2
    exit 1
  fi
  mapfile -t VALIDATED_APKS < <(python3 - "$MANIFEST_PATH" <<'PY'
import hashlib
import json
import os
import sys

with open(sys.argv[1], encoding="utf-8") as source:
    manifest = json.load(source)
if manifest.get("schemaVersion") != 1:
    raise SystemExit("Unsupported APK manifest schema.")
for key in ("targetApk", "instrumentationApk"):
    item = manifest.get(key)
    if not isinstance(item, dict):
        raise SystemExit(f"Missing manifest entry: {key}")
    path = item.get("path")
    expected_hash = item.get("sha256")
    expected_size = item.get("sizeBytes")
    if not isinstance(path, str) or not path or "\n" in path:
        raise SystemExit(f"Invalid APK path in manifest: {key}")
    if not os.path.isfile(path):
        raise SystemExit(f"Validated APK no longer exists: {path}")
    digest = hashlib.sha256()
    with open(path, "rb") as apk:
        for chunk in iter(lambda: apk.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != expected_hash:
        raise SystemExit(f"APK SHA-256 mismatch: {path}")
    if os.path.getsize(path) != expected_size:
        raise SystemExit(f"APK size mismatch: {path}")
    print(path)
PY
  )
  if (( ${#VALIDATED_APKS[@]} != 2 )); then
    echo "Expected exactly two paths from the host-validated APK manifest." >&2
    exit 1
  fi
  TARGET_APK="${VALIDATED_APKS[0]}"
  TEST_APK="${VALIDATED_APKS[1]}"
  printf 'HOST_VALIDATED_TARGET_APK=%s\nHOST_VALIDATED_TEST_APK=%s\n' "$TARGET_APK" "$TEST_APK" | tee "$OUTPUT_DIR/selected-apks.txt"
fi
phase_complete

phase_start "emulator-ready"
timeout 60s adb wait-for-device
adb devices -l | tee "$OUTPUT_DIR/adb-devices-at-start.txt"
device_serial="$(timeout 10s adb get-serialno | tr -d '\r')"
boot_completed=""
for attempt in 1 2 3 4 5 6 7 8 9 10 11 12; do
  boot_completed="$(timeout 5s adb shell getprop sys.boot_completed | tr -d '\r')"
  if [[ "$boot_completed" == "1" ]]; then
    break
  fi
  sleep 1
done
if [[ "$boot_completed" != "1" ]]; then
  echo "Android emulator did not report sys.boot_completed=1." >&2
  exit 1
fi
device_api_level="$(timeout 10s adb shell getprop ro.build.version.sdk | tr -d '\r')"
device_fingerprint="$(timeout 10s adb shell getprop ro.build.fingerprint | tr -d '\r')"
if [[ "$device_serial" != "emulator-5554" || -z "$device_api_level" || -z "$device_fingerprint" ]]; then
  echo "Emulator-ready identity is incomplete or unexpected: serial=$device_serial api=$device_api_level fingerprint=$device_fingerprint" >&2
  exit 1
fi
emulator_ready_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
python3 - "$OUTPUT_DIR/emulator-ready.json" "$emulator_ready_at" "$device_serial" "$device_api_level" "$device_fingerprint" <<'PY'
import json
import os
import sys

path, timestamp, serial, api_level, fingerprint = sys.argv[1:]
record = {
    "readyAtUtc": timestamp,
    "serial": serial,
    "apiLevel": api_level,
    "buildFingerprint": fingerprint,
    "bootOnly": os.environ.get("ATLAS_BOOT_ONLY", "false").lower() == "true",
}
with open(path, "w", encoding="utf-8") as destination:
    json.dump(record, destination, indent=2)
    destination.write("\n")
PY
printf 'EMULATOR_READY timestamp=%s serial=%s api_level=%s fingerprint=%s\n' "$emulator_ready_at" "$device_serial" "$device_api_level" "$device_fingerprint" | tee -a "$OUTPUT_DIR/orchestrator.log"
phase_complete

if [[ "$BOOT_ONLY" == "true" ]]; then
  phase_start "boot-only-evidence"

  capture_boot_command() {
    local output_name="$1"
    shift
    local status=0
    if timeout 30s "$@" > "$OUTPUT_DIR/$output_name" 2>&1; then
      status=0
    else
      status=$?
    fi
    printf '%s\t%s\n' "$output_name" "$status" >> "$OUTPUT_DIR/boot-evidence-capture-status.tsv"
    printf 'BOOT_CAPTURE name=%s exit_code=%s\n' "$output_name" "$status"
    return 0
  }

  : > "$OUTPUT_DIR/boot-evidence-capture-status.tsv"
  capture_boot_command "boot-sys-boot-completed.txt" adb shell getprop sys.boot_completed
  capture_boot_command "boot-animation-state.txt" adb shell getprop init.svc.bootanim
  capture_boot_command "boot-properties.txt" adb shell getprop
  capture_boot_command "boot-uptime.txt" adb shell cat /proc/uptime
  capture_boot_command "bootstat-dump.txt" adb shell dumpsys bootstat
  capture_boot_command "boot-logcat-all.txt" adb logcat -b all -d -v threadtime

  for required_capture in boot-sys-boot-completed.txt boot-properties.txt boot-uptime.txt; do
    if ! awk -F '\\t' -v target="$required_capture" '$1 == target && $2 == "0" { found=1 } END { exit !found }' "$OUTPUT_DIR/boot-evidence-capture-status.tsv"; then
      echo "Required boot evidence capture failed: $required_capture" >&2
      exit 1
    fi
  done
  boot_completed_capture="$(tr -d '\\r\\n' < "$OUTPUT_DIR/boot-sys-boot-completed.txt")"
  if [[ "$boot_completed_capture" != "1" ]]; then
    echo "Captured sys.boot_completed value is not 1: $boot_completed_capture" >&2
    exit 1
  fi

  python3 - "$OUTPUT_DIR/boot-evidence.json" "$PRE_EMULATOR_STARTED_AT" "$emulator_ready_at" "$device_serial" "$device_api_level" "$device_fingerprint" "$OUTPUT_DIR" <<'PY'
import json
import os
import sys

output_path, workflow_marker, ready_at, serial, api_level, fingerprint, output_dir = sys.argv[1:]
def read(name):
    try:
        with open(os.path.join(output_dir, name), encoding="utf-8", errors="replace") as source:
            return source.read().strip()
    except OSError:
        return None

capture_status = {}
status_path = os.path.join(output_dir, "boot-evidence-capture-status.tsv")
try:
    with open(status_path, encoding="utf-8") as source:
        for line in source:
            name, status = line.rstrip("\n").split("\t", 1)
            capture_status[name] = int(status)
except (OSError, ValueError):
    pass

record = {
    "schemaVersion": 1,
    "runMode": "boot_only",
    "workflowMarkerBeforeEmulatorActionUtc": workflow_marker,
    "adbReadyObservedAtUtc": ready_at,
    "serial": serial,
    "apiLevel": api_level,
    "buildFingerprint": fingerprint,
    "sysBootCompleted": read("boot-sys-boot-completed.txt"),
    "bootAnimationState": read("boot-animation-state.txt"),
    "uptime": read("boot-uptime.txt"),
    "bootEvidenceCaptureExitCodes": capture_status,
    "bootstatCapture": "captured" if capture_status.get("bootstat-dump.txt") == 0 else "unavailable_or_failed",
    "allBuffersLogcatCapture": "captured" if capture_status.get("boot-logcat-all.txt") == 0 else "unavailable_or_failed",
}
with open(output_path, "w", encoding="utf-8") as destination:
    json.dump(record, destination, indent=2)
    destination.write("\n")
print(json.dumps(record, sort_keys=True))
PY

  SCENARIO_RESULT="NOT_APPLICABLE"
  phase_complete
  echo "WORKMANAGER_PROCESS_RECOVERY_RUN_MODE=boot_only RESULT=PASS SCENARIO=NOT_APPLICABLE"
  exit 0
fi

phase_start "install"
adb install -r "$TARGET_APK"
adb install -r "$TEST_APK"
adb shell pm list packages "$APP_ID" | tr -d '\r' | grep -Fx "package:$APP_ID" >/dev/null
adb shell pm list packages "$APP_ID.test" | tr -d '\r' | grep -Fx "package:$APP_ID.test" >/dev/null
phase_complete

# Scenario 1 only: prepare through the target Activity, not an instrumentation session.
phase_start "harness-entry"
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
phase_event "harness-process-identified"
echo "TARGET_PROCESS pid=$pid_before start_ticks=$start_ticks_before name=$process_name_before" \
  | tee -a "$OUTPUT_DIR/orchestrator.log"
adb shell dumpsys activity activities > "$OUTPUT_DIR/activity-before-kill.txt"
adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-before-kill.txt"
phase_complete

phase_start "scenario-1-process-death"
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
phase_complete

# Instrumentation is intentionally launched only after scheduler-driven completion is proven.
phase_start "scenario-1-instrumentation-verification"
run_instrumentation verifyRecoveryAfterProcessDeath -e scenario before-worker-start
SCENARIO_RESULT="PASS"
echo "WORKMANAGER_PROCESS_RECOVERY_SCENARIO_1_RESULT=PASS" \
  | tee -a "$OUTPUT_DIR/orchestrator.log"
phase_complete

if [[ "$ATLAS_INJECT_FAILURE" == "true" ]]; then
  phase_start "controlled-failure-injection"
  echo "CONTROLLED_FAILURE_INJECTION enabled=true exit_code=37" \
    | tee -a "$OUTPUT_DIR/orchestrator.log"
  exit 37
fi
