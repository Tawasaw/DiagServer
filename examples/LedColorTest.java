package org.firstinspires.ftc.teamcode;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;
import com.qualcomm.robotcore.hardware.Servo;

/**
 * Sets a goBILDA RGB Indicator Light (configured as a Servo named "rgb_indicator") to a color you change live
 * from the dashboard: the tunable {@code /Led/Color} (0 off, 0.278 red, 0.5 green, 0.611 blue, 1 white).
 * Needs "Enable DiagServer" to change it; the match log is written either way.
 */
@TeleOp(name = "LED Color Test", group = "diaglib examples")
public class LedColorTest extends LinearOpMode {
    // The live server's thread changes it while the loop reads it: volatile.
    private volatile double color = 0.5;

    @Override
    public void runOpMode() {
        Servo led = hardwareMap.get(Servo.class, "rgb_indicator");

        MatchLog log = MatchLog.open(this, RunInfo.of("", "example"));        // closes itself after STOP
        log.tunable("/Led/Color", "", 0, 1, () -> color, v -> color = v);   // the dashboard's editor
        MatchLog.Number position = log.number("/Led/Position", "");          // what the servo was told

        waitForStart();
        while (opModeIsActive()) {
            double c = color;                 // one read per loop: the command and the log agree
            led.setPosition(c);
            position.set(c);
            telemetry.addData("Color", "%.3f", c);
            telemetry.update();
        }
    }
}
