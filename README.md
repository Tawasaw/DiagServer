# DiagServer

DiagServer is the robot-side diagnostics library for FTC robots. The published Android library is `diaglib`.

## Installation

Add Maven Central to the FTC project repositories (It is present by default by FTC SDK):

```gradle
repositories {
    google()
    mavenCentral()
}
```

Add the library dependency in `TeamCode/build.gradle`:

```gradle
dependencies {
    implementation "com.eclipse30618.ftc:diaglib:0.5.0"
}
```

Put your schema at `TeamCode/src/main/assets/configs/diag_schema.yaml`.
Gradle fetches the YAML parser as a dependency of `diaglib`. Both `.yaml` and
`.yml` work. Existing grouped JSON schemas and inline JSON still work.

Use the diagnostics bus from an OpMode:

```java
import com.eclipse30618.ftc.diaglib.DiagBus;
import com.eclipse30618.ftc.diaglib.SchemaDiagBus;

DiagBus diagBus = new SchemaDiagBus(hardwareMap, "configs/diag_schema.yaml");
diagBus.start();
final long runId = System.currentTimeMillis() / 1000L;

diagBus.begin();
diagBus.put("run_id", runId);
diagBus.put("robot_ts_ms", System.currentTimeMillis());
diagBus.put("front_left_power", frontLeft.getPower(), "%.3f");
diagBus.publish();
```

Live config setters are applied from the diagnostics socket thread. If the robot
loop reads the same values, store them in `volatile` fields, synchronized accessors,
or atomic holders.

## Project Layout

```text
diaglib/   Android library published as com.eclipse30618.ftc:diaglib
           log/ is the WPILOG match log (MatchLog)
           live/ is the live servers: protocol 3 (LiveServer) and AdvantageScope's RLOG (RlogServer)
docs/      protocol.md: the live protocol, every message
examples/  Copyable FTC OpMode examples
```

## Limelight recording tunnel

`LimelightTunnelManager.createDefault()` forwards Control Hub ports 5800
(annotated preview), 5801 (GUI), **5802 (raw MJPEG)**, 5805 (websocket),
and 5807 (HTTP API) to the USB camera at `172.29.0.1`. Raw-video forwarding
is available starting with **diaglib 0.1.3**. Start and close the manager
with the OpMode lifecycle as shown in [LimelightTest_diag.java](examples/LimelightTest_diag.java).
Port 5800 is shared with AdvantageScope's RLOG server (see
[AdvantageScope live](#advantagescope-live-rlog)); the Limelight web UI's
picture (5801) and dashboard previews on 5800 work as before.

Recording the raw stream (port 5802) over Wi-Fi now lives in the
30618-BIOBUZZ-QUAL2 repo: `tools/record_limelight.py` (see
`tools/LIMELIGHT_RECORDING.md` there); a preview can keep using 5800 at the
same time. DiagDashboard, which used to do this, is retired. Tunnels relay bytes on
background threads; FFmpeg and recording storage run on the laptop. Two
active streams consume additional USB/Wi-Fi bandwidth and Control Hub
resources. Measure robot loop timing and result age on the physical robot.
Starting the manager alone does not request camera frames: clients must connect.

## Grouped diagnostics schema

Each entry under `groups` defines a group and its `fields`. A group creates a
graph by default. Set `graph: false` to keep its fields in telemetry and CSV while
skipping the graph. The optional `title` labels the graph.

Field types default to `double` and units default to an empty string. Supported
types are `double`, `long`, and `string`. Use `{}` for a field with defaults
or `{ref: true}` to reuse a field defined in another group. Each field has one
definition, which may come after its references. Graph and series order follow
the order of groups and fields in the file. YAML mapping keys must be unique.
YAML aliases for mappings and lists are unsupported.

## Student examples

Copy the Java file to `TeamCode/src/main/java/org/firstinspires/ftc/teamcode/`
and its matching YAML file to `TeamCode/src/main/assets/configs/`.

Each example sets `run_id` once per OpMode and sends it with every telemetry
frame. Both dashboards use changes in `run_id` to start a new CSV and associate
camera recordings with the run. Keep it in the `metadata` group with
`graph: false` so it is logged without being plotted.

| OpMode | YAML schema | What to try |
| --- | --- | --- |
| [LedColorTest_diag.java](examples/LedColorTest_diag.java) | [led_color_test_diag.yaml](examples/led_color_test_diag.yaml) | Use `SchemaDiagBus` to publish LED position and tune it live. |
| [ExampleSchemaDiagService.java](examples/ExampleSchemaDiagService.java) | [diag_schema_example.yaml](examples/diag_schema_example.yaml) | Use `SchemaDiagService` to publish gamepad 1's left stick X position. |
| [ExampleDiagTelemetryWrapper.java](examples/ExampleDiagTelemetryWrapper.java) | [diag_schema_example.yaml](examples/diag_schema_example.yaml) | Use `DiagTelemetry` to send the same values to the Driver Station and to diagnostics. |
| [LimelightTest_diag.java](examples/LimelightTest_diag.java) | [limelight_test_diag.yaml](examples/limelight_test_diag.yaml) | Open the camera preview and graph Limelight target offsets. |

Build and install the robot app, select the OpMode, and press INIT, then START.
Connect the laptop to the robot Wi-Fi, open EclipseDashboard, and connect to
the robot IP on TCP port **5599**. EclipseDashboard loads the schema information
from the robot.

Laptop tools: **EclipseDashboard** is the dashboard, live (protocol 3, TCP 5599)
and for match logs. **AdvantageScope** opens the `.wpilog` files and shows the
robot live over [RLOG](#advantagescope-live-rlog). The Python DiagDashboard is
retired (its repo is archived).

### RGB LED live tuning

Configure the goBILDA RGB Indicator Light as a standard **Servo** named
**rgb_indicator** on its hub servo port. Select **LED Color Test Diag** in
**Student**. After START, change **diag_ledcolor** in the dashboard tuning
controls and watch the **ledcolor** graph. No gamepad is needed.

| Position | Color |
| --- | --- |
| 0.000 | Off |
| 0.278 | Red |
| 0.500 | Green (default) |
| 0.611 | Blue |
| 1.000 | White |

`registerDouble()` rejects values outside 0–1. `diag_ledcolor` is `volatile` because
the diagnostics connection thread changes it while the OpMode reads it. The loop
uses a local copy so the LED command and published value match. The graph shows
the commanded position. STOP closes diagnostics.

### Limelight camera preview and target offsets

Connect the Limelight 3A to the Control Hub over USB and name it **limelight**
in the FTC hardware configuration. Select a targeting pipeline in the
Limelight web UI. Select **Limelight Test Diag** in **Student** and press INIT.
Connect EclipseDashboard and open **Camera** for the preview. Press START to
see connection status and target detection. The horizontal and vertical
offsets appear when the camera reports a fresh, valid target.

## Dashboard discovery

This section is protocol version 2 (`DiagServer`, `SchemaDiagBus`); see
[Live server (protocol 3)](#live-server-protocol-3) for the new one.

Send `HOWDY` before subscribing. The reply is one `DESCRIBE ` line containing
JSON with protocol_version 2, max_rate_hz, fields in SUB ALL order, graphs,
registered controls, and cameras. Graph titles come from existing groups.
Groups with graph set to false still contribute telemetry fields. Controls
come from the running config registry. To advertise camera endpoints, pass
the OpMode's LimelightTunnelManager as the third argument to SchemaDiagBus.
Both ports use the diagnostics host. Legacy HELLO and FIELDS remain supported.

## Match log (WPILOG, new in 1.0.0, in progress)

`com.eclipse30618.ftc.diaglib.log.MatchLog` writes one WPILOG file per run, the format AdvantageScope opens. It needs no YAML: declaring a channel in code is what logs it. The robot loop only copies each value into a ring; a low-priority thread writes the file, saves every 250 ms and forces it onto storage every second.

```java
MatchLog log = MatchLog.open(this, RunInfo.of("RED", BuildInfo.ID));   // in INIT; closes itself after STOP
// NextFTC runs your OpMode inside its own: use MatchLog.open(RunInfo.of(...)), which finds the running one.
MatchLog.Number target = log.number("/Turret/TargetDeg", "deg");       // written every loop
MatchLog.Flag ready    = log.flag("/Shot/Ready");                      // written when it changes
MatchLog.Text mode     = log.text("/Shot/Mode");
MatchLog.Pose pose     = log.pose("/Odometry/Robot");                  // WPILib Pose2d, meters
MatchLog.Number range  = log.number("/Vision/RangeIn", "in", Policy.maxHz(20));
MatchLog.Poses path    = log.poses("/Auto/Path");                     // WPILib Pose2d[], written when it changes
MatchLog.Tunable p     = log.tunable("/Shooter/P", "", 0, 1, () -> shooterP, v -> shooterP = v);
MatchLog.Command beat  = log.command("/Lab/Heartbeat", "", 0, 1e9, v -> lastBeat = v);   // sent again and again

// every loop
target.set(turretDeg);
ready.set(aimed);
mode.set(shotMode.name());
pose.setInches(x, y, headingRad);
path.setInches(xs, ys, headings, count);                               // arrays are copied: reuse them
log.event("Support", "pose reset in the audience-wall corner");          // also copied to RobotLog
```

- Files: `/sdcard/FIRST/diaglib/logs/yyyy_MM_dd__HH_mm_ss__<OpMode>.wpilog`. The header holds the run information as JSON (also under `/Metadata/*`, which AdvantageScope shows in its Metadata tab). `/Robot/Phase` is INIT, RUN, STOP; `/Events` holds START, STOP and your events (open it in AdvantageScope's Console tab).
- AdvantageScope's own keys (AdvantageKit names), written by the log: `/DriverStation/Enabled` (false in INIT, true from RUN, false at STOP: AdvantageScope shades the enabled time on graphs), `/DriverStation/Autonomous` (true for an Autonomous OpMode, false for a TeleOp), `/DriverStation/AllianceStation` (Red 1–3 = 1–3, Blue 1–3 = 4–6, from `RunInfo`'s alliance: `RED` is Red 1, `Blue2` is Blue 2) and `/SystemStats/EpochTimeMicros` (wall-clock time at open, then once a second from the writer thread). The OpMode kind comes from the SDK's OpMode list (right under NextFTC too), else the class's `@Autonomous`/`@TeleOp`; set it yourself with `RunInfo.of(...).with(MatchLog.MODE, "AUTONOMOUS")` (or `"TELEOP"`). Without a kind or an alliance, that key is left out. These keys are not live channels.
- At STOP: `/Logger/Values`, `/Logger/Dropped`, `/Logger/QueuePeak`, `/Logger/PushNs` and a STOP event with the tunables' final values.
- Cost on a Control Hub: about 0.05 ms per loop for 30 values. Through a power cut it kept every sample; the CSV and text logs lost about 2.4 s.
- A full ring drops values and counts them; the loop never waits. Logging never throws into robot code (check `log.error()`), except when one name is declared twice with different types.
- Tunables are logged with every change. They can be changed only when `allowTuning(true)` is on: the live server turns it on for the log it shows while it is enabled, and off otherwise.
- **Commands** (`log.command(...)`) are tunables for values a dashboard or lab script sends again and again (a heartbeat, a jog speed). A `SET` runs the setter but is not logged or pushed one by one: the log gets `Command <name>: started` at the first, `Command <name>: stopped` after a quiet second, and the value on channel `<name>` at most once a second.
- **Pose arrays** (`log.poses(...)`, `struct:Pose2d[]`) hold a path, Auto targets or the tags a camera sees; `set(xs, ys, headings, count)` in meters or `setInches(...)`. Written when the contents change (`Policy.EVERY_LOOP` to write every call); AdvantageScope draws them on its field.
- **SDK warnings and errors**: about once a second, on the log's own thread and whether or not the live server is on, the log reads the SDK's global warning and error (what the Driver Station shows). Changes go to `/Robot/SdkWarning` and `/Robot/SdkError` (declared at the first one, `""` once clear) and to events `SDK warning: <text>`, `SDK warning cleared`, `SDK error: <text>`. An OpMode crash is logged as `SDK error: User code threw an uncaught exception: <exception>` at STOP.
- The writer's output is byte-for-byte identical to NextFTC's `WPILogWriter`. `diaglib/src/test/resources/golden/all-types.wpilog` is the reference file for readers. To regenerate it after an intended format change, run the tests with `-Ddiaglib.writeGolden=<folder>`.

Download logs with `adb pull /sdcard/FIRST/diaglib/logs ./logs`, or over Wi-Fi with the live server's `LOGS` and `GETLOG` (below).

## Live server (protocol 3)

`com.eclipse30618.ftc.diaglib.live.LiveServer` shows the running OpMode's `MatchLog` to dashboards on TCP **5599**: its channels and their latest values, its events, and its tunables, which dashboards can change. It also lists and sends the robot's match logs. The full protocol, every message and error, is in [docs/protocol.md](docs/protocol.md).

- **Nothing to add to TeamCode.** diaglib adds two OpModes to the TeleOp list, group `diaglib`: **Enable DiagServer** and **Disable DiagServer**. Select one and press INIT; telemetry shows the server's status. The choice is saved in `/sdcard/FIRST/diaglib/settings.properties` and applies again after a restart. **It is off until you enable it**: run Disable DiagServer before competition.
- **One server for the whole app.** Each OpMode's `MatchLog.open(...)` attaches its log while it is open (INIT to STOP), and the dashboard gets a new `DESCRIBE` with a higher `revision`. Between OpModes the server describes "no run" and keeps its clients and their subscriptions.
- **No YAML.** The channel list, units, groups (the first part of a name: `/Turret/AngleDeg` is in `Turret`) and tunables come from what the OpMode declared.
- **No cost in the loop.** The server's own low-priority thread reads each channel's latest value at the rate a client asked for (at most 100 per second). The OpMode only hands events, tune changes and phase changes to a bounded lock-free queue; a slow client loses `DATA` and `EVENT` lines (it is told how many with `DROPPED n`), never the robot.
- **Tuning.** While the server is on, `SET name=value` changes a tunable within its limits; the setter runs on the server's thread, so make the tuned field `volatile`. The value and a `Tune:` event go into the match log, and every dashboard gets `TUNE name=value`. `DESCRIBE` gives each tunable's `kind` (`number` or `command`) and its `initial` value (the value it was declared with, for a "reset"). A command's `SET` is answered the same way but is not pushed: only its started/stopped events are. While the server is off, tunables are read-only and there is no listener. The match log is written either way.
- **Logs over Wi-Fi.** `LOGS` lists `/sdcard/FIRST/diaglib/logs`, `GETLOG name` sends one file (a log still recording is sent up to its current size), `DELLOG name` deletes a finished one. Names that could reach outside the folder are refused.
- **Cameras.** A started `LimelightTunnelManager` is listed in `DESCRIBE` (`cameras`); the tunnels themselves are unchanged.
- **From code**, if you need it: `LiveServer.enabled()`, `LiveServer.setEnabled(on)`, and `LiveServer.get().status()` (for example `on: TCP 5599, 1 client, showing Qual2 TeleOp`). The same switch runs the [RLOG server](#advantagescope-live-rlog) for AdvantageScope; both are fed from one hub (`LiveServers.get()`).

Try it from a terminal on the robot's Wi-Fi: `nc 192.168.43.1 5599`, then type `HOWDY`, `SUB ALL rate=5`, `LOGS`.

The protocol-2 classes (`DiagServer`, `SchemaDiagBus`, `MatchCsvBus`) still work for now and use the same port. Only one server can hold 5599: while the live server is enabled, a protocol-2 OpMode can't listen (it doesn't fail, it just has no clients), and if a protocol-2 OpMode holds the port first, the live server waits and retries every 2 s (its status says so). Disable DiagServer to use the protocol-2 lab OpModes.

## AdvantageScope live (RLOG)

The same switch starts a second server for [AdvantageScope](https://docs.advantagescope.org): its live source **RLOG Server**, the stream AdvantageKit robots send. AdvantageScope then shows the running OpMode's `MatchLog` live, with the same keys, types and clock as the downloaded file: graphs, poses on the field, `/Events` in the Console tab, `/Metadata/*`, and the enabled time shaded.

1. Run **Enable DiagServer** once (it stays on, see above). Its telemetry shows `AdvantageScope (RLOG): on: TCP 5800 (shared with Limelight), 0 clients`.
2. In AdvantageScope's Preferences, set **Robot Address** to `192.168.43.1` (a Control Hub on its own Wi-Fi). Nothing else to change: the RLOG port is AdvantageScope's default, 5800.
3. **File → Connect to Robot → RLOG Server**. AdvantageScope remembers the choice: after that **Connect to Robot → Default** (Ctrl/Cmd+K) is enough.

**Port 5800 is shared with the Limelight tunnel.** The robot reads the first bytes of each connection to 5800: a complete HTTP method and a space (`GET `, `HEAD `, `POST `, `PUT `, `DELETE `, `OPTIONS `, `PATCH `, `CONNECT `, `TRACE `) goes to the Limelight's 5800 (its picture), anything else goes to RLOG, as does a connection that says nothing for 0.7 s (AdvantageScope sends its first heartbeat within half a second; a browser sends its request at once). The Limelight web UI's picture and EclipseDashboard's preview keep working while AdvantageScope is connected. Without a Diagnostics OpMode running the tunnel, a browser on 5800 gets the text "Limelight tunnel not active: start a Diagnostics OpMode"; with DiagServer disabled, AdvantageScope's connection is closed (it keeps retrying).

What to expect:

- **One view per OpMode.** A connection shows one log from its INIT. After STOP the finished run stays on screen (keepalives, no new values). At the next OpMode's INIT the robot closes the connection; AdvantageScope reconnects by itself within about a second and starts a fresh view at time 0, the new file's clock. Connecting between OpModes waits for the next INIT.
- **Times are the file's**: seconds since the log opened, so the live view and the downloaded `.wpilog` line up.
- **No cost in the loop**, as for protocol 3: the server's thread reads each channel's latest value 50 times a second and sends only what changed. Events are sent at their own time. A value set and reset between two samples is only in the file.
- **What is sent**: every channel (poses as `struct:Pose2d` and pose arrays as `struct:Pose2d[]`, with their `/.schema/struct:*` schemas, as AdvantageKit sends them; at most 1365 poses per array), tunables' values, `/Events`, `/Metadata/*`, `/DriverStation/Enabled`, `/DriverStation/Autonomous`, `/DriverStation/AllianceStation` and `/SystemStats/EpochTimeMicros` (once a second). Texts over 32767 bytes are cut (RLOG's limit). RLOG only sends: change tunables with a protocol-3 dashboard.
- **Several laptops**: up to 8 at once. A slow one loses frames, then gets the whole current state again; the robot never waits. A client that sends nothing for 3 s is disconnected (AdvantageScope sends a heartbeat every half second, and reconnects when its link drops).
- **Another port (advanced)**: `rlog.port=<port>` in `/sdcard/FIRST/diaglib/settings.properties` (then restart the robot app) puts RLOG on a port of its own, not shared; AdvantageScope then needs the same `rlogPort` in its `prefs.json` (its Preferences window has no field for it). This is also the way out if a future AdvantageScope ever sends something that looks like an HTTP method first. If the port is busy the server says so in its status and retries every 2 s; the protocol-3 server is not affected.
- **From code**: `RlogServer.get().status()` (for example `on: TCP 5800 (shared with Limelight), 1 client`).

## Match recording

Use `MatchCsvBus` to record locally on the Control Hub. It implements `DiagBus` and uses the same field schema as live diagnostics. Initialize the bus in INIT, publish values the robot loop already measured, and close it when the OpMode ends. This LinearOpMode example records at most ten samples per second. The caller controls the rate.

```java
try (MatchCsvBus bus = new MatchCsvBus(hardwareMap, "configs/diag_schema_example.yaml")) {
    waitForStart();
    if (isStopRequested()) return;
    bus.start();
    long nextSample = System.nanoTime();
    while (opModeIsActive()) {
        // Run the normal controls here.
        long now = System.nanoTime();
        if (now >= nextSample) {
            nextSample = now + 100_000_000L;
            if (bus.tryBegin()) {
                bus.put("left_stick_x", gamepad1.left_stick_x);
                bus.publish();
            }
        }
        idle();
    }
}
```

The producer timestamps each sample with a monotonic clock. A background thread formats numbers, escapes text and writes buffered CSV. The pool has 64 reusable rows. Call `tryBegin()` to skip collecting fields when all rows are busy. Use `put(name, doubleValue)` for unrounded numeric values. The formatted overload is still available. Check `queueDepth()`, `peakQueueDepth()`, `droppedSamples()` and `error()` for recording health. The writer flushes about every half second. Sampling, reading hardware and building rows still take loop time. This bus opens no listener and requires no laptop during play.

STOP requests a drain. The writer changes the file extension from `.part` to `.csv` after closing the file and logs the path and drop count under `MatchCsv`. To download completed runs over USB after play:

```sh
adb pull /sdcard/FIRST/match-logs ./match-logs
```

In Eclipse Dashboard choose **Open match CSV…**, select a finalized CSV, then press **Play** or drag **Position**.
