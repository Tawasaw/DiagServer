# DiagServer protocol, version 3

The live link between a robot running diaglib and a laptop dashboard (EclipseDashboard, or `nc` by hand;
DiagDashboard is retired). AdvantageScope reads the match log files and connects live over RLOG (below).
The robot side is `com.eclipse30618.ftc.diaglib.live.LiveServer`; its data comes from the OpMode's
`MatchLog` (`com.eclipse30618.ftc.diaglib.log`). Nothing is described in YAML: the channels and tunables
are whatever the running OpMode declared in code.

AdvantageScope connects to a second server on the same robot, fed from the same log: see
[AdvantageScope (RLOG)](#advantagescope-rlog).

Protocol version 2 (the YAML-schema `DiagServer`, `SchemaDiagBus`, diaglib 0.5 and earlier) was removed in
diaglib 1.0.0; see [Changes from version 2](#changes-from-version-2). A client tells them apart by
`protocol_version` in the reply to `HOWDY`.

## Contents

1. [Connection](#connection)
2. [Framing](#framing)
3. [Client to robot](#client-to-robot)
4. [Robot to client](#robot-to-client)
5. [DESCRIBE](#describe)
6. [DATA](#data)
7. [Events the log adds](#events-the-log-adds)
8. [Errors](#errors)
9. [Logs over the link](#logs-over-the-link)
10. [Slow clients](#slow-clients)
11. [Examples](#examples)
12. [Changes from version 2](#changes-from-version-2)
13. [AdvantageScope (RLOG)](#advantagescope-rlog)

## Connection

- **TCP port 5599** on the robot (a Control Hub's Wi-Fi address is normally `192.168.43.1`).
- **One server per robot app**, not per OpMode. It runs from app start while it is enabled, and every
  OpMode's `MatchLog` attaches to it while that log is open (INIT to STOP). Between OpModes the server
  keeps running and describes "no run".
- **Enabled with the "Enable DiagServer" OpMode and disabled with "Disable DiagServer"** (TeleOp list,
  group `diaglib`; pressing INIT is enough). The choice is saved in `/sdcard/FIRST/diaglib/settings.properties`
  and survives restarts. **The default is off**; keep it off for competition. The match log file is
  written either way.
- While the server is off there is no listener and every tunable is read-only.
- At most **8 clients** at once. A ninth gets `ERR busy too many clients` and is disconnected.
- The robot never disconnects a client except: too many clients, a client that stops reading replies
  (see [Slow clients](#slow-clients)), a file that cannot be read in the middle of `LOGDATA`, or the server
  being disabled. Clients may disconnect at any time.
- If port 5599 is in use (another program holds it), the server logs it, reports it in its status and
  tries again every 2 s. It never throws into robot code.

## Framing

- Both directions are **UTF-8 text lines ending in LF** (`\n`). The robot sends LF only; it accepts CRLF
  from clients (a trailing CR is removed).
- **One exception:** after a `LOGDATA <name> <size>` line the robot sends exactly `<size>` raw bytes, then
  line framing resumes. Nothing else is sent inside those bytes.
- A client line may be at most **4096 bytes** (not counting the LF). A longer line is discarded and answered
  with `ERR invalid line too long`.
- A command is its first word, **case-insensitive** (`howdy` works). Arguments are case-sensitive.
  Spaces and tabs (only those) around a line and around each argument are ignored; empty lines are
  ignored and get no reply. Bytes that aren't valid UTF-8 are read as U+FFFD.
- **Every other client line gets exactly one reply, in order:** `DESCRIBE`, `OK`, `ERR`, `LOGLIST`, `LOGDATA`
  or `PONG`. Robot pushes (`DATA`, `EVENT`, `TUNE`, `RUN`, `DESCRIBE`, `DROPPED`) can arrive between any two
  lines, never inside a `LOGDATA` payload.
- `DESCRIBE` is both the reply to `HOWDY` and a push. Treat it as state, not as a counted reply: keep the
  latest one. Revisions only increase on one connection.
- JSON is one line (no raw newlines), objects use the key order shown here, and strings are escaped
  (`\"`, `\\`, `\n`, `\r`, `\t`, other characters below U+0020 as `\u00XX`). Numbers that JSON can't hold
  (NaN, infinities) are `null`. Clients must ignore keys they don't know.

## Client to robot

| Command | Reply | Notes |
| --- | --- | --- |
| `HOWDY` | `DESCRIBE {json}` | Then the run's latest events (see [Connecting mid-run](#connecting-mid-run)), and starts the pushes (`EVENT`, `TUNE`, `RUN`, `DESCRIBE`) to this client. Send it first. |
| `SUB ALL [rate=N]` | `OK` | `DATA` with every channel, in `DESCRIBE` order. |
| `SUB name1,name2,... [rate=N]` | `OK` | `DATA` with these channels, in this order. |
| `SUB NONE` | `OK` | Stops `DATA`. |
| `SET name=value` | `OK`, or `ERR unknown`, `ERR invalid`, `ERR range`, `ERR readonly` | Changes a tunable (or sends a command). |
| `LOGS` | `LOGLIST [json]` | The robot's match logs. |
| `GETLOG name` | `LOGDATA name size` + `size` bytes, or `ERR invalid`, `ERR unknown`, `ERR io` | Downloads one log. |
| `DELLOG name` | `OK`, or `ERR invalid`, `ERR unknown`, `ERR busy`, `ERR io` | Deletes one finished log. |
| `PING [text]` | `PONG [text]` | Echoes the text (link check, round-trip time). |
| anything else | `ERR unknown <COMMAND>` | Includes the removed `HELLO`, `FIELDS` and `LISTCFG`. |

### SUB

```text
SUB ALL rate=50
SUB /Turret/AngleDeg,/Shot/RpmActual rate=20
SUB NONE
```

- `rate=N` is DATA lines per second, a whole number ≥ 1 (at most 9 digits). It is optional (default
  **20**) and must be the last word. Rates above `max_rate_hz` (from `DESCRIBE`, 100 by default) are
  lowered to it. The first `DATA` comes on the server's next tick (every 5 ms while a client of either
  server is connected, 50 ms while none is), then one every `1/N` s.
- `ALL` and `NONE` are case-insensitive; `*` means `ALL`.
- Names are separated by commas; spaces around a name are ignored. A name that isn't in the current log
  (yet) is allowed: its column is empty. A name can't contain a comma (use `SUB ALL` for such channels).
- A subscription lasts until the next `SUB` or the end of the connection, **across OpModes**: `SUB ALL`
  follows each new `DESCRIBE`, and a name list is matched again against each new log.
- Errors: `ERR invalid` for a missing list, an empty name, a `rate=` that isn't the last word, or a bad
  `rate` (`rate=0`, `rate=abc`, `rate=2.5`, `rate=-1`).
- No `DATA` is sent while no log is attached (`"run": null`).

### SET

```text
SET /Shooter/P=0.012
```

- The name is everything before the first `=` and the value everything after it, both trimmed.
- The value must be a plain decimal number: optional sign, digits with an optional point, optional
  exponent (`-1.5`, `.5`, `2e-3`). Not `NaN`, `Infinity`, hex, or a suffix like `1f`.
- Checked in this order:

| Reply | When |
| --- | --- |
| `ERR invalid` | No `=`, an empty name, or a value that isn't a plain decimal number |
| `ERR unknown` | No tunable of that name in the current `DESCRIBE` (including when no log is attached) |
| `ERR readonly` | Tuning is off (the log is closed, or the server is being turned off) |
| `ERR range` | Outside the tunable's `[min, max]` (inclusive) |
| `OK` | Applied |

- An accepted value goes through `MatchLog.Tunable.apply`: the OpMode's setter runs (on the server's
  thread, so tuned fields should be `volatile`), the value is written to the log, and the log gets a
  `Tune: <name> = <value> (was <old>)` event. Every client that sent `HOWDY`, including this one, then gets
  `TUNE <name>=<value>` and that `EVENT`, after this `OK`.

### Commands

A tunable with `"kind": "command"` (`MatchLog.command(...)`) is for values a client sends again and again:
a lab test's heartbeat, a jog speed, a motor power held while a button is down. `SET` works exactly as
above (the same checks, replies and order) and runs the OpMode's setter, but:

- the `SET` is **not** logged as a change and there is **no** `TUNE` and no `Tune:` event;
- the first `SET` logs the event `Command <name>: started` (pushed as `EVENT` like any event);
- once no `SET` has come for **1 s** the log gets `Command <name>: stopped` (checked on the robot's
  log thread about every 100 ms, so 1.0–1.1 s after the last `SET`; also at STOP if it is still running);
- the channel `<name>` (in `channels`, policy `max 1 Hz`) records the value at most once a second, and
  the last value before `stopped`.

So a client sending a heartbeat 10 times a second for a minute makes two events and about 60 values,
not 600 `Tune:` events. A command has no value until its first `SET`: `initial` is always `null` and
`value` is `null` until then (its `DATA` column is empty). To keep a command running, send it at least
twice a second.

## Robot to client

| Line | When |
| --- | --- |
| `DESCRIBE {json}` | Reply to `HOWDY`, and pushed whenever the description changes (new `revision`) |
| `DATA t,v1,v2,...` | At the subscribed rate, see [DATA](#data) |
| `EVENT t text` | Something logged on `/Events`: the OpMode's `log.event(tag, message)`, START, STOP, Tune, a command started or stopped, an SDK warning or error (see [Events the log adds](#events-the-log-adds)) |
| `TUNE name=value` | A tunable's value changed (a `SET` from any client, or the robot code itself via `Tunable.sync()`); never for a command |
| `RUN {"opMode":"...","phase":"..."}` | `/Robot/Phase` changed: `RUN` at START, `STOP` at the end, or a phase the code set with `log.phase(...)` |
| `DROPPED n` | This client missed `n` `DATA`/`EVENT` lines because it fell behind |
| `OK`, `ERR code text`, `LOGLIST`, `LOGDATA`, `PONG` | Replies |

- `EVENT`: `t` is the event's time in **microseconds since the log opened** (the WPILOG file's clock).
  `text` is `tag: message`, or just `tag` when the message is empty, exactly as on `/Events`, except that CR
  and LF become spaces.
- `TUNE`: the value is formatted like a DATA double (Java `Double.toString`: `0.012`, `1.0E-4`).
- `RUN`: JSON with `opMode` and `phase`. The phase at the moment of a `DESCRIBE` is in its `run.phase`.
- Pushes go only to clients that have sent `HOWDY`, except `DATA` (after `SUB`) and `DROPPED`.

### Connecting mid-run

Right after the `DESCRIBE` that answers `HOWDY`, the robot sends the attached log's **latest events, up to
200**, as ordinary `EVENT` lines with their original times, oldest first; then the live pushes follow. So a
dashboard that connects (or reconnects) in the middle of a run still sees START, the Tune changes and the
OpMode's events from before it came. Nothing marks them as old: they are the same lines a client connected
all along got.

- They belong to the log in that `DESCRIBE`; with `"run": null` there are none. The list is emptied when the
  log detaches and starts again with the next one.
- Every `HOWDY` sends them again, so a client that reconnects, or sends `HOWDY` twice, may see an event twice.
  An event's time and text identify it: drop an `EVENT` whose time and text you already have.
- Each event comes once from either the list or the live pushes, never both, on one connection after one
  `HOWDY`. They count against the client's queue like any `EVENT` (droppable, see [Slow clients](#slow-clients)).
- The robot loop does nothing extra: the server keeps the list on its own thread as it sends events out.

### When DESCRIBE is pushed

The description has a `revision` that goes up by one whenever any of these change:

- a log attaches (`MatchLog.open`) or detaches (`close()`, normally after STOP);
- the attached log declares channels or tunables (batched: pushed once the list has been unchanged for
  100 ms, at most 500 ms after the first change, so declaring 40 channels in INIT is one push);
- tuning is turned on or off;
- a camera tunnel starts or stops.

A change of a value (a tunable, the phase) does not change the revision: `TUNE` and `RUN` carry those.

## DESCRIBE

```json
{
  "protocol_version": 3,
  "diaglib": "1.0.0-dev",
  "revision": 7,
  "max_rate_hz": 100,
  "run": {
    "opMode": "Qual2 TeleOp",
    "alliance": "RED",
    "build": "b42",
    "phase": "INIT",
    "started": "2026-12-20T14:03:11.250-0800",
    "file": "2026_12_20__14_03_11__Qual2_TeleOp.wpilog",
    "mode": "TELEOP",
    "git": "77833d9ed75d",
    "robot.name": "Helios",
    "robot.aheadIn": "6.61"
  },
  "channels": [
    {"name": "/Robot/Phase", "type": "string", "unit": "", "group": "Robot", "policy": "on change"},
    {"name": "/Turret/AngleDeg", "type": "double", "unit": "deg", "group": "Turret", "policy": "every loop"},
    {"name": "/Init/Pinpoint/YawScalar", "type": "double", "unit": "", "group": "Init", "policy": "every loop", "decimals": 6},
    {"name": "/Shot/Ready", "type": "boolean", "unit": "", "group": "Shot", "policy": "on change"},
    {"name": "/Odometry/Robot", "type": "struct:Pose2d", "unit": "m", "group": "Odometry", "policy": "every loop"},
    {"name": "/Auto/Path", "type": "struct:Pose2d[]", "unit": "m", "group": "Auto", "policy": "on change"},
    {"name": "/Shooter/P", "type": "double", "unit": "", "group": "Shooter", "policy": "on change"},
    {"name": "/Lab/Heartbeat", "type": "double", "unit": "", "group": "Lab", "policy": "max 1 Hz"}
  ],
  "tunables": [
    {"name": "/Shooter/P", "kind": "number", "type": "double", "unit": "", "min": 0, "max": 1, "initial": 0.01, "value": 0.012, "readonly": false},
    {"name": "/Lab/Heartbeat", "kind": "command", "type": "double", "unit": "", "min": 0, "max": 1000000000, "initial": null, "value": null, "readonly": false}
  ],
  "cameras": [
    {"kind": "limelight", "preview_port": 5800, "record_port": 5802}
  ]
}
```

(Shown indented; on the wire it is one line after `DESCRIBE `.)

| Key | Meaning |
| --- | --- |
| `protocol_version` | `3` |
| `diaglib` | The library version on the robot (`MatchLog.VERSION`) |
| `revision` | Starts at 1 when the server starts; see [When DESCRIBE is pushed](#when-describe-is-pushed) |
| `max_rate_hz` | The highest `SUB` rate the robot sends |
| `run` | The attached log, or `null` between OpModes (then `channels` and `tunables` are empty) |
| `run.opMode` | The Driver Station name of the OpMode |
| `run.alliance`, `run.build` | From the OpMode's `RunInfo` (`""` if not given) |
| `run.mode` | `"AUTONOMOUS"` or `"TELEOP"` (the same as `/DriverStation/Autonomous` in the file); missing when unknown |
| other `run.*` keys | The rest of the log header's run information as strings, e.g. `git`, `tree`, `program`, and a robot outline: `robot.name`, `robot.aheadIn`, `robot.behindIn`, `robot.leftIn`, `robot.rightIn` (inches from the pose point to the outline ahead of / behind / left / right of the heading) |
| `run.phase` | `/Robot/Phase` now: `INIT`, `RUN`, `STOP` or the code's own |
| `run.started` | When the log opened (ISO 8601 with offset) |
| `run.file` | The log's file name, usable with `GETLOG` |
| `channels` | Every channel in declaration order, tunables included; this is the `SUB ALL` column order |
| `channels[].type` | The WPILOG type: `double`, `boolean`, `int64`, `string`, `struct:Pose2d` or `struct:Pose2d[]` |
| `channels[].unit` | Free text (`deg`, `in`, `m` for poses), `""` if none |
| `channels[].group` | The first part of the name (`/Turret/AngleDeg` is in `Turret`); `""` for a name with no `/` inside. Dashboards draw one chart per group by default |
| `channels[].policy` | When the file gets a value: `every loop`, `on change` or `max N Hz`. Live `DATA` is sampled regardless |
| `channels[].decimals` | Only when the OpMode set one (`.decimals(n)`): show the value with `n` digits after the point (0–15). A display hint; `DATA` and the file keep every digit. The same `decimals` is in the WPILOG entry's metadata JSON |
| `tunables` | The live-editable numbers and the commands, in declaration order (each is also in `channels`) |
| `tunables[].kind` | `number` (an ordinary tunable: every change logged and pushed as `TUNE`) or `command` (see [Commands](#commands)) |
| `tunables[].min`, `max` | Inclusive limits (`null` for an infinite limit) |
| `tunables[].initial` | The value when the OpMode declared it (its starting value: a dashboard's "reset"); `null` for a command |
| `tunables[].value` | The value when this `DESCRIBE` was made; later changes come as `TUNE` (`null` for a command before its first `SET`) |
| `tunables[].readonly` | `true` when `SET` would answer `ERR readonly` (grey the editor) |
| `cameras` | Camera tunnels running on the robot (`LimelightTunnelManager`); connect to those ports on the robot's address |

`/Events` is not a channel: events arrive as `EVENT`. `/Robot/SdkWarning` and `/Robot/SdkError` are ordinary
`string` channels, but the log declares them itself at the first SDK warning or error (a new `DESCRIBE`). The `/Metadata/*`, `/Logger/*`, `/DriverStation/*`
and `/SystemStats/*` entries of the file are not channels either (the phase and the run information cover
them live).

## DATA

```text
DATA 12873400,RUN,41.5,true,1.2192;0.6096;1.5707963267948966,0.012
```

- The first value is **`t`, the sampling time in microseconds since the log opened**: the same clock as the
  WPILOG file, so a live trace and the downloaded file line up.
- Then one value per subscribed channel: for `SUB ALL` in the order of the latest `DESCRIBE`'s `channels`,
  for a name list in the order given.
- Each value is that channel's **latest value** when the server's own thread samples it; the robot loop
  does no work for the live link. A slow loop gives repeated values; a fast loop gives values between
  samples that only the file has.

| Type | Format |
| --- | --- |
| `double` | Java `Double.toString`: `41.5`, `-0.25`, `1.0E-5`, `NaN`, `Infinity`, `-Infinity` |
| `boolean` | `true` or `false` |
| `int64` | Decimal, e.g. `-3` |
| `string` | The text with each `,` replaced by `;` and each CR or LF by a space |
| `struct:Pose2d` | `x;y;heading`: meters, meters, radians (counter-clockwise), each as a double |
| `struct:Pose2d[]` | The poses separated by `\|`, each `x;y;heading` as above: `1.0;0.0;0.5\|2.5;-1.0;3.14159`. One pose is just `x;y;heading`; an empty array is an empty field, like no value |
| any | Empty when the channel has no value yet or the name isn't in the current log |

Split a DATA line at commas: there are always exactly 1 + (number of columns) fields. A pose array is sent
whole in every `DATA` line (about 50 bytes per pose): subscribe to a long one at a low rate, or leave it out of
a fast `SUB`.

## Events the log adds

Besides the OpMode's own `log.event(tag, message)`, `/Events` (and so `EVENT`) gets:

| Text | When |
| --- | --- |
| `START` | The OpMode's START |
| `STOP: <totals>; <tunable> = <value>; ...` | At STOP: values, drops, queue peak, cost per value, each `number` tunable's final value |
| `Tune: <name> = <value> (was <old>)` | An accepted `SET` of a `number` tunable |
| `Command <name>: started`, `Command <name>: stopped` | See [Commands](#commands) |
| `SDK warning: <text>`, `SDK warning cleared` | The SDK's global warning (what the Driver Station shows in yellow) changed |
| `SDK error: <text>` | The SDK's global error (the Driver Station's red message) changed to a new text |

Numbers in these texts (`Tune`, `STOP`) are written without float noise (`MatchLog.format`): a value that is
exactly a `float`, or on the REV Hub's 16.16 fixed-point grid (multiples of 1/65536, how PIDF gains come
back), is the shortest decimal it stands for (`0.0500030517578125` is `0.05`, `12.199996948242188` is `12.2`);
any other double is its shortest round-trip form (`0.012`, `0.3333333333333333`); whole numbers have no
`.0` (`4500`); `NaN`, `Infinity`, `-Infinity`. The file and the `TUNE` line keep the exact value.

The SDK status is polled about once a second on the log's own background thread, never in the robot loop,
whether or not the live server is on, and once more at STOP. Its text is also on the channels
`/Robot/SdkWarning` and `/Robot/SdkError` (written when it changes, `""` when it clears; there is no
"SDK error cleared" event). **An OpMode crash is an SDK error**: an uncaught exception in the OpMode is
logged at STOP as `SDK error: User code threw an uncaught exception: <exception>`, the words the Driver Station
shows. (SDK 11.1 sends a crash to the Driver Station as a stack trace rather than as its global error, so
diaglib reads the exception from the stopped OpMode itself.)

## Errors

`ERR <code> <text>`: the code is one word from this list; the text after it is for people and may be
absent.

| Code | Meaning |
| --- | --- |
| `unknown` | Unknown command, tunable name or log file |
| `invalid` | Malformed: syntax, a bad number, a bad file name, a line too long |
| `range` | A `SET` value outside `[min, max]` |
| `readonly` | Tuning is off |
| `busy` | The log is still being recorded (`DELLOG`), or too many clients |
| `io` | The robot could not read or delete the file |

## Logs over the link

Logs are the files `MatchLog` writes in `/sdcard/FIRST/diaglib/logs`.

### LOGS

```text
LOGS
LOGLIST [{"name":"2026_12_20__14_03_11__Qual2_TeleOp.wpilog","size":1048576,"opMode":"Qual2 TeleOp","started":"2026-12-20T14:03:11.250-0800","recording":true}, ...]
```

- Every `*.wpilog` file in the folder (not in sub-folders) whose name `GETLOG` accepts, **newest first** (by
  name, which starts with the date and time).
- `size` is the length in bytes now. `opMode` and `started` come from the file's header (for a log opened
  in the last moment, whose header isn't saved yet, from the open log itself; `""` when the header can't
  be read). `recording` is `true` while a `MatchLog` is still writing the file.
- An empty or missing folder gives `LOGLIST []`.

### GETLOG

```text
GETLOG 2026_12_20__14_03_11__Qual2_TeleOp.wpilog
LOGDATA 2026_12_20__14_03_11__Qual2_TeleOp.wpilog 1048576
<exactly 1048576 bytes>
```

- `name` is a name from `LOGLIST`: a plain file name of at most 255 characters ending in `.wpilog`
  (lower case), with no `/`, `\`, `:`, NUL or other control character, not starting with `.`. Anything
  else is `ERR invalid` (so `../x.wpilog` and `/sdcard/x.wpilog` are refused). A valid name that isn't a
  regular file directly in the folder (including a link pointing out of it) is `ERR unknown`.
- `size` is the file's length when the command arrives. Exactly that many bytes follow. A file that is
  still recording is sent up to that length; its last record may be cut short (WPILOG readers stop at a
  partial record), and the rest is written to the file as usual.
- While the bytes are sent, the client's other lines wait in its queue (see [Slow clients](#slow-clients)).
- If the file can't be opened: `ERR io` instead of `LOGDATA`. If reading fails after `LOGDATA` was sent,
  the robot closes the connection (it can't keep the byte count).

### DELLOG

```text
DELLOG 2026_12_19__18_40_02__Qual2_Auto.wpilog
OK
```

The same name rules as `GETLOG`. `ERR busy` for a file still recording; `ERR io` if the delete fails.

## Slow clients

The robot loop never waits for the network:

- The OpMode's thread only hands events, tune changes and phase changes to the server through a bounded,
  lock-free queue (4096 lines; beyond that they are dropped and counted in the server's status). Values are
  never handed over: the server's thread reads each channel's latest value.
- Each client has its own queue of **1024 lines**. When it is full, new `DATA` and `EVENT` lines for that
  client are dropped and counted, and `DROPPED n` is sent once there is room again.
- Replies, `DESCRIBE`, `RUN` and `TUNE` are never dropped. A client whose queue reaches 2048 lines (it
  stopped reading) is disconnected.

## Examples

`>` is the client, `<` the robot.

Connecting during INIT, then START:

```text
> HOWDY
< DESCRIBE {"protocol_version":3,"diaglib":"1.0.0-dev","revision":3,"max_rate_hz":100,"run":{"opMode":"Qual2 TeleOp","alliance":"RED","build":"b42","phase":"INIT","started":"2026-12-20T14:03:11.250-0800","file":"2026_12_20__14_03_11__Qual2_TeleOp.wpilog"},"channels":[{"name":"/Robot/Phase","type":"string","unit":"","group":"Robot","policy":"on change"},{"name":"/Turret/AngleDeg","type":"double","unit":"deg","group":"Turret","policy":"every loop"},{"name":"/Shooter/P","type":"double","unit":"","group":"Shooter","policy":"on change"}],"tunables":[{"name":"/Shooter/P","kind":"number","type":"double","unit":"","min":0,"max":1,"initial":0.01,"value":0.01,"readonly":false}],"cameras":[]}
> SUB ALL rate=50
< OK
< DATA 2410000,INIT,0.0,0.01
< DATA 2430000,INIT,0.0,0.01
< RUN {"opMode":"Qual2 TeleOp","phase":"RUN"}
< EVENT 5120336 START
< DATA 5130000,RUN,3.5,0.01
```

Tuning:

```text
> SET /Shooter/P=0.012
< OK
< TUNE /Shooter/P=0.012
< EVENT 6002113 Tune: /Shooter/P = 0.012 (was 0.01)
> SET /Shooter/P=7
< ERR range /Shooter/P must be within [0.0, 1.0]
> SET /Shooter/Q=1
< ERR unknown /Shooter/Q
> SET /Shooter/P=fast
< ERR invalid not a number: fast
```

A command (a heartbeat every 100 ms, then nothing):

```text
> SET /Lab/Heartbeat=1
< OK
< EVENT 7000120 Command /Lab/Heartbeat: started
> SET /Lab/Heartbeat=2
< OK
> SET /Lab/Heartbeat=3
< OK
  (no more SETs)
< EVENT 8090332 Command /Lab/Heartbeat: stopped
```

Connecting in the middle of a run (the earlier events follow the `DESCRIBE`):

```text
> HOWDY
< DESCRIBE {"protocol_version":3,...,"run":{"opMode":"Qual2 TeleOp",...,"phase":"RUN",...},...}
< EVENT 5120336 START
< EVENT 6002113 Tune: /Shooter/P = 0.012 (was 0.01)
< EVENT 9310442 Support: pose reset in the audience-wall corner
  (from here on, live pushes)
< EVENT 9874001 Shot: 1
```

STOP, then the next OpMode (the subscription carries over):

```text
< RUN {"opMode":"Qual2 TeleOp","phase":"STOP"}
< EVENT 151200410 STOP: 40211 values, 0 dropped, queue peak 31, 1450 ns per value; /Shooter/P = 0.012
< DESCRIBE {"protocol_version":3,...,"revision":4,...,"run":null,"channels":[],"tunables":[],"cameras":[]}
< DESCRIBE {"protocol_version":3,...,"revision":5,...,"run":{"opMode":"Qual2 Auto",...},"channels":[...],...}
< DATA 1210000,INIT,...
```

Downloading the log just recorded:

```text
> LOGS
< LOGLIST [{"name":"2026_12_20__14_03_11__Qual2_TeleOp.wpilog","size":1203344,"opMode":"Qual2 TeleOp","started":"2026-12-20T14:03:11.250-0800","recording":false}]
> GETLOG 2026_12_20__14_03_11__Qual2_TeleOp.wpilog
< LOGDATA 2026_12_20__14_03_11__Qual2_TeleOp.wpilog 1203344
< (1203344 bytes)
> GETLOG ../../settings.properties
< ERR invalid not a log file name: ../../settings.properties
```

From a terminal: `nc 192.168.43.1 5599`, then type `HOWDY`.

## Changes from version 2

| Version 2 | Version 3 |
| --- | --- |
| One server per OpMode, from the YAML schema | One server per app, fed from the attached `MatchLog`; enabled by an OpMode, off by default |
| `DESCRIBE {protocol_version, max_rate_hz, fields, graphs, controls, cameras}` | `DESCRIBE {protocol_version, diaglib, revision, max_rate_hz, run, channels, tunables, cameras}` (tunables with `kind`, limits, `initial`, `value`); pushed again with a new `revision` |
| `HELLO`, `FIELDS`, `LISTCFG` | Removed (`ERR unknown`) |
| `DATA v1,v2,...` | `DATA t,v1,v2,...` with the robot time first |
| `SET` → `OK` / `ERR invalid` / `ERR no-config` / `ERR bad-format` | `OK` / `ERR unknown` / `ERR invalid` / `ERR range` / `ERR readonly`; accepted values are logged |
| Unknown `SUB` names were left out of `DATA` | They are kept as empty columns |
| — | `EVENT`, `TUNE`, `RUN`, `DROPPED` pushes; `LOGS`, `GETLOG`, `DELLOG`, `PING` |
| `registerDouble` controls only | Tunables, and commands for values sent again and again |
| — | Pose arrays (`struct:Pose2d[]`), SDK warning/error events |

## AdvantageScope (RLOG)

`com.eclipse30618.ftc.diaglib.live.RlogServer` sends the same attached log to AdvantageScope's live source
"RLOG Server" on **TCP 5800**, AdvantageScope's default, so it connects with its default settings (Robot
Address `192.168.43.1`, RLOG Server). 5800 is shared with the Limelight tunnel (`SharedPort`): a connection
whose first bytes are an HTTP method and a space (`GET `, `HEAD `, `POST `, `PUT `, `DELETE `, `OPTIONS `,
`PATCH `, `CONNECT `, `TRACE `) is relayed to the Limelight's 5800 (or answered `503` while no tunnel runs);
anything else, or 700 ms of silence, is RLOG's, which reads the sorted bytes as heartbeats. The Limelight web
UI's picture and dashboard previews (`DESCRIBE`'s `preview_port` 5800) keep working. Advanced: `rlog.port` in
`settings.properties` moves RLOG to a port of its own (AdvantageScope's `rlogPort` must then match). It is not
protocol 3: it is AdvantageKit's RLOG, revision 2, unchanged, so this document does not
describe its bytes. The references are AdvantageKit's `RLOG-SPEC.md` and `RLOGServer`/`RLOGEncoder`, and
AdvantageScope's `RLOGServerSource.ts`/`RLOGDecoder.ts`; `RlogEncoder` and the README's "AdvantageScope live
(RLOG)" section give the details. In short:

- Frames of a 4-byte big-endian length and that many bytes; an empty frame is a keepalive. The client sends
  a 4-byte heartbeat every 500 ms and is disconnected after 3 s without one.
- The first frame is the revision (2), a timestamp, every key (ID, name, WPILOG type) and every current value;
  then one frame of changes per cycle (50 Hz), and each event as its own cycle at its own time.
- Keys, types and times are the WPILOG file's (times in seconds since the log opened). Pose arrays are
  `struct:Pose2d[]`: the Pose2d structs back to back, at most 1365 poses (RLOG's 32767-byte value limit; a
  longer array is cut to whole poses). A command's value is sent once it has one.
- It shares the hub, the switch ("Enable DiagServer") and the no-loop-cost rule with protocol 3, and only
  sends: tunables are changed with `SET` here.
- A connection shows one log; at the next log the robot closes it and AdvantageScope reconnects.
