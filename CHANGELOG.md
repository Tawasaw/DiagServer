# Changelog

All notable changes to diaglib (`com.eclipse30618.ftc:diaglib`).

## 1.0.0 (not released yet)

A new library under the same name: a WPILOG match log declared in code, and live servers fed from it. The
YAML-schema bus of 0.5 and protocol version 2 are gone.

### Added

- **`MatchLog`** (`com.eclipse30618.ftc.diaglib.log`): one `.wpilog` per run in `/sdcard/FIRST/diaglib/logs`,
  written on a background thread (about 0.05 ms per loop for 30 values; every sample kept through a power cut).
  Channels: `number`, `flag`, `integer`, `text`, `pose` (`struct:Pose2d`), `poses` (`struct:Pose2d[]`), with
  `Policy.EVERY_LOOP`, `Policy.ON_CHANGE` or `Policy.maxHz(n)`; events; `RunInfo` run information in the file
  header and `/Metadata/*`; `/Robot/Phase`; AdvantageKit's `/DriverStation/*` and `/SystemStats/EpochTimeMicros`
  keys; `/Logger/*` totals at STOP. `MatchLog.open(RunInfo)` for NextFTC.
- **Display precision**: `decimals(n)` on numbers, poses, pose arrays, tunables and commands
  (`log.number("/Init/Pinpoint/YawScalar", "").decimals(6)`), a hint in the entry's metadata (`"decimals":6`)
  and in `DESCRIBE`'s `channels[]`; values are logged in full.
- **`MatchLog.format(double)`**: numbers in event text (`Tune`, the STOP summary) without float noise:
  floats and the REV Hub's 16.16 fixed-point values as the decimal they stand for (`0.05`, `12.2`), other
  doubles as their shortest round-trip form, whole numbers without `.0`.
- **Tunables** (`log.tunable(...)`): live-editable numbers with limits, every change logged; `initial` (the
  declared value) and `kind` in `DESCRIBE`.
- **Commands** (`log.command(...)`): for values sent again and again (heartbeats, jogging); logged as
  started/stopped events and at most one value a second, not one `Tune` event per `SET`.
- **SDK warnings and errors** polled about once a second off the loop: `/Robot/SdkWarning`, `/Robot/SdkError`
  and `SDK warning: ...` / `SDK warning cleared` / `SDK error: ...` events; an OpMode crash is logged as
  `SDK error: User code threw an uncaught exception: ...`.
- **Live server, protocol 3** (`LiveServer`, TCP 5599): one per app, switched by the **Enable DiagServer** and
  **Disable DiagServer** OpModes (remembered, **off by default**). `DESCRIBE` with a revision, `SUB`, `SET`,
  `EVENT`/`TUNE`/`RUN`/`DROPPED` pushes, `LOGS`/`GETLOG`/`DELLOG` to download and delete logs, `PING`.
  See [docs/protocol.md](docs/protocol.md).
- **Events for late clients**: after the `DESCRIBE` that answers `HOWDY`, the attached log's latest 200 events
  as ordinary `EVENT` lines with their original times, so a dashboard that connects mid-run sees what came
  before (a reconnect may repeat an event; time and text identify it). Kept on the server's thread.
- **AdvantageScope live** (`RlogServer`): AdvantageKit's RLOG on TCP 5800, AdvantageScope's default, shared
  with the Limelight tunnel's 5800 (`SharedPort`).
- An AdvantageScope layout template, [docs/advantagescope/](docs/advantagescope/).

### Removed (breaking)

- The protocol-2 server `DiagServer` and the schema bus: `SchemaDiagBus`, `SchemaDiagService`, `DiagSchema`,
  `SchemaField`, `FieldCatalog`, `DiagBus`, `DiagPublisher`, `DiagConfigurable`, `DiagSnapshot`,
  `DiagSnapshotBuilder`, `DiagTelemetry`, `ConfigRegistry`, `LiveDiagConfigRegistry`, `NoopDiagBus`.
- `MatchCsvBus` and the match CSV files (`/sdcard/FIRST/match-logs`): the match log replaces them.
- YAML/JSON schema files (`configs/*.yaml`) and the SnakeYAML dependency.
- Protocol version 2 (`HELLO`, `FIELDS`, `LISTCFG`, `DATA` without a time); see
  [Changes from version 2](docs/protocol.md#changes-from-version-2).

### Unchanged

- `LimelightTunnelManager` / `LimelightTunnel` (ports 5800–5807; 5800 is now shared with RLOG, HTTP clients
  still reach the camera). A started manager is listed in `DESCRIBE`'s `cameras` by itself: it is no longer
  passed to a bus.
- `RobotVitals` (battery and hub readings).

### Migrating from 0.5

1. Change the dependency to `com.eclipse30618.ftc:diaglib:1.0.0` and delete your `assets/configs/*.yaml`.
2. Replace the bus with a log opened in INIT. There is no `start()`, `begin()`/`publish()`, `run_id` or
   `close()` to call (the log closes itself after STOP; a new file per run replaces `run_id`):

   | 0.5 | 1.0 |
   | --- | --- |
   | `DiagBus bus = new SchemaDiagBus(hardwareMap, "configs/x.yaml"); bus.start();` | `MatchLog log = MatchLog.open(this, RunInfo.of(alliance, build));` |
   | a field `left_stick_x` in the YAML group `drive` | `MatchLog.Number stick = log.number("/Drive/LeftStickX", "");` once |
   | `bus.begin(); bus.put("left_stick_x", v); bus.publish();` | `stick.set(v);` every loop |
   | `type: long` / `type: string` fields | `log.integer(...)`, `log.flag(...)`, `log.text(...)` |
   | `bus.config().registerDouble("kP", () -> kP, v -> kP = v, 0, 1)` | `log.tunable("/Shooter/kP", "", 0, 1, () -> kP, v -> kP = v)` |
   | a control the laptop sends repeatedly | `log.command("/Lab/Heartbeat", "", min, max, v -> ...)` |
   | `new MatchCsvBus(hardwareMap, "configs/x.yaml")`, `adb pull /sdcard/FIRST/match-logs` | nothing extra: every log is a file; `adb pull /sdcard/FIRST/diaglib/logs` or `GETLOG` |
   | `DiagTelemetry` (Driver Station and dashboard at once) | keep `telemetry` for the Driver Station; set the channels separately |
   | `new SchemaDiagBus(hardwareMap, yaml, tunnels)` | `tunnels.start()`: the live server lists it by itself |
   | `graph:` and `title:` in the YAML | none in code: dashboards chart one group per channel prefix; save layouts in the viewer |

3. Run **Enable DiagServer** once to use the live view (it is off by default, and stays as you set it), and
   **Disable DiagServer** before competition. The match log is written either way.
4. Dashboards: protocol-2 clients (DiagDashboard, retired) do not work with 1.0; use EclipseDashboard or
   AdvantageScope. A client tells the protocols apart by `protocol_version` in the reply to `HOWDY`.

## 0.5.0 (2026-12-15)

- `MatchCsvBus`: buffered match CSV recording on the Control Hub.

## 0.4.0 (2026-11-23)

- YAML schemas (SnakeYAML).

## 0.3.0

- `HOWDY` / `DESCRIBE`: dashboard layouts and capabilities.

## 0.2.0

- The grouped diagnostics schema.

## 0.1.0 – 0.1.3

- First release on Maven Central: the protocol-2 `DiagServer`, the schema bus, the Limelight tunnels (raw
  MJPEG on 5802 from 0.1.3).
