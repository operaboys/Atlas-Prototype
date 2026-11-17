#!/usr/bin/env bash
set -euo pipefail

APP_ID="org.atlas.prototype.processrecovery"
TEST_COMPONENT="${APP_ID}.test/androidx.test.runner.AndroidJUnitRunner"
TEST_CLASS="org.atlas.prototype.infrastructure.persistence.WorkManagerProcessRecoveryInstrumentedTest"
OUTPUT_DIR="build/reports/workmanager-process-recovery"
mkdir -p "$OUTPUT_DIR"

run_instrumentation() {
  local method="$1"
  shift
  local output="$OUTPUT_DIR/$method.txt"
  echo "=== Instrumentation: $method ==="
  adb logcat -c
  adb shell am instrument -w -r -e class "$TEST_CLASS#$method" "$@" "$TEST_COMPONENT" 2>&1 | tee "$output"
  grep -q "OK (1 test)" "$output"
  adb logcat -d -v threadtime > "$OUTPUT_DIR/$method-logcat.txt"
}

clear_test_app() {
  echo "=== Clearing disposable test package: $APP_ID ==="
  adb shell pm clear "$APP_ID" | tee -a "$OUTPUT_DIR/orchestrator.log"
}

kill_app_process_without_force_stop() {
  local before after
  before="$(adb shell pidof "$APP_ID" | tr -d '\r' | awk '{print $1}')"
  if [[ -z "$before" ]]; then
    echo "No target process exists to kill; refusing to count this as process-death evidence." >&2
    return 1
  fi

  adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-before-kill.txt"
  echo "PROCESS_KILL_REQUEST pid_before=$before" | tee -a "$OUTPUT_DIR/orchestrator.log"
  adb shell am kill "$APP_ID" >/dev/null 2>&1 || true
  sleep 1
  after="$(adb shell pidof "$APP_ID" | tr -d '\r' | awk '{print $1}')"

  if [[ "$after" == "$before" ]]; then
    # SIGKILL is process termination, not package force-stop; it preserves JobScheduler state.
    adb shell kill -9 "$before" >/dev/null 2>&1 || true
    sleep 1
    after="$(adb shell pidof "$APP_ID" | tr -d '\r' | awk '{print $1}')"
  fi

  if [[ "$after" == "$before" ]]; then
    echo "Could not terminate the app process without force-stop; failing closed." >&2
    return 1
  fi

  echo "PROCESS_KILL_CONFIRMED pid_before=$before pid_after=${after:-absent}" | tee -a "$OUTPUT_DIR/orchestrator.log"
  adb shell dumpsys jobscheduler > "$OUTPUT_DIR/jobscheduler-after-kill.txt"
}

wait_for_worker_completion_marker() {
  local timeout_seconds="$1"
  local elapsed=0
  while (( elapsed < timeout_seconds )); do
    if adb shell run-as "$APP_ID" cat cache/workmanager-process-recovery/worker-completed.marker >/dev/null 2>&1; then
      echo "PERSISTED_WORK_COMPLETED while host did not relaunch the app" | tee -a "$OUTPUT_DIR/orchestrator.log"
      adb logcat -d -v threadtime > "$OUTPUT_DIR/before-worker-start-post-kill-logcat.txt"
      return 0
    fi
    sleep 1
    ((elapsed+=1))
  done
  echo "Persisted delayed WorkManager request did not complete before timeout." >&2
  return 1
}

run_recovery_scenario() {
  local prepare_method="$1"
  local scenario="$2"

  clear_test_app
  run_instrumentation "$prepare_method"
  kill_app_process_without_force_stop

  if [[ "$scenario" == "before-worker-start" ]]; then
    # Let JobScheduler wake the app after the persisted initial delay, without a host relaunch.
    wait_for_worker_completion_marker 120
  else
    sleep 2
    adb logcat -d -v threadtime > "$OUTPUT_DIR/$scenario-post-kill-logcat.txt"
  fi

  run_instrumentation verifyRecoveryAfterProcessDeath -e scenario "$scenario"
}

echo "=== Building Debug instrumentation APK (SourceSnapshotter) ==="
gradle --no-daemon --info --stacktrace -PatlasTestBuildType=debug :app:assembleDebugAndroidTest 2>&1 | tee "$OUTPUT_DIR/gradle-build.log"

echo "=== Building isolated processRecovery target and instrumentation APKs ==="
gradle --no-daemon --info --stacktrace -PatlasTestBuildType=processRecovery :app:assembleProcessRecovery :app:assembleProcessRecoveryAndroidTest 2>&1 | tee -a "$OUTPUT_DIR/gradle-build.log"

TARGET_APK="$(find app/build/outputs/apk -type f -name '*.apk' ! -path '*/androidTest/*' | grep '/processRecovery/' | head -n 1)"
TEST_APK="$(find app/build/outputs/apk/androidTest -type f -name '*.apk' | grep '/processRecovery/' | head -n 1)"
test -n "$TARGET_APK"
test -n "$TEST_APK"

adb install -r "$TARGET_APK"
adb install -r "$TEST_APK"
adb shell pm list packages "$APP_ID" | grep -q "$APP_ID"
adb shell pm list packages "${APP_ID}.test" | grep -q "${APP_ID}.test"

run_recovery_scenario prepareBeforeWorkerStart before-worker-start
run_recovery_scenario prepareJournalCommitCrash journal-commit-before-ack
run_recovery_scenario prepareAckBeforeReceiptCleanupCrash ack-before-cleanup
run_recovery_scenario prepareRetryScheduling retry-scheduled

echo "WORKMANAGER_PROCESS_RECOVERY_RESULT=PASS" | tee -a "$OUTPUT_DIR/orchestrator.log"
