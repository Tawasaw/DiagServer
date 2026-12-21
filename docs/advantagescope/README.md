# AdvantageScope layouts

Layouts for diaglib's match logs (`.wpilog`) and its live RLOG view.

1. AdvantageScope: **File → Import Layout…** and pick a file from this folder.
2. **File → Open Log(s)…** and pick a `.wpilog` (or **File → Connect to Robot → RLOG Server** for live).

| Layout | Shows |
| --- | --- |
| `diaglib_example.json` | Line Graph: `/Arm/Power` (left), `/Robot/BatteryV` and `/Robot/LoopMs` (right, loop time hidden), `/Robot/Phase`, `/Arm/Mode` and `/Robot/SdkWarning` as stripes; 2D Field: `/Odometry/Robot` as the robot and `/Auto/Path` (a `Pose2d[]`) as a trajectory, on the `FTC:Evergreen` field. The keys are those of `examples/LoggedTeleOp.java` plus a pose and a path: replace them with your channels. |

Made from a layout exported by AdvantageScope 26.0.2. After changing it, save your own with
**File → Export Layout…**.
