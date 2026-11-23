package org.firstinspires.ftc.teamcode;

import com.eclipse30618.ftc.diaglib.SchemaDiagService;
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;

@TeleOp(name = "Diagnostics Service Example", group = "Examples")
public class ExampleSchemaDiagService extends LinearOpMode {
    @Override
    public void runOpMode() throws InterruptedException {
        final long runId = System.currentTimeMillis() / 1000L;
        try (SchemaDiagService diagnostics =
                new SchemaDiagService(hardwareMap, "configs/diag_schema_example.yaml")) {
            diagnostics.start();
            waitForStart();

            while (opModeIsActive()) {
                diagnostics.begin();
                diagnostics.put("run_id", runId);
                diagnostics.put("robot_ts_ms", System.currentTimeMillis());
                diagnostics.put("left_stick_x", gamepad1.left_stick_x, "%.3f");
                diagnostics.publish();
                idle();
            }
        }
    }
}
