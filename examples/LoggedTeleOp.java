package org.firstinspires.ftc.teamcode;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.Policy;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;
import com.qualcomm.robotcore.hardware.DcMotor;
import com.qualcomm.robotcore.hardware.VoltageSensor;

/**
 * A minimal TeleOp with a match log: one arm motor (named "arm") on gamepad 1's left stick, the battery, the
 * loop time, a mode, and an event. Open the {@code .wpilog} in AdvantageScope or EclipseDashboard after the
 * run, or watch it live with "Enable DiagServer".
 *
 * <p>{@code /Arm/JogPower} is a <i>command</i>: a lab script or the dashboard sends it again and again
 * (at least twice a second) to drive the arm without a gamepad. When the sending stops, the command stops
 * ({@code active()} turns false a second later) and the arm goes back to the gamepad: a dead-man switch. The
 * log gets "started" and "stopped" events and the jog power once a second, not every {@code SET}.
 */
@TeleOp(name = "Logged TeleOp", group = "diaglib examples")
public class LoggedTeleOp extends LinearOpMode {
    private volatile double jogPower;

    @Override
    public void runOpMode() {
        DcMotor arm = hardwareMap.get(DcMotor.class, "arm");
        VoltageSensor battery = hardwareMap.voltageSensor.iterator().next();

        MatchLog log = MatchLog.open(this, RunInfo.of("RED", "example").with("driver", "Sam"));
        MatchLog.Number power = log.number("/Arm/Power", "");                       // every loop
        MatchLog.Int ticks = log.integer("/Arm/Ticks", "ticks", Policy.EVERY_LOOP);
        MatchLog.Number volts = log.number("/Robot/BatteryV", "V", Policy.maxHz(10)); // at most 10 a second
        MatchLog.Number loopMs = log.number("/Robot/LoopMs", "ms");
        MatchLog.Text mode = log.text("/Arm/Mode");                                  // on change
        MatchLog.Flag slow = log.flag("/Arm/Slow");                                  // on change
        MatchLog.Command jog = log.command("/Arm/JogPower", "", -0.5, 0.5, v -> jogPower = v);

        waitForStart();
        long last = System.nanoTime();
        boolean wasSlow = false;
        while (opModeIsActive()) {
            boolean isSlow = gamepad1.left_bumper;
            double p = jog.active() ? jogPower : -gamepad1.left_stick_y * (isSlow ? 0.3 : 1.0);
            arm.setPower(p);

            power.set(p);
            ticks.set(arm.getCurrentPosition());
            volts.set(battery.getVoltage());
            mode.set(jog.active() ? "JOG" : "GAMEPAD");
            slow.set(isSlow);
            if (isSlow && !wasSlow) log.event("Driver", "slow mode");
            wasSlow = isSlow;

            long now = System.nanoTime();
            loopMs.set((now - last) / 1e6);
            last = now;
        }
    }
}
