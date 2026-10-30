# Experiment 5 — Termux callback and result-file recovery

Status: **PROTOTYPED; result-file recovery validated for the observed scenarios**  
Repository: `operaboys/Atlas-Prototype`, branch `main`  
Device run: 2026-10-30  
App: Atlas Prototype, Android SDK 35 / targetSdk 35  
Termux: 0.118.3 (F-Droid), as recorded for this test environment

## 1. Purpose

Evaluate whether Atlas can obtain a Termux `RUN_COMMAND` result through the callback, recover a completed result independently from Termux result files through Android's Storage Access Framework (SAF), and retain access to that result after Atlas leaves the foreground or is restarted.

This is a validation prototype, not a final transport or persistence architecture decision.

## 2. Configuration and mechanism

- User selected the device shared-storage folder `Documents/AtlasResults` through the system folder picker.
- Atlas persisted the SAF tree permission.
- Before each dispatch, Atlas created a unique per-execution directory through SAF.
- Atlas passed the corresponding filesystem path to Termux using `com.termux.RUN_COMMAND_RESULT_DIRECTORY`.
- A unique execution ID identifies each result directory and callback.
- The callback path publishes parsed results to the in-memory UI.
- The recovery path reads Termux's result files through SAF. It waits for the `err` completion marker and reads `err`, `exit_code`, `stdout`, `stderr`, and `errmsg`.
- Atlas attempts recovery automatically in `onResume()`; the user can also request it with **Recover latest result from files**.

## 3. Observed evidence

### 3.1 Callback path

The device log records multiple background dispatches followed by callback receipt, parsing, and UI publication. For example:

- Execution `8aa29bb8-1257-43be-92a2-a6c1c6c14937`: dispatch at 21:08:15.233; callback entered at 21:08:15.309; parsed `stdout=Atlas OK`, `exitCode=0`, `err=-1`; UI publication at 21:08:15.312.
- Execution `b03a4400-28a0-4106-ad67-c9159a809cfd`: callback parsed and published successfully at 21:08:53.514.
- Further background executions in the same log also show callback receipt and successful parsing.

This confirms that the callback route worked on the test device for the recorded background runs.

### 3.2 File recovery while Atlas remains available

The log records completed results recovered through SAF, including executions for which a callback had also been received. Recovery is recorded on Activity resume and after the user returns to Atlas.

The UI displayed the explicit message:

```text
Recovered from Termux result files (callback-independent).
Termux internal err: -1
Exit code: 0
```

The user also observed that returning to Atlas from the background displayed the recovered result without manually pressing the recovery button.

### 3.3 Foreground execution followed by Atlas restart

The relevant log sequence for execution `284e1800-4ce4-4832-924e-c7f38363b667` is:

| Time (device log) | Event |
|---|---|
| 21:33:06.891 | Dispatch; `background=false`; unique result directory supplied |
| 21:33:06.968 | Activity user-leave hint |
| 21:33:07.837 | MainActivity stopped |
| 21:33:29.549 | Atlas process starts again; new MainActivity created |
| 21:33:29.706 | Completed execution recovered from SAF |

The foreground test command configured in the current prototype is:

```sh
sleep 12; echo Atlas_foreground_session_OK
```

No callback-receiver event for this execution appears in the supplied log. The result was nevertheless recovered from SAF after Atlas started again. The user reports that Force stop was used during this test. The log corroborates the app stop/restart and recovery sequence, but it does not independently record Android's Force stop action or prove the exact instant at which the command completed.

## 4. Findings

| Capability / scenario | Evidence-based outcome |
|---|---|
| Termux background command callback | Observed working |
| Parse stdout, stderr, shell exit code, Termux internal error separately | Observed working for recorded results |
| SAF selection and persisted folder access | Observed working |
| Unique result directory per execution | Observed working |
| Recover a completed result from Termux files | Observed working |
| Automatic recovery when Atlas resumes | Observed working |
| Recovery after Atlas process restart | Observed working |
| Recovery when no callback was recorded for the foreground execution | Observed working |
| Result delivery through callback after Force stop | Not established; no callback event was recorded for the foreground execution |
| Exact command completion time relative to Force stop | Not established by the log |
| Recovery of an execution that is still running when Atlas restarts | Not tested |
| Large outputs, concurrent commands, storage-provider variation, revoked SAF permission | Not validated |

## 5. Interpretation and limits

The strongest supported conclusion is that Termux result files, written to a per-execution directory and read by Atlas through SAF, provide a working recovery path that does not depend on the callback being observed by Atlas.

This does **not** establish that callback delivery is guaranteed, that every Android process-death mode behaves identically, or that this shared-storage path is the final architecture. The current prototype uses a narrowly scoped mapping from the selected primary-storage SAF tree to a filesystem path because Termux's result writer accepts a filesystem path. That coupling and its security implications remain subjects for architecture review.

The result-file path should therefore be treated as a validated prototype capability under the tested device/configuration, not yet as a final implementation decision.

## 6. Decision

- Keep callback and file recovery as two distinct result-delivery paths in the prototype.
- Preserve the unique execution ID and per-execution result directory.
- Record file recovery as **VALIDATED for the observed completed-result scenarios**.
- Keep broader lifecycle guarantees, in-flight recovery, large-output behavior, and final storage/transport choice open.

## 7. Evidence source

Device log: `Dropbox/Atlas prototype/Atlas log 14.txt` (provided 2026-10-30).  
The timing table above is transcribed from the log. The Force stop action is based on the user's report, not a log event.
