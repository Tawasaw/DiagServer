# Keep the live server's OpMode registrar: the FTC SDK finds it by reflection (@OpModeRegistrar).
-keep class com.eclipse30618.ftc.diaglib.live.DiagServerOpModes {
    public static void register(com.qualcomm.robotcore.eventloop.opmode.OpModeManager);
}
