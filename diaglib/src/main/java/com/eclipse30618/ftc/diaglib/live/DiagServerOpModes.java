package com.eclipse30618.ftc.diaglib.live;

import com.qualcomm.robotcore.eventloop.opmode.OpMode;
import com.qualcomm.robotcore.eventloop.opmode.OpModeManager;
import com.qualcomm.robotcore.eventloop.opmode.OpModeRegistrar;
import org.firstinspires.ftc.robotcore.internal.opmode.OpModeMeta;

/**
 * Adds "Enable DiagServer" and "Disable DiagServer" to the Driver Station's TeleOp list (group
 * {@code diaglib}), the way FTC Dashboard adds its own switch: the SDK calls every public static
 * {@code @OpModeRegistrar} method it finds in the app, libraries included, when it builds the OpMode list.
 * Pressing INIT on one switches the live servers (protocol 3 and AdvantageScope's RLOG, {@link LiveServers}) and
 * saves the choice; the same call at app start starts them if they were left on. Nothing for a team to add to
 * TeamCode.
 */
public final class DiagServerOpModes {
    public static final String GROUP = "diaglib";
    public static final String ENABLE = "Enable DiagServer", DISABLE = "Disable DiagServer";

    private DiagServerOpModes() {}

    /** Called by the SDK at app start (and when it rebuilds the OpMode list). */
    @OpModeRegistrar
    public static void register(OpModeManager manager) {
        LiveServer.startIfEnabled();
        try {
            manager.register(meta(ENABLE), new Switch(true));
            manager.register(meta(DISABLE), new Switch(false));
        } catch (Throwable e) {
            LiveServer.log("could not add the DiagServer OpModes: " + e);
        }
    }

    static OpModeMeta meta(String name) {
        return new OpModeMeta.Builder()
                .setName(name)
                .setGroup(GROUP)
                .setFlavor(OpModeMeta.Flavor.TELEOP)
                .build();
    }

    /** Switches at INIT, then shows the server's status until STOP. One instance is reused for every run. */
    static final class Switch extends OpMode {
        final boolean on;

        Switch(boolean on) {
            this.on = on;
        }

        @Override public void init() {
            LiveServer.setEnabled(on);
            show();
        }

        @Override public void init_loop() {
            show();
        }

        @Override public void loop() {
            show();
        }

        private void show() {
            if (telemetry == null) return;
            LiveServers servers = LiveServers.get();
            telemetry.addData("DiagServer", servers.live().status());
            telemetry.addData("AdvantageScope (RLOG)", servers.rlog().status());
            telemetry.addData("Saved", LiveServer.enabled() ? "on (stays on after a restart)" : "off (stays off after a restart)");
            if (on) {
                telemetry.addLine("Connect a dashboard to the robot's address, TCP " + LiveServer.PORT + ".");
                int rlogPort = servers.rlog().port();
                telemetry.addLine(rlogPort == RlogServer.DEFAULT_PORT
                        ? "AdvantageScope: File > Connect to Robot > RLOG Server (default settings)."
                        : "AdvantageScope: Connect to Robot, live source RLOG Server, RLOG port " + rlogPort + ".");
                telemetry.addLine("Turn it off for competition: run Disable DiagServer.");
            } else {
                telemetry.addLine("Tunables are read-only. Match logs are still written.");
            }
        }
    }
}
