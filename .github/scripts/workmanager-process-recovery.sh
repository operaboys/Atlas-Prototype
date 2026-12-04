#!/usr/bin/env bash
set -euo pipefail

APP_ID="org.atlas.prototype.processrecovery"
TEST_COMPONENT="$APP_ID.test/androidx.test.runner.AndroidJUnitRunner"
TEST_CLASS="org.atlas.prototype.infrastructure.persistence.WorkManagerProcessRecoveryInstrumentedTest"
HARNESS_COMPONENT="$APP_ID/org.atlas.prototype.testing.ProcessRecoveryHarnessActivity"
MARKER_DIR="cache/workmanager-process-recovery"
OUTPUT_DIR="build/reports/workmanager-process-recovery"
ROOT_OUTPUT_DIR="$OUTPUT_DIR"
PRE_EMULATOR_MARKER="$OUTPUT_DIR/pre-emulator-marker.txt"
SCENARIO_SELECTION="${ATLAS_SCENARIO:-scenario1}"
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
  OUTPUT_DIR="$ROOT_OUTPUT_DIR"
  if [[ "$original_exit_code" -ne 0 && "$BOOT_ONLY" != "true" ]]; then
    SCENARIO_RESULT="FAIL"
  fi
  phase_event "script-exit" "$original_exit_code"
  collect_diagnostics "$original_exit_code"

  python3 - "$OUTPUT_DIR/phase-summary.json" "${GITHUB_RUN_ID:-}" "${GITHUB_REF_NAME:-}" "${GITHUB_SHA:-}" \
    "$original_exit_code" "$CURRENT_PHASE" "$RUN_STARTED_AT" "$finished_at" "$PHASE_EVENTS" \
    "$PRE_EMULATOR_STARTED_AT" "$SCENARIO_RESULT" "$BOOT_ONLY" "$SCENARIO_SELECTION" <<'PY'
import json
import os
import sys

(
    output_path, run_id, branch, commit_sha, exit_code_text,
    final_phase, started_at, finished_at, events_path,
    pre_emulator_started_at, scenario_result, boot_only_text, scenario_selection,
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
    "scenario": "boot-only" if boot_only else scenario_selection,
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
case "$SCENARIO_SELECTION" in
  scenario1|scenario2|scenario3|scenario4|all) ;;
  *) echo "ATLAS_SCENARIO must be scenario1, scenario2, scenario3, scenario4, or all." >&2; exit 2 ;;
esac
if [[ "$BOOT_ONLY" == "true" && "$ATLAS_INJECT_FAILURE" == "true" ]]; then
  echo "ATLAS_INJECT_FAILURE cannot be enabled in boot-only mode." >&2
  exit 2
fi
if [[ "$ATLAS_INJECT_FAILURE" == "true" && "$SCENARIO_SELECTION" != "scenario1" ]]; then
  echo "ATLAS_INJECT_FAILURE is supported only with scenario1." >&2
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
  # Read-only Android setup-state evidence; these commands do not mutate emulator settings.
  capture_boot_command "boot-device-provisioned.txt" adb shell settings get global device_provisioned
  capture_boot_command "boot-user-setup-complete.txt" adb shell settings get secure user_setup_complete
  capture_boot_command "boot-current-user-id.txt" adb shell am get-current-user
  capture_boot_command "boot-dumpsys-user.txt" adb shell dumpsys user
  capture_boot_command "boot-package-inventory.txt" adb shell pm list packages
  capture_boot_command "boot-home-resolver.txt" adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME
  capture_boot_command "boot-logcat-all.txt" adb logcat -b all -d -v threadtime

  for required_capture in boot-sys-boot-completed.txt boot-properties.txt boot-uptime.txt; do
    if ! awk -F '\t' -v target="$required_capture" '$1 == target && $2 == "0" { found=1 } END { exit !found }' "$OUTPUT_DIR/boot-evidence-capture-status.tsv"; then
      echo "Required boot evidence capture failed: $required_capture" >&2
      exit 1
    fi
  done
  boot_completed_capture="$(tr -d '\r\n' < "$OUTPUT_DIR/boot-sys-boot-completed.txt")"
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
    "packageInventory": read("boot-package-inventory.txt"),
    "homeActivityResolution": read("boot-home-resolver.txt"),
    "uptime": read("boot-uptime.txt"),
    "bootEvidenceCaptureExitCodes": capture_status,
    "setupState": {
        "deviceProvisioned": read("boot-device-provisioned.txt"),
        "userSetupComplete": read("boot-user-setup-complete.txt"),
        "currentUserId": read("boot-current-user-id.txt"),
        "dumpsysUser": read("boot-dumpsys-user.txt"),
        "captureExitCodes": {
            name: capture_status.get(name)
            for name in (
                "boot-device-provisioned.txt",
                "boot-user-setup-complete.txt",
                "boot-current-user-id.txt",
                "boot-dumpsys-user.txt",
            )
        },
    },
    "packagePresence": {
        package_name: package_name in {
            line.strip().removeprefix("package:")
            for line in (read("boot-package-inventory.txt") or "").splitlines()
        }
        for package_name in (
            "com.android.provision",
            "com.android.settings",
            "com.android.systemui",
            "com.android.launcher3",
            "com.google.android.setupwizard",
            "com.android.setupwizard",
        )
    },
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


# Refuse to enter the scenario harness unless Android setup is genuinely complete.
# This is a read-only precondition check: never write device_provisioned/user_setup_complete.
phase_start "android-setup-preflight"
SETUP_PREFLIGHT_DIR="$ROOT_OUTPUT_DIR/android-setup-preflight"
mkdir -p "$SETUP_PREFLIGHT_DIR"

capture_setup_preflight() {
  local sample_dir="$1"
  local output_name="$2"
  shift 2
  local status=0
  if timeout 10s "$@" > "$sample_dir/$output_name" 2>&1; then
    status=0
  else
    status=$?
  fi
  printf '%s\t%s\n' "$output_name" "$status" >> "$sample_dir/capture-status.tsv"
  return 0
}

SETUP_POLL_TIMEOUT_SECONDS=90
SETUP_POLL_INTERVAL_SECONDS=3
SETUP_POLL_DEADLINE=$((SECONDS + SETUP_POLL_TIMEOUT_SECONDS))
SETUP_SAMPLES_TSV="$SETUP_PREFLIGHT_DIR/samples.tsv"
SETUP_DUMPSYS_STATUS="$SETUP_PREFLIGHT_DIR/dumpsys-capture-status.tsv"
: > "$SETUP_SAMPLES_TSV"
: > "$SETUP_DUMPSYS_STATUS"
printf 'sample\ttimestamp_utc\tdevice_provisioned\tdevice_provisioned_exit\tuser_setup_complete\tuser_setup_complete_exit\tcurrent_user_id\tcurrent_user_exit\n' > "$SETUP_SAMPLES_TSV"

setup_sample=0
setup_precondition_passed=false
setup_final_sample_dir=""
setup_final_provisioned=""
setup_final_setup_complete=""
setup_final_user_id=""
setup_final_dumpsys_exit=-1

while (( SECONDS <= SETUP_POLL_DEADLINE )); do
  setup_sample=$((setup_sample + 1))
  sample_name="$(printf 'sample-%03d' "$setup_sample")"
  sample_dir="$SETUP_PREFLIGHT_DIR/$sample_name"
  mkdir -p "$sample_dir"
  : > "$sample_dir/capture-status.tsv"
  sample_timestamp="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

  capture_setup_preflight "$sample_dir" "device-provisioned.txt" adb shell settings get global device_provisioned
  capture_setup_preflight "$sample_dir" "user-setup-complete.txt" adb shell settings get secure user_setup_complete
  capture_setup_preflight "$sample_dir" "current-user-id.txt" adb shell am get-current-user

  sample_provisioned="$(tr -d '\r\n' < "$sample_dir/device-provisioned.txt")"
  sample_setup_complete="$(tr -d '\r\n' < "$sample_dir/user-setup-complete.txt")"
  sample_user_id="$(tr -d '\r\n' < "$sample_dir/current-user-id.txt")"
  sample_provisioned_exit="$(awk -F '\t' '$1 == "device-provisioned.txt" {print $2}' "$sample_dir/capture-status.tsv")"
  sample_setup_exit="$(awk -F '\t' '$1 == "user-setup-complete.txt" {print $2}' "$sample_dir/capture-status.tsv")"
  sample_user_exit="$(awk -F '\t' '$1 == "current-user-id.txt" {print $2}' "$sample_dir/capture-status.tsv")"

  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$setup_sample" "$sample_timestamp" "$sample_provisioned" "$sample_provisioned_exit" \
    "$sample_setup_complete" "$sample_setup_exit" "$sample_user_id" "$sample_user_exit" \
    >> "$SETUP_SAMPLES_TSV"
  printf 'ANDROID_SETUP_SAMPLE index=%s timestamp=%s device_provisioned=%s exit=%s user_setup_complete=%s exit=%s current_user_id=%s exit=%s\n' \
    "$setup_sample" "$sample_timestamp" "$sample_provisioned" "$sample_provisioned_exit" \
    "$sample_setup_complete" "$sample_setup_exit" "$sample_user_id" "$sample_user_exit" \
    | tee -a "$ROOT_OUTPUT_DIR/orchestrator.log"

  setup_final_sample_dir="$sample_dir"
  setup_final_provisioned="$sample_provisioned"
  setup_final_setup_complete="$sample_setup_complete"
  setup_final_user_id="$sample_user_id"

  if [[ "$sample_provisioned_exit" == "0" && "$sample_setup_exit" == "0" && \
        "$sample_user_exit" == "0" && "$sample_provisioned" == "1" && \
        "$sample_setup_complete" == "1" && "$sample_user_id" =~ ^[0-9]+$ ]]; then
    capture_setup_preflight "$sample_dir" "dumpsys-user.txt" adb shell dumpsys user
    setup_final_dumpsys_exit="$(awk -F '\t' '$1 == "dumpsys-user.txt" {print $2}' "$sample_dir/capture-status.tsv")"
    printf '%s\t%s\n' "$sample_name" "$setup_final_dumpsys_exit" >> "$SETUP_DUMPSYS_STATUS"
    if [[ "$setup_final_dumpsys_exit" == "0" ]]; then
      setup_precondition_passed=true
      break
    fi
    echo "ANDROID_SETUP_SAMPLE dumpsys-user capture failed; continuing read-only polling." | tee -a "$ROOT_OUTPUT_DIR/orchestrator.log" >&2
  fi

  if (( SECONDS >= SETUP_POLL_DEADLINE )); then
    break
  fi
  sleep "$SETUP_POLL_INTERVAL_SECONDS"
done

python3 - "$SETUP_PREFLIGHT_DIR/setup-preflight.json" "$SETUP_SAMPLES_TSV" \
  "$setup_precondition_passed" "$setup_final_sample_dir" "$setup_final_dumpsys_exit" \
  "$SETUP_POLL_TIMEOUT_SECONDS" "$setup_sample" <<'PY'
import json
import os
import sys

(
    output_path, samples_path, passed_text, final_sample_dir,
    dumpsys_exit_text, timeout_text, sample_count_text,
) = sys.argv[1:]
samples = []
with open(samples_path, encoding="utf-8") as source:
    next(source, None)
    for line in source:
        fields = line.rstrip("\n").split("\t")
        if len(fields) != 8:
            continue
        index, timestamp, provisioned, provisioned_exit, setup_complete, setup_exit, user_id, user_exit = fields
        samples.append({
            "index": int(index),
            "timestampUtc": timestamp,
            "deviceProvisioned": provisioned,
            "deviceProvisionedExitCode": int(provisioned_exit),
            "userSetupComplete": setup_complete,
            "userSetupCompleteExitCode": int(setup_exit),
            "currentUserId": user_id,
            "currentUserExitCode": int(user_exit),
        })

def read_final(name):
    if not final_sample_dir:
        return None
    try:
        with open(os.path.join(final_sample_dir, name), encoding="utf-8", errors="replace") as source:
            return source.read().strip()
    except OSError:
        return None

record = {
    "schemaVersion": 2,
    "readOnly": True,
    "pollingTimeoutSeconds": int(timeout_text),
    "sampleCount": int(sample_count_text),
    "samples": samples,
    "finalSample": {
        "deviceProvisioned": read_final("device-provisioned.txt"),
        "userSetupComplete": read_final("user-setup-complete.txt"),
        "currentUserId": read_final("current-user-id.txt"),
        "dumpsysUser": read_final("dumpsys-user.txt"),
        "dumpsysUserExitCode": int(dumpsys_exit_text),
    },
    "preconditionPassed": passed_text == "true",
}
with open(output_path, "w", encoding="utf-8") as destination:
    json.dump(record, destination, indent=2)
    destination.write("\n")
print(json.dumps({
    "sampleCount": record["sampleCount"],
    "finalSample": record["finalSample"],
    "preconditionPassed": record["preconditionPassed"],
}, sort_keys=True))
PY

if [[ "$setup_precondition_passed" != "true" ]]; then
  echo "ANDROID_SETUP_PREFLIGHT=FAIL; setup flags did not both reach 1 with a numeric current user and successful dumpsys-user capture within ${SETUP_POLL_TIMEOUT_SECONDS}s. Scenario harness was not started." | tee -a "$ROOT_OUTPUT_DIR/orchestrator.log" >&2
  exit 1
fi

echo "ANDROID_SETUP_PREFLIGHT=PASS device_provisioned=$setup_final_provisioned user_setup_complete=$setup_final_setup_complete current_user_id=$setup_final_user_id samples=$setup_sample" | tee -a "$ROOT_OUTPUT_DIR/orchestrator.log"
phase_complete

phase_start "install"
adb install -r "$TARGET_APK"
adb install -r "$TEST_APK"
adb shell pm list packages "$APP_ID" | tr -d '\r' | grep -Fx "package:$APP_ID" >/dev/null
adb shell pm list packages "$APP_ID.test" | tr -d '\r' | grep -Fx "package:$APP_ID.test" >/dev/null
phase_complete

scenario_contract() {
  case "$1" in
    1) printf '%s' "before-worker-start" ;;
    2) printf '%s' "journal-commit-before-ack" ;;
    3) printf '%s' "ack-before-receipt-cleanup" ;;
    4) printf '%s' "retry-scheduled" ;;
    *) echo "Unknown scenario index: $1" >&2; return 2 ;;
  esac
}

marker_process_instance() {
  local marker="$1"
  adb shell run-as "$APP_ID" cat "$MARKER_DIR/$marker.marker" 2>/dev/null |
    tr -d '\r' |
    awk -F= '$1 == "processInstanceId" { print $2; exit }'
}

wait_for_new_process_marker() {
  local marker="$1"
  local previous_instance="$2"
  local previous_pid="$3"
  local previous_start_ticks="$4"
  local timeout_seconds="$5"
  local elapsed=0
  local current_instance=""
  local current_marker_pid=""
  local current_pid=""
  local current_start_ticks=""
  local new_process_identity_seen=false
  local marker_output="$OUTPUT_DIR/$marker-post-recovery-marker.txt"
  local process_timeline="$OUTPUT_DIR/process-recovery-observations.tsv"
  local scheduler_dir="$OUTPUT_DIR/jobscheduler-recovery-timeline"
  mkdir -p "$scheduler_dir"
  printf 'elapsed_seconds\tpid\tstart_ticks\tnew_process_identity_seen\tmarker_instance\n' > "$process_timeline"
  POST_RECOVERY_PROCESS_INSTANCE=""
  while (( elapsed < timeout_seconds )); do
    if marker_exists "harness-failed"; then
      adb shell run-as "$APP_ID" cat "$MARKER_DIR/harness-failed.marker" \
        > "$OUTPUT_DIR/harness-failed-marker.txt" || true
      echo "Harness failed after process death; refusing recovery claim." >&2
      return 1
    fi

    # pidof returns exit 1 when the package has no live process. Immediately
    # after SIGKILL that is an expected polling state, not a fatal harness error.
    # Capture its status explicitly, then use the process table to distinguish
    # that expected absence from an ADB/probe failure.
    local pidof_stderr="$OUTPUT_DIR/pidof-probe-stderr.txt"
    local pidof_raw=""
    local pidof_status=0
    local pidof_probe_state=""
    local process_snapshot=""
    local process_table_pid=""
    if pidof_raw="$(adb shell pidof "$APP_ID" 2>"$pidof_stderr")"; then
      pidof_status=0
    else
      pidof_status=$?
    fi
    pidof_raw="${pidof_raw//
    if (( elapsed == 0 || elapsed % 15 == 0 )); then
      {
        printf '=== elapsed_seconds=%s captured_at_utc=%s ===\n' "$elapsed" "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        adb shell dumpsys jobscheduler
      } > "$scheduler_dir/at-${elapsed}s.txt" 2>&1 || true
    fi

    if marker_exists "$marker"; then
      adb shell run-as "$APP_ID" cat "$MARKER_DIR/$marker.marker" > "$marker_output"
      current_instance="$(awk -F= '$1 == "processInstanceId" { print $2; exit }' "$marker_output")"
      current_marker_pid="$(awk -F= '$1 == "pid" { print $2; exit }' "$marker_output")"
      if [[ "$new_process_identity_seen" == "true" && -n "$current_instance" && \
          "$current_instance" != "$previous_instance" && "$current_marker_pid" == "$current_pid" ]]; then
        POST_RECOVERY_PROCESS_INSTANCE="$current_instance"
        printf 'POST_RECOVERY_MARKER name=%s old_process_instance=%s new_process_instance=%s old_pid=%s new_pid=%s elapsed_seconds=%s\n' \
          "$marker" "$previous_instance" "$current_instance" "$previous_pid" "$current_pid" "$elapsed" |
          tee -a "$OUTPUT_DIR/orchestrator.log"
        return 0
      fi
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  echo "Timed out waiting for a new-process identity and marker: $marker" >&2
  return 1
}

run_scenario() {
  local scenario_index="$1"
  local scenario_name
  local checkpoint_marker=""
  local worker_started_instance=""
  local harness_instance=""
  local fixture_instance=""
  local pid_before=""
  local start_ticks_before=""
  local process_name_before=""
  local old_process_gone=false
  local process_snapshot_after=""
  local pid_after=""
  local attempt=""
  local probe_stderr=""
  local start_ticks_after=""
  local marker_timeout=180

  scenario_name="$(scenario_contract "$scenario_index")"
  OUTPUT_DIR="$ROOT_OUTPUT_DIR/scenario-$scenario_index"
  mkdir -p "$OUTPUT_DIR"
  printf 'SCENARIO_STARTED index=%s contract=%s\n' "$scenario_index" "$scenario_name" |
    tee -a "$ROOT_OUTPUT_DIR/orchestrator.log"
  phase_start "scenario-$scenario_index-harness-entry"
  clear_test_app
  adb logcat -c
  echo "=== Launching isolated harness Activity for scenario $scenario_index ==="
  adb shell am start -W -n "$HARNESS_COMPONENT" \
    --es scenario "$scenario_name" | tee "$OUTPUT_DIR/harness-activity-start.txt"
  wait_for_marker "fixture-state" 90
  adb shell run-as "$APP_ID" cat "$MARKER_DIR/fixture-state.marker" \
    > "$OUTPUT_DIR/fixture-state-pre-kill.txt"
  fixture_instance="$(awk -F= '$1 == "processInstanceId" { print $2; exit }' "$OUTPUT_DIR/fixture-state-pre-kill.txt")"
  if [[ -z "$fixture_instance" ]]; then
    echo "Fixture-state evidence lacks a process instance ID." >&2
    return 1
  fi
  printf 'FIXTURE_PREPARED_PROCESS_INSTANCE=%s\n' "$fixture_instance" |
    tee -a "$OUTPUT_DIR/orchestrator.log"

  echo "=== Sending HOME after fixture preparation ==="
  adb shell input keyevent KEYCODE_HOME | tee "$OUTPUT_DIR/home-keyevent.txt"
  wait_for_marker "harness-ready" 30
  harness_instance="$(marker_process_instance "harness-ready")"
  if [[ -z "$harness_instance" || "$harness_instance" != "$fixture_instance" ]]; then
    echo "Harness-ready marker is missing or belongs to a different process instance." >&2
    return 1
  fi
  adb shell dumpsys activity activities > "$OUTPUT_DIR/activity-after-home.txt"
  printf 'HARNESS_PROCESS_INSTANCE=%s\n' "$harness_instance" |
    tee -a "$OUTPUT_DIR/orchestrator.log"

  case "$scenario_index" in
    1)
      if marker_exists "worker-started" || marker_exists "worker-completed"; then
        echo "Scenario 1 Worker delivery began before the host-controlled process kill." >&2
        return 1
      fi
      ;;
    2) checkpoint_marker="journal-commit-before-ack" ;;
    3) checkpoint_marker="ack-before-receipt-cleanup" ;;
    4) checkpoint_marker="retry-scheduled" ;;
  esac

  if [[ -n "$checkpoint_marker" ]]; then
    wait_for_marker "$checkpoint_marker" 10
    worker_started_instance="$(marker_process_instance "worker-started")"
    if [[ -z "$worker_started_instance" || "$worker_started_instance" != "$harness_instance" ]]; then
      echo "Pre-kill Worker marker is missing or belongs to a different process instance." >&2
      return 1
    fi
    adb shell run-as "$APP_ID" cat "$MARKER_DIR/$checkpoint_marker.marker" \
      > "$OUTPUT_DIR/pre-kill-checkpoint-marker.txt"
    adb shell run-as "$APP_ID" cat "$MARKER_DIR/worker-started.marker" \
      > "$OUTPUT_DIR/pre-kill-worker-started-marker.txt"
  fi

  pid_before="$(adb shell pidof "$APP_ID" | tr -d '\r' | awk '{print $1}')"
  if [[ -z "$pid_before" ]]; then
    echo "Harness marker exists but target PID is absent; refusing process-death claim." >&2
    return 1
  fi
  if ! start_ticks_before="$(read_process_start_ticks "$pid_before" 2>"$OUTPUT_DIR/process-probe-before-kill.stderr")"; then
    cat "$OUTPUT_DIR/process-probe-before-kill.stderr" | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
    echo "Process identity probe failed before SIGKILL; refusing to continue." >&2
    return 1
  fi
  process_name_before="$(adb shell "ps -A -o PID,NAME | awk '\$1 == $pid_before {print \$2}'" | tr -d '\r')"
  if [[ "$start_ticks_before" == "__ATLAS_PROC_ABSENT__" || -z "$start_ticks_before" || "$process_name_before" != "$APP_ID" ]]; then
    echo "Could not verify the exact target process identity before kill." >&2
    return 1
  fi
  phase_event "scenario-$scenario_index-harness-process-identified"
  echo "TARGET_PROCESS scenario=$scenario_index pid=$pid_before start_ticks=$start_ticks_before name=$process_name_before process_instance=$harness_instance" |
    tee -a "$OUTPUT_DIR/orchestrator.log"
  adb shell dumpsys activity activities > "$OUTPUT_DIR/activity-before-kill.txt"
  adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-before-kill.txt"
  phase_complete

  phase_start "scenario-$scenario_index-process-death"
  echo "=== App-UID-controlled SIGKILL via run-as (no force-stop) ==="
  adb shell run-as "$APP_ID" kill -9 "$pid_before"
  echo "APP_UID_SIGKILL_SENT scenario=$scenario_index package=$APP_ID pid=$pid_before" |
    tee -a "$OUTPUT_DIR/orchestrator.log"

  for attempt in 1 2 3 4 5 6 7 8 9 10; do
    probe_stderr="$OUTPUT_DIR/process-probe-after-kill-$attempt.stderr"
    if ! start_ticks_after="$(read_process_start_ticks "$pid_before" 2>"$probe_stderr")"; then
      cat "$probe_stderr" | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
      echo "Process identity probe failed after SIGKILL; refusing to infer process death." >&2
      return 1
    fi
    if [[ "$start_ticks_after" == "__ATLAS_PROC_ABSENT__" || "$start_ticks_after" != "$start_ticks_before" ]]; then
      old_process_gone=true
      break
    fi
    sleep 1
  done
  if [[ "$old_process_gone" != "true" ]]; then
    echo "The original target process identity is still present after SIGKILL." >&2
    return 1
  fi

  process_snapshot_after="$(adb shell ps -A -o PID,NAME | tr -d '\r')"
  pid_after="$(printf '%s\n' "$process_snapshot_after" | awk -v target="$APP_ID" '
    NR == 1 { if ($1 != "PID" || $2 != "NAME") exit 2; next }
    $2 == target { if ($1 !~ /^[0-9]+$/) exit 3; printf "%s%s", separator, $1; separator = "," }
    END { if (NR < 1) exit 4; print "" }
  ')"
  if [[ -z "$pid_after" ]]; then pid_after="absent"; fi
  echo "OLD_PROCESS_IDENTITY_GONE scenario=$scenario_index pid_before=$pid_before start_ticks_before=$start_ticks_before pid_after=$pid_after" |
    tee -a "$OUTPUT_DIR/orchestrator.log"
  adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-after-kill.txt"

  # Scenario 3 has no Outbox row after ACK, so appendOutboxEvent is not entered.
  # Observe scheduler/process state independently and wait for cleanup-entry instead.
  recovery_marker="worker-started"
  if [[ "$scenario_index" == "3" ]]; then
    recovery_marker="cleanup-started"
  fi
  wait_for_new_process_marker "$recovery_marker" "$harness_instance" "$pid_before" \
    "$start_ticks_before" "$marker_timeout"
  wait_for_marker "worker-completed" "$marker_timeout"
  echo "HOST_PACKAGE_LAUNCHES_AFTER_KILL=0 scenario=$scenario_index" |
    tee -a "$OUTPUT_DIR/orchestrator.log"
  adb shell pidof "$APP_ID" > "$OUTPUT_DIR/pid-after-worker-completion.txt" || true
  adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-after-worker-completion.txt"
  adb logcat -d -v threadtime > "$OUTPUT_DIR/post-kill-before-verification-logcat.txt"
  phase_complete

  phase_start "scenario-$scenario_index-instrumentation-verification"
  run_instrumentation verifyRecoveryAfterProcessDeath -e scenario "$scenario_name"
  SCENARIO_RESULT="PASS"
  printf 'WORKMANAGER_PROCESS_RECOVERY_SCENARIO_%s_RESULT=PASS\n' "$scenario_index" |
    tee -a "$OUTPUT_DIR/orchestrator.log"
  python3 - "$OUTPUT_DIR/scenario-summary.json" "$scenario_index" "$scenario_name" "$pid_before" "$start_ticks_before" "$harness_instance" "$POST_RECOVERY_PROCESS_INSTANCE" <<'PY'
import json
import sys
path, index, scenario, pid, start_ticks, pre_instance, post_instance = sys.argv[1:]
with open(path, "w", encoding="utf-8") as destination:
    json.dump({
        "schemaVersion": 1,
        "scenarioIndex": int(index),
        "scenario": scenario,
        "result": "PASS",
        "targetPidBeforeKill": int(pid),
        "targetStartTicksBeforeKill": start_ticks,
        "preKillProcessInstanceId": pre_instance,
        "postRecoveryProcessInstanceId": post_instance,
        "hostPackageLaunchesAfterKill": 0,
    }, destination, indent=2)
    destination.write("\n")
PY
  phase_complete

  if [[ "$ATLAS_INJECT_FAILURE" == "true" ]]; then
    phase_start "controlled-failure-injection"
    echo "CONTROLLED_FAILURE_INJECTION enabled=true exit_code=37" |
      tee -a "$OUTPUT_DIR/orchestrator.log"
    exit 37
  fi
}

if [[ "$SCENARIO_SELECTION" == "all" ]]; then
  for scenario_index in 1 2 3 4; do
    run_scenario "$scenario_index"
  done
  SCENARIO_RESULT="PASS_ALL"
else
  scenario_index="${SCENARIO_SELECTION#scenario}"
  run_scenario "$scenario_index"
fi

OUTPUT_DIR="$ROOT_OUTPUT_DIR"
echo "WORKMANAGER_PROCESS_RECOVERY_RUN_MODE=scenario selection=$SCENARIO_SELECTION RESULT=$SCENARIO_RESULT"
exit 0
\\r'/}"
    pidof_raw="$(printf '%s' "$pidof_raw" | tr '\\t\\n' '  ' | sed 's/[[:space:]]*$//')"
    if [[ "$pidof_status" -eq 0 ]]; then
      current_pid="$(printf '%s\\n' "$pidof_raw" | awk '{print $1}')"
      if [[ ! "$current_pid" =~ ^[0-9]+$ ]]; then
        echo "PIDOF_PROBE_INVALID exit_code=0 output=$pidof_raw" >&2
        return 1
      fi
      pidof_probe_state="present"
    elif [[ "$pidof_status" -eq 1 ]]; then
      # A valid adb process-table response confirms whether pidof's exit 1
      # means ordinary process absence or contradicts a still-live app process.
      process_snapshot="$(adb shell ps -A -o PID,NAME | tr -d '\\r')"
      process_table_pid="$(printf '%s\\n' "$process_snapshot" | awk -v target="$APP_ID" '
        NR == 1 { if ($1 != "PID" || $2 != "NAME") exit 2; next }
        $2 == target { if ($1 !~ /^[0-9]+$/) exit 3; print $1; exit }
        END { if (NR < 1) exit 4 }
      ')"
      if [[ -n "$process_table_pid" ]]; then
        echo "PIDOF_PROBE_INCONSISTENT exit_code=1 process_table_pid=$process_table_pid" >&2
        return 1
      fi
      current_pid=""
      pidof_probe_state="absent"
    else
      cat "$pidof_stderr" >&2
      echo "PIDOF_PROBE_FAILED exit_code=$pidof_status" >&2
      return 1
    fi

    current_start_ticks=""
    if [[ -n "$current_pid" ]]; then
      current_start_ticks="$(read_process_start_ticks "$current_pid" 2>/dev/null || true)"
      if [[ -n "$current_start_ticks" && "$current_start_ticks" != "__ATLAS_PROC_ABSENT__" && \
          ( "$current_pid" != "$previous_pid" || "$current_start_ticks" != "$previous_start_ticks" ) ]]; then
        new_process_identity_seen=true
      fi
    fi
    printf '%s\\t%s\\t%s\\t%s\\t%s\\t%s\\t%s\\n' "$elapsed" "${current_pid:-absent}" \
      "${current_start_ticks:-unavailable}" "$new_process_identity_seen" "$current_instance" \
      "$pidof_status" "$pidof_probe_state" >> "$process_timeline"
    printf 'PROCESS_PROBE elapsed_seconds=%s pidof_exit_code=%s state=%s pid=%s output=%s\\n' \
      "$elapsed" "$pidof_status" "$pidof_probe_state" "${current_pid:-absent}" "${pidof_raw:-<empty>}" \
      >> "$OUTPUT_DIR/orchestrator.log"

    if (( elapsed == 0 || elapsed % 15 == 0 )); then
      {
        printf '=== elapsed_seconds=%s captured_at_utc=%s ===\n' "$elapsed" "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        adb shell dumpsys jobscheduler
      } > "$scheduler_dir/at-${elapsed}s.txt" 2>&1 || true
    fi

    if marker_exists "$marker"; then
      adb shell run-as "$APP_ID" cat "$MARKER_DIR/$marker.marker" > "$marker_output"
      current_instance="$(awk -F= '$1 == "processInstanceId" { print $2; exit }' "$marker_output")"
      current_marker_pid="$(awk -F= '$1 == "pid" { print $2; exit }' "$marker_output")"
      if [[ "$new_process_identity_seen" == "true" && -n "$current_instance" && \
          "$current_instance" != "$previous_instance" && "$current_marker_pid" == "$current_pid" ]]; then
        POST_RECOVERY_PROCESS_INSTANCE="$current_instance"
        printf 'POST_RECOVERY_MARKER name=%s old_process_instance=%s new_process_instance=%s old_pid=%s new_pid=%s elapsed_seconds=%s\n' \
          "$marker" "$previous_instance" "$current_instance" "$previous_pid" "$current_pid" "$elapsed" |
          tee -a "$OUTPUT_DIR/orchestrator.log"
        return 0
      fi
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  echo "Timed out waiting for a new-process identity and marker: $marker" >&2
  return 1
}

run_scenario() {
  local scenario_index="$1"
  local scenario_name
  local checkpoint_marker=""
  local worker_started_instance=""
  local harness_instance=""
  local fixture_instance=""
  local pid_before=""
  local start_ticks_before=""
  local process_name_before=""
  local old_process_gone=false
  local process_snapshot_after=""
  local pid_after=""
  local attempt=""
  local probe_stderr=""
  local start_ticks_after=""
  local marker_timeout=180

  scenario_name="$(scenario_contract "$scenario_index")"
  OUTPUT_DIR="$ROOT_OUTPUT_DIR/scenario-$scenario_index"
  mkdir -p "$OUTPUT_DIR"
  printf 'SCENARIO_STARTED index=%s contract=%s\n' "$scenario_index" "$scenario_name" |
    tee -a "$ROOT_OUTPUT_DIR/orchestrator.log"
  phase_start "scenario-$scenario_index-harness-entry"
  clear_test_app
  adb logcat -c
  echo "=== Launching isolated harness Activity for scenario $scenario_index ==="
  adb shell am start -W -n "$HARNESS_COMPONENT" \
    --es scenario "$scenario_name" | tee "$OUTPUT_DIR/harness-activity-start.txt"
  wait_for_marker "fixture-state" 90
  adb shell run-as "$APP_ID" cat "$MARKER_DIR/fixture-state.marker" \
    > "$OUTPUT_DIR/fixture-state-pre-kill.txt"
  fixture_instance="$(awk -F= '$1 == "processInstanceId" { print $2; exit }' "$OUTPUT_DIR/fixture-state-pre-kill.txt")"
  if [[ -z "$fixture_instance" ]]; then
    echo "Fixture-state evidence lacks a process instance ID." >&2
    return 1
  fi
  printf 'FIXTURE_PREPARED_PROCESS_INSTANCE=%s\n' "$fixture_instance" |
    tee -a "$OUTPUT_DIR/orchestrator.log"

  echo "=== Sending HOME after fixture preparation ==="
  adb shell input keyevent KEYCODE_HOME | tee "$OUTPUT_DIR/home-keyevent.txt"
  wait_for_marker "harness-ready" 30
  harness_instance="$(marker_process_instance "harness-ready")"
  if [[ -z "$harness_instance" || "$harness_instance" != "$fixture_instance" ]]; then
    echo "Harness-ready marker is missing or belongs to a different process instance." >&2
    return 1
  fi
  adb shell dumpsys activity activities > "$OUTPUT_DIR/activity-after-home.txt"
  printf 'HARNESS_PROCESS_INSTANCE=%s\n' "$harness_instance" |
    tee -a "$OUTPUT_DIR/orchestrator.log"

  case "$scenario_index" in
    1)
      if marker_exists "worker-started" || marker_exists "worker-completed"; then
        echo "Scenario 1 Worker delivery began before the host-controlled process kill." >&2
        return 1
      fi
      ;;
    2) checkpoint_marker="journal-commit-before-ack" ;;
    3) checkpoint_marker="ack-before-receipt-cleanup" ;;
    4) checkpoint_marker="retry-scheduled" ;;
  esac

  if [[ -n "$checkpoint_marker" ]]; then
    wait_for_marker "$checkpoint_marker" 10
    worker_started_instance="$(marker_process_instance "worker-started")"
    if [[ -z "$worker_started_instance" || "$worker_started_instance" != "$harness_instance" ]]; then
      echo "Pre-kill Worker marker is missing or belongs to a different process instance." >&2
      return 1
    fi
    adb shell run-as "$APP_ID" cat "$MARKER_DIR/$checkpoint_marker.marker" \
      > "$OUTPUT_DIR/pre-kill-checkpoint-marker.txt"
    adb shell run-as "$APP_ID" cat "$MARKER_DIR/worker-started.marker" \
      > "$OUTPUT_DIR/pre-kill-worker-started-marker.txt"
  fi

  pid_before="$(adb shell pidof "$APP_ID" | tr -d '\r' | awk '{print $1}')"
  if [[ -z "$pid_before" ]]; then
    echo "Harness marker exists but target PID is absent; refusing process-death claim." >&2
    return 1
  fi
  if ! start_ticks_before="$(read_process_start_ticks "$pid_before" 2>"$OUTPUT_DIR/process-probe-before-kill.stderr")"; then
    cat "$OUTPUT_DIR/process-probe-before-kill.stderr" | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
    echo "Process identity probe failed before SIGKILL; refusing to continue." >&2
    return 1
  fi
  process_name_before="$(adb shell "ps -A -o PID,NAME | awk '\$1 == $pid_before {print \$2}'" | tr -d '\r')"
  if [[ "$start_ticks_before" == "__ATLAS_PROC_ABSENT__" || -z "$start_ticks_before" || "$process_name_before" != "$APP_ID" ]]; then
    echo "Could not verify the exact target process identity before kill." >&2
    return 1
  fi
  phase_event "scenario-$scenario_index-harness-process-identified"
  echo "TARGET_PROCESS scenario=$scenario_index pid=$pid_before start_ticks=$start_ticks_before name=$process_name_before process_instance=$harness_instance" |
    tee -a "$OUTPUT_DIR/orchestrator.log"
  adb shell dumpsys activity activities > "$OUTPUT_DIR/activity-before-kill.txt"
  adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-before-kill.txt"
  phase_complete

  phase_start "scenario-$scenario_index-process-death"
  echo "=== App-UID-controlled SIGKILL via run-as (no force-stop) ==="
  adb shell run-as "$APP_ID" kill -9 "$pid_before"
  echo "APP_UID_SIGKILL_SENT scenario=$scenario_index package=$APP_ID pid=$pid_before" |
    tee -a "$OUTPUT_DIR/orchestrator.log"

  for attempt in 1 2 3 4 5 6 7 8 9 10; do
    probe_stderr="$OUTPUT_DIR/process-probe-after-kill-$attempt.stderr"
    if ! start_ticks_after="$(read_process_start_ticks "$pid_before" 2>"$probe_stderr")"; then
      cat "$probe_stderr" | tee -a "$OUTPUT_DIR/orchestrator.log" >&2
      echo "Process identity probe failed after SIGKILL; refusing to infer process death." >&2
      return 1
    fi
    if [[ "$start_ticks_after" == "__ATLAS_PROC_ABSENT__" || "$start_ticks_after" != "$start_ticks_before" ]]; then
      old_process_gone=true
      break
    fi
    sleep 1
  done
  if [[ "$old_process_gone" != "true" ]]; then
    echo "The original target process identity is still present after SIGKILL." >&2
    return 1
  fi

  process_snapshot_after="$(adb shell ps -A -o PID,NAME | tr -d '\r')"
  pid_after="$(printf '%s\n' "$process_snapshot_after" | awk -v target="$APP_ID" '
    NR == 1 { if ($1 != "PID" || $2 != "NAME") exit 2; next }
    $2 == target { if ($1 !~ /^[0-9]+$/) exit 3; printf "%s%s", separator, $1; separator = "," }
    END { if (NR < 1) exit 4; print "" }
  ')"
  if [[ -z "$pid_after" ]]; then pid_after="absent"; fi
  echo "OLD_PROCESS_IDENTITY_GONE scenario=$scenario_index pid_before=$pid_before start_ticks_before=$start_ticks_before pid_after=$pid_after" |
    tee -a "$OUTPUT_DIR/orchestrator.log"
  adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-after-kill.txt"

  # Scenario 3 has no Outbox row after ACK, so appendOutboxEvent is not entered.
  # Observe scheduler/process state independently and wait for cleanup-entry instead.
  recovery_marker="worker-started"
  if [[ "$scenario_index" == "3" ]]; then
    recovery_marker="cleanup-started"
  fi
  wait_for_new_process_marker "$recovery_marker" "$harness_instance" "$pid_before" \
    "$start_ticks_before" "$marker_timeout"
  wait_for_marker "worker-completed" "$marker_timeout"
  echo "HOST_PACKAGE_LAUNCHES_AFTER_KILL=0 scenario=$scenario_index" |
    tee -a "$OUTPUT_DIR/orchestrator.log"
  adb shell pidof "$APP_ID" > "$OUTPUT_DIR/pid-after-worker-completion.txt" || true
  adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-after-worker-completion.txt"
  adb logcat -d -v threadtime > "$OUTPUT_DIR/post-kill-before-verification-logcat.txt"
  phase_complete

  phase_start "scenario-$scenario_index-instrumentation-verification"
  run_instrumentation verifyRecoveryAfterProcessDeath -e scenario "$scenario_name"
  SCENARIO_RESULT="PASS"
  printf 'WORKMANAGER_PROCESS_RECOVERY_SCENARIO_%s_RESULT=PASS\n' "$scenario_index" |
    tee -a "$OUTPUT_DIR/orchestrator.log"
  python3 - "$OUTPUT_DIR/scenario-summary.json" "$scenario_index" "$scenario_name" "$pid_before" "$start_ticks_before" "$harness_instance" "$POST_RECOVERY_PROCESS_INSTANCE" <<'PY'
import json
import sys
path, index, scenario, pid, start_ticks, pre_instance, post_instance = sys.argv[1:]
with open(path, "w", encoding="utf-8") as destination:
    json.dump({
        "schemaVersion": 1,
        "scenarioIndex": int(index),
        "scenario": scenario,
        "result": "PASS",
        "targetPidBeforeKill": int(pid),
        "targetStartTicksBeforeKill": start_ticks,
        "preKillProcessInstanceId": pre_instance,
        "postRecoveryProcessInstanceId": post_instance,
        "hostPackageLaunchesAfterKill": 0,
    }, destination, indent=2)
    destination.write("\n")
PY
  phase_complete

  if [[ "$ATLAS_INJECT_FAILURE" == "true" ]]; then
    phase_start "controlled-failure-injection"
    echo "CONTROLLED_FAILURE_INJECTION enabled=true exit_code=37" |
      tee -a "$OUTPUT_DIR/orchestrator.log"
    exit 37
  fi
}

if [[ "$SCENARIO_SELECTION" == "all" ]]; then
  for scenario_index in 1 2 3 4; do
    run_scenario "$scenario_index"
  done
  SCENARIO_RESULT="PASS_ALL"
else
  scenario_index="${SCENARIO_SELECTION#scenario}"
  run_scenario "$scenario_index"
fi

OUTPUT_DIR="$ROOT_OUTPUT_DIR"
echo "WORKMANAGER_PROCESS_RECOVERY_RUN_MODE=scenario selection=$SCENARIO_SELECTION RESULT=$SCENARIO_RESULT"
exit 0
