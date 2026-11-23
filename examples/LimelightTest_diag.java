package org.firstinspires.ftc.teamcode;

import com.eclipse30618.ftc.diaglib.LimelightTunnelManager;
import com.eclipse30618.ftc.diaglib.SchemaDiagBus;
import com.qualcomm.hardware.limelightvision.LLResult;
import com.qualcomm.hardware.limelightvision.Limelight3A;
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;

@TeleOp(name = "Limelight Test Diag", group = "Student")
public class LimelightTest_diag extends LinearOpMode {
    private static final int POLL_RATE_HZ = 20;
    private static final int MAX_RESULT_AGE_MS = 250;

    @Override
    public void runOpMode() throws InterruptedException {
        final long runId = System.currentTimeMillis() / 1000L;
        Limelight3A camera = hardwareMap.get(Limelight3A.class, "limelight");

        // Pass the tunnels to the bus so EclipseDashboard can discover the camera.
        try (LimelightTunnelManager tunnels = LimelightTunnelManager.createDefault();
                SchemaDiagBus diagnostics =
                        new SchemaDiagBus(hardwareMap, "configs/limelight_test_diag.yaml", tunnels)) {
            camera.setPollRateHz(POLL_RATE_HZ);
            try {
                camera.start();
                tunnels.start();
                diagnostics.start();
                waitForStart();

                while (opModeIsActive()) {
                    LLResult result = camera.getLatestResult();
                    boolean connected = camera.isConnected();
                    boolean hasTarget = connected && result != null
                            && result.getStaleness() <= MAX_RESULT_AGE_MS && result.isValid();

                    diagnostics.begin();
                    diagnostics.put("run_id", runId);
                    diagnostics.put("robot_ts_ms", System.currentTimeMillis());
                    diagnostics.put("ll_connected", connected ? 1L : 0L);
                    diagnostics.put("ll_has_target", hasTarget ? 1L : 0L);
                    if (hasTarget) {
                        diagnostics.put("ll_tx", result.getTx(), "%.2f");
                        diagnostics.put("ll_ty", result.getTy(), "%.2f");
                    }
                    diagnostics.publish();

                    telemetry.addData("Limelight connected", connected);
                    telemetry.addData("Target detected", hasTarget);
                    telemetry.update();
                    sleep(1000 / POLL_RATE_HZ);
                }
            } finally {
                camera.stop();
            }
        }
    }
}
