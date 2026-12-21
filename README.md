# diaglib

Match logs and live diagnostics for FTC robots. Declare what you want logged in your OpMode; diaglib writes
it to a **WPILOG** file on the Control Hub (the format [AdvantageScope](https://docs.advantagescope.org) opens)
on a background thread, and, when you switch it on, shows the same data **live** to EclipseDashboard and to
AdvantageScope over the robot's Wi-Fi. No YAML, no schema files, about 0.05 ms per loop.

- **Recorded**: one `.wpilog` per run in `/sdcard/FIRST/diaglib/logs`, kept through a power cut.
- **Live**: EclipseDashboard (protocol 3, TCP 5599: graphs, events, tunables you can edit) and AdvantageScope
  (its "RLOG Server" source on TCP 5800, shared with the Limelight tunnel). Off until you enable it.
- **Download** logs over Wi-Fi (`LOGS`, `GETLOG`, `DELLOG`) or with `adb pull`.
- Java 8, FTC SDK 11.1, BSD 3-Clause. Upgrading from 0.5 (the YAML bus)? See [CHANGELOG.md](CHANGELOG.md).

## Contents

1. [Quickstart](#quickstart)
2. [The match log](#the-match-log)
3. [What it costs](#what-it-costs)
4. [Live: Enable DiagServer](#live-enable-diagserver)
5. [EclipseDashboard (protocol 3)](#eclipsedashboard-protocol-3)
6. [AdvantageScope live (RLOG)](#advantagescope-live-rlog)
7. [AdvantageScope recorded (.wpilog)](#advantagescope-recorded-wpilog)
8. [Downloading logs](#downloading-logs)
9. [Limelight tunnel](#limelight-tunnel)
10. [Examples](#examples)
11. [Building and testing diaglib](#building-and-testing-diaglib)

## Quickstart

**1. Add the library** to `TeamCode/build.gradle` (Maven Central is already in the FTC project's
repositories):

```gradle
dependencies {
    implementation "com.eclipse30618.ftc:diaglib:1.0.0"
}
```

**2. Open a log in INIT, declare channels once, set them every loop:**

```java
import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;

@TeleOp(name = "My TeleOp")
public class MyTeleOp extends LinearOpMode {
    @Override public void runOpMode() {
        MatchLog log = MatchLog.open(this, RunInfo.of("RED", "build 12"));   // closes itself after STOP
        MatchLog.Number armPower = log.number("/Arm/Power", "");
        MatchLog.Flag   slow     = log.flag("/Drive/Slow");

        waitForStart();
        while (opModeIsActive()) {
            double p = -gamepad1.left_stick_y;
            arm.setPower(p);
            armPower.set(p);
            slow.set(gamepad1.left_bumper);
        }
    }
}
```

**3. Run it, then look at it.** Pull the logs (`adb pull /sdcard/FIRST/diaglib/logs ./logs`) and open a
`.wpilog` in AdvantageScope (**File → Open Log(s)…**) or EclipseDashboard. To watch it live, run the
**Enable DiagServer** OpMode once (see [Live](#live-enable-diagserver)).

## The match log

`com.eclipse30618.ftc.diaglib.log.MatchLog` writes one file per run, INIT to STOP. **Declaring a channel is
what logs it**: its name, type and unit go into the file, and your code holds a handle, so a misspelt name is
a compile error. The robot loop only copies each value into a ring of reused slots; a low-priority thread
writes the file, saves it every 250 ms and forces it onto storage every second.

### Channels

```java
MatchLog.Number target = log.number("/Turret/TargetDeg", "deg");            // a double
MatchLog.Flag   ready  = log.flag("/Shot/Ready");                           // a boolean
MatchLog.Int    step   = log.integer("/Auto/Step", "");                     // a whole number
MatchLog.Text   mode   = log.text("/Shot/Mode");                            // text: a mode, a state name
MatchLog.Pose   pose   = log.pose("/Odometry/Robot");                       // a WPILib Pose2d (meters, radians)
MatchLog.Poses  path   = log.poses("/Auto/Path");                           // a WPILib Pose2d[]

target.set(turretDeg);
ready.set(aimed);
step.set(stepIndex);
mode.set(shotMode.name());            // an enum's name() costs nothing: the same String every time
pose.setInches(x, y, headingRad);     // FTC/Pedro inches, stored in meters; pose.set(xM, yM, headingRad)
path.setInches(xs, ys, headings, n);  // the first n of three arrays; copied, so reuse your arrays
log.event("Support", "pose reset in the audience-wall corner");   // on /Events, also copied to RobotLog
```

| Method | Handle | WPILOG type | Default policy |
| --- | --- | --- | --- |
| `number(name, unit)` | `MatchLog.Number` | `double` | every loop |
| `flag(name)` | `MatchLog.Flag` | `boolean` | on change |
| `integer(name, unit)` | `MatchLog.Int` | `int64` | on change |
| `text(name)` | `MatchLog.Text` | `string` | on change |
| `pose(name)` | `MatchLog.Pose` | `struct:Pose2d` | every loop |
| `poses(name)` | `MatchLog.Poses` | `struct:Pose2d[]` | on change (the contents) |
| `tunable(name, unit, min, max, getter, setter)` | `MatchLog.Tunable` | `double` | on change |
| `command(name, unit, min, max, setter)` | `MatchLog.Command` | `double` | at most once a second |

- **Names** are paths: the first part is the group (`/Turret/TargetDeg` is in `Turret`); dashboards draw one
  chart per group by default. Declaring the same name twice gives the same handle; declaring it with another
  type throws (the only thing that does).
- **Policies** say when a `set()` writes to the file; the latest value is always kept for the live view.
  Pass one as the last argument: `Policy.EVERY_LOOP`, `Policy.ON_CHANGE` (the first call always writes), or
  `Policy.maxHz(n)` (at most n writes a second; keep calling `set()` every loop and the latest gets written).
  Example: `log.number("/Vision/RangeIn", "in", Policy.maxHz(20))`.
- **Decimals** (optional, a display hint): `log.number("/Init/Pinpoint/YawScalar", "").decimals(6)` asks
  dashboards to show 6 digits after the point. It returns the handle, so chain it onto the declaration; values
  are still logged in full. Numbers, poses, pose arrays, tunables and commands have it (0 to 15). It goes into
  the entry's metadata (`{"unit":"","policy":"every loop","decimals":6}`) and the live `DESCRIBE`. Call it right
  where you declare the channel: the start record then carries it; later, the file gets a WPILOG set-metadata
  record instead.
- **Poses** are WPILib's `Pose2d` struct, AdvantageScope's convention: x and y in meters, heading in radians
  counter-clockwise. A pose array (`struct:Pose2d[]`) is the structs back to back; use it for a planned path,
  Auto targets or the tags a camera sees. AdvantageScope draws both on its 2D and 3D fields.
- **Events** (`log.event(tag, message)`) go to `/Events` as `tag: message`: AdvantageScope's Console tab.

### Tunables

```java
private volatile double shooterP = 0.012;        // the live server's thread writes it: volatile
...
log.tunable("/Shooter/P", "", 0, 1, () -> shooterP, v -> shooterP = v);
```

A tunable is a number a dashboard may change while the OpMode runs, within `[min, max]`. Its starting value
and every change are logged (each change also as a `Tune: /Shooter/P = 0.015 (was 0.012)` event), and the
final values are listed in the STOP event. Event text writes numbers without float noise
(`MatchLog.format(v)`: `0.05`, not 0.0500030517578125; `4500`, not 4500.0); the file keeps the exact value. Changes are accepted only while the live server is enabled; with
it off, tunables are read-only. Nothing is saved: write the values you like back into your code. If your code
changes the value itself, call `tunable.sync()` to log it.

### Commands

```java
private volatile double jogPower;
...
MatchLog.Command jog = log.command("/Arm/JogPower", "", -0.5, 0.5, v -> jogPower = v);
...
double p = jog.active() ? jogPower : gamepadPower;      // active(): a SET came in the last second
```

A command is a tunable for values a dashboard or lab script sends **again and again**: a heartbeat, a jog
speed, a power held while a key is down. It is changed the same way (same limits, same replies), but a
`SET` is not logged or pushed one by one. The log gets `Command /Arm/JogPower: started` at the first `SET`,
`Command /Arm/JogPower: stopped` once none has come for 1 s (checked off the robot loop), and the value at
most once a second. `active()` makes a dead-man switch: when the sender stops, the robot goes back to normal.

### What the log writes by itself

| Key | What |
| --- | --- |
| `/Robot/Phase` | `INIT`, `RUN` at START, `STOP` at the end (or your own with `log.phase(...)`) |
| `/Events` | START, STOP (with totals and the tunables' final values), Tune, command and SDK events, and yours |
| `/Metadata/*` | The run information: OpMode, start time, diaglib version, and your `RunInfo` (alliance, build, anything you add with `.with(key, value)`); also the file's header as JSON |
| `/DriverStation/Enabled`, `/DriverStation/Autonomous`, `/DriverStation/AllianceStation`, `/SystemStats/EpochTimeMicros` | AdvantageKit's keys: AdvantageScope shades the enabled time, colors the alliance and shows wall-clock time. The OpMode kind comes from the SDK (or `RunInfo.of(...).with(MatchLog.MODE, "AUTONOMOUS")`); the station from the alliance (`RED` is Red 1, `Blue2` Blue 2) |
| `/Robot/SdkWarning`, `/Robot/SdkError` | The SDK's global warning and error (what the Driver Station shows), polled about once a second off the loop; declared at the first one, `""` once clear. Also events `SDK warning: <text>`, `SDK warning cleared`, `SDK error: <text>`. **An OpMode crash** is logged at STOP as `SDK error: User code threw an uncaught exception: <exception>` |
| `/Logger/Values`, `/Logger/Dropped`, `/Logger/QueuePeak`, `/Logger/PushNs` | At STOP: the log's own health |

### Files and rules

- Files: `/sdcard/FIRST/diaglib/logs/yyyy_MM_dd__HH_mm_ss__<OpMode>.wpilog`, about 1 MB per match. Nothing is
  deleted automatically.
- **Nothing throws into robot code** except declaring a name twice with different types. If storage fails,
  logging stops and `log.error()` says why. A full ring (16,384 values) drops values and counts them
  (`/Logger/Dropped`); the loop never waits.
- `MatchLog.open(this, info)` hooks the OpMode: RUN at START, closed after STOP. Call `log.close()` yourself if
  you want it closed sooner (it is safe to call twice).
- **NextFTC** (and other frameworks that run your code inside their own OpMode): use
  `MatchLog.open(RunInfo.of(...))`, which finds the OpMode the SDK is running and hooks it the same way.
- The writer's bytes are identical to WPILib's format and NextFTC's `WPILogWriter`;
  `diaglib/src/test/resources/golden/all-types.wpilog` is a reference file for readers.

## What it costs

Measured on a Control Hub (team 30618, 2026-12-19/20; three benchmark runs on two Hubs, then TeleOp):

| Logging path, 30 values per call | Cost of one call (p95) |
| --- | ---: |
| **diaglib `MatchLog`** (background writer) | **0.045–0.06 ms** |
| diaglib 0.5 `MatchCsvBus` (CSV, background writer) | 0.5–1.4 ms |
| NextFTC's WPILOG (encodes in the loop) | 1.2–5.7 ms |
| NextFTC `Telemetry` topics feeding a background writer | 1.4–2.2 ms |
| SDK `RobotLog` with `String.format` | 1.8–3.0 ms |
| A text log file with `String.format` | 2.2–3.7 ms |

- In a real TeleOp (about 25 values per loop) the match log made no measurable difference: robot still,
  mean loop 6.29 ms without and 6.30 ms with it; 0 values dropped out of 100,000+; queue peak 81 of 16,384.
  No extra CPU, and garbage collection never blocked the loop.
- **Power cut while logging at 50 Hz**: the match log kept every sample (6 more than the SDK's own log);
  NextFTC's WPILOG lost about 1.2 s, a text log and the 0.5 CSV about 2.4 s. Forcing the file onto storage
  every second is what makes the difference.

## Live: Enable DiagServer

diaglib adds two OpModes to the TeleOp list, group `diaglib`: **Enable DiagServer** and **Disable DiagServer**.
Select one and press INIT; telemetry shows the servers' status. The choice is saved in
`/sdcard/FIRST/diaglib/settings.properties` and applies after a restart. **It is off until you enable it. Run
Disable DiagServer before competition.** The match log is written either way.

- **One server for the whole app**, not per OpMode. Each OpMode's `MatchLog` attaches while it is open (INIT
  to STOP); between OpModes the server describes "no run" and keeps its clients.
- **No cost in the loop.** The servers' own low-priority thread reads each channel's latest value at the
  rate a client asked for. The OpMode only hands events, tune changes and phase changes to a bounded
  lock-free queue; a slow client loses data, never the robot.
- **Connect any time.** A dashboard that connects in the middle of a run gets the run's latest 200 events
  right after `DESCRIBE`, so it still shows START, the Tune changes and your events from before it came.
- **From code**, if you need it: `LiveServer.enabled()`, `LiveServer.setEnabled(on)`,
  `LiveServer.get().status()` and `RlogServer.get().status()`.

## EclipseDashboard (protocol 3)

EclipseDashboard connects to the robot (a Control Hub is `192.168.43.1`) on TCP **5599**. It gets the channel
list, units, groups and tunables from what the OpMode declared, graphs the values, shows the events and the
phase, and edits tunables (`SET`). The protocol is plain text lines, documented message by message in
[docs/protocol.md](docs/protocol.md); try it from a terminal: `nc 192.168.43.1 5599`, then `HOWDY`,
`SUB ALL rate=5`, `LOGS`.

- **Tuning**: `SET name=value` within the limits; the setter runs on the server's thread (make the field
  `volatile`). Every dashboard gets `TUNE name=value`. `DESCRIBE` gives each tunable's `kind` (`number` or
  `command`) and its `initial` value, for a "reset" button. A command's `SET`s are not pushed, only its
  started/stopped events.
- **Cameras**: a started `LimelightTunnelManager` is listed in `DESCRIBE` (`cameras`).
- EclipseDashboard opens the downloaded `.wpilog` files too (since its v0.3.0); its live protocol-3 view is
  new with diaglib 1.0. Any client can speak the protocol: it is meant to be read by people and scripts.

## AdvantageScope live (RLOG)

The same switch starts AdvantageScope's live source, **RLOG Server** (the stream AdvantageKit robots send):
graphs, poses on the field, `/Events` in the Console tab, `/Metadata/*`, the enabled time shaded, with the
same keys, types and clock as the file.

1. Run **Enable DiagServer** once (it stays on). Its telemetry shows `AdvantageScope (RLOG): on: TCP 5800
   (shared with Limelight), 0 clients`.
2. In AdvantageScope's Preferences, set **Robot Address** to `192.168.43.1`. Nothing else: the RLOG port is
   AdvantageScope's default, 5800.
3. **File → Connect to Robot → RLOG Server**. After that, **Connect to Robot → Default** (Ctrl/Cmd+K).

- **One view per OpMode.** A connection shows one log from its INIT; after STOP the finished run stays on
  screen. At the next OpMode's INIT the robot closes the connection; AdvantageScope reconnects by itself and
  starts a fresh view at time 0, the new file's clock.
- **Times are the file's** (seconds since the log opened), so the live view and the downloaded file line up.
- Sent 50 times a second, only what changed; events at their own time. A value set and reset between two
  samples is only in the file. Poses as `struct:Pose2d`, pose arrays as `struct:Pose2d[]` (at most 1365 poses),
  with their `/.schema/struct:*` schemas. Texts over 32,767 bytes are cut (RLOG's limit). RLOG only sends:
  change tunables from EclipseDashboard.
- Up to 8 laptops; a slow one loses frames, then gets the whole state again. A client silent for 3 s is
  disconnected (AdvantageScope sends a heartbeat every half second).
- **Port 5800 is shared with the Limelight tunnel**: a connection that starts with an HTTP method (`GET `,
  `POST `, ...) goes to the Limelight's 5800 (its picture), anything else, or silence for 0.7 s, to RLOG. The
  Limelight web UI and dashboard previews keep working while AdvantageScope is connected.
- **Another port (advanced)**: `rlog.port=<port>` in `settings.properties` (restart the robot app) gives RLOG a
  port of its own; AdvantageScope then needs the same `rlogPort` in its `prefs.json`.

## AdvantageScope recorded (.wpilog)

**File → Open Log(s)…** and pick a `.wpilog`. Every channel is in the sidebar under its path; `/Events` opens
in the Console tab, `/Metadata` in the Metadata tab, poses in the 2D/3D Field tabs.

[docs/advantagescope/diaglib_example.json](docs/advantagescope/diaglib_example.json) is a layout to start from
(**File → Import Layout…**): a Line Graph of the [LoggedTeleOp](examples/LoggedTeleOp.java) example's channels
(arm power, battery, loop time; phase, mode and SDK warning as stripes) and a 2D Field with `/Odometry/Robot`
and `/Auto/Path`. Change the keys to your own, then **File → Export Layout…** to keep it.

## Downloading logs

- **USB**: `adb pull /sdcard/FIRST/diaglib/logs ./logs`.
- **Wi-Fi**, with the live server enabled: `LOGS` lists the files (newest first, with size, OpMode, start
  time and whether it is still recording), `GETLOG <name>` sends one (a log still recording is sent up to
  its current size), `DELLOG <name>` deletes a finished one. Names that could reach outside the folder are
  refused. See [docs/protocol.md](docs/protocol.md#logs-over-the-link).

## Limelight tunnel

`LimelightTunnelManager.createDefault()` forwards Control Hub ports 5800 (annotated preview), 5801 (web UI),
5802 (raw MJPEG), 5805 (websocket) and 5807 (HTTP API) to a Limelight 3A on USB (`172.29.0.1`), so the
Limelight web UI and dashboard previews work over the robot's Wi-Fi. Start it in INIT and close it at the end,
as in [LimelightTest.java](examples/LimelightTest.java). While it runs, the live server lists it in `DESCRIBE`.

Tunnels relay bytes on background threads; starting the manager doesn't request frames by itself (clients
must connect). A preview and a recording on 5802 at once use more USB/Wi-Fi bandwidth: check loop time and
result age on the robot. Without a running tunnel, a browser on 5800 gets "Limelight tunnel not active".

## Examples

Copy a file into `TeamCode/src/main/java/org/firstinspires/ftc/teamcode/`; no other file is needed.

| OpMode | What it shows |
| --- | --- |
| [LedColorTest.java](examples/LedColorTest.java) | A tunable: a goBILDA RGB light's color changed from the dashboard |
| [LimelightTest.java](examples/LimelightTest.java) | The Limelight tunnels and target offsets as channels; a pipeline tunable |
| [LoggedTeleOp.java](examples/LoggedTeleOp.java) | Channels of each kind and policy, an event, and a command used as a dead-man jog |

## Building and testing diaglib

```text
diaglib/   the Android library, com.eclipse30618.ftc:diaglib
           log/   the match log: MatchLog, Policy, RunInfo, the WPILOG writer
           live/  the live servers: protocol 3 (LiveServer), RLOG (RlogServer), the shared 5800 (SharedPort)
docs/      protocol.md (the live protocol), RELEASE.md, advantagescope/ (layouts)
examples/  copyable OpModes
```

`./gradlew :diaglib:testDebugUnitTest` runs the unit tests (host JVM; the socket tests need local sockets).
Releasing: [docs/RELEASE.md](docs/RELEASE.md). Changes: [CHANGELOG.md](CHANGELOG.md). License: BSD 3-Clause
([LICENSE](LICENSE)).
