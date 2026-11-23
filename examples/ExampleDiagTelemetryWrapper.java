package org.firstinspires.ftc.teamcode;

import com.eclipse30618.ftc.diaglib.DiagTelemetry;
import com.eclipse30618.ftc.diaglib.SchemaDiagBus;
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;

@TeleOp(name = "Diagnostics Telemetry Wrapper Example", group = "Examples")
public class ExampleDiagTelemetryWrapper extends LinearOpMode {
    @Override
    public void runOpMode() throws InterruptedException {
        final long runId = System.currentTimeMillis() / 1000L;
        SchemaDiagBus diagnostics =
                new SchemaDiagBus(hardwareMap, "configs/diag_schema_example.yaml");
        try (DiagTelemetry wrappedTelemetry = new DiagTelemetry(telemetry, diagnostics)) {
            // update() sends the fields to diagnostics and updates the Driver Station.
            wrappedTelemetry.addData("run_id", "%.0f", (double) runId);
            wrappedTelemetry.addData("robot_ts_ms", "%.0f", (double) System.currentTimeMillis());
            wrappedTelemetry.addData("left_stick_x", "%.3f", gamepad1.left_stick_x);
            wrappedTelemetry.update();
            waitForStart();

            while (opModeIsActive()) {
                wrappedTelemetry.addData("run_id", "%.0f", (double) runId);
                wrappedTelemetry.addData("robot_ts_ms", "%.0f", (double) System.currentTimeMillis());
                wrappedTelemetry.addData("left_stick_x", "%.3f", gamepad1.left_stick_x);
                wrappedTelemetry.update();
                idle();
            }
        }
    }
}
