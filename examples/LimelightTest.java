package org.firstinspires.ftc.teamcode;

import com.eclipse30618.ftc.diaglib.LimelightTunnelManager;
import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import com.qualcomm.hardware.limelightvision.LLResult;
import com.qualcomm.hardware.limelightvision.Limelight3A;
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;

/**
 * Logs a Limelight 3A's target offsets (USB, named "limelight") and opens the camera tunnels, so the
 * Limelight web UI and the dashboard's camera preview work over the robot's Wi-Fi (Control Hub ports 5800,
 * 5801, 5802, 5805, 5807). The live server lists the tunnels in DESCRIBE while they run. The tunable
 * {@code /Limelight/Pipeline} switches pipelines.
 */
@TeleOp(name = "Limelight Test", group = "diaglib examples")
public class LimelightTest extends LinearOpMode {
    private static final int FRESH_MS = 250;
    private volatile int pipeline = 0;

    @Override
    public void runOpMode() {
        Limelight3A camera = hardwareMap.get(Limelight3A.class, "limelight");
        LimelightTunnelManager tunnels = LimelightTunnelManager.createDefault();
        MatchLog log = MatchLog.open(this, RunInfo.of("", "example"));

        MatchLog.Flag connected = log.flag("/Limelight/Connected");
        MatchLog.Flag hasTarget = log.flag("/Limelight/HasTarget");
        MatchLog.Number tx = log.number("/Limelight/TxDeg", "deg");
        MatchLog.Number ty = log.number("/Limelight/TyDeg", "deg");
        MatchLog.Int staleness = log.integer("/Limelight/StalenessMs", "ms");
        log.tunable("/Limelight/Pipeline", "", 0, 9, () -> pipeline, v -> pipeline = (int) Math.round(v));

        try {
            camera.setPollRateHz(50);
            camera.start();
            tunnels.start();                  // start the tunnels in INIT: the preview works before START
            int shownPipeline = -1;

            waitForStart();
            while (opModeIsActive()) {
                int p = pipeline;
                if (p != shownPipeline) {
                    camera.pipelineSwitch(p);
                    log.event("Limelight", "pipeline " + p);
                    shownPipeline = p;
                }
                LLResult result = camera.getLatestResult();
                boolean link = camera.isConnected();
                boolean fresh = link && result != null && result.getStaleness() <= FRESH_MS;
                boolean target = fresh && result.isValid();
                connected.set(link);
                hasTarget.set(target);
                if (result != null) staleness.set(result.getStaleness());
                if (target) {
                    tx.set(result.getTx());
                    ty.set(result.getTy());
                }
                telemetry.addData("Limelight", link ? (target ? "target" : "no target") : "not connected");
                telemetry.update();
                sleep(20);
            }
        } finally {
            camera.stop();
            tunnels.close();
            log.close();                      // also closed by its OpMode hook after STOP
        }
    }
}
