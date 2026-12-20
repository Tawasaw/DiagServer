package com.eclipse30618.ftc.diaglib.live;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;
import org.firstinspires.ftc.robotcore.internal.system.AppUtil;

/**
 * diaglib's settings file, {@code /sdcard/FIRST/diaglib/settings.properties}: whether the live servers are on
 * ({@code live.enabled}, default off) and the AdvantageScope RLOG port ({@code rlog.port}, default
 * {@link RlogServer#DEFAULT_PORT}). Never throws: an unreadable file means "off" and the default port.
 */
final class LiveSettings {
    static final String ENABLED = "live.enabled";
    static final String RLOG_PORT = "rlog.port";

    private final File file;

    LiveSettings(File file) {
        this.file = file;
    }

    /** {@code /sdcard/FIRST/diaglib/settings.properties}; a temporary folder off the robot. */
    static File defaultFile() {
        File folder;
        try {
            folder = new File(AppUtil.FIRST_FOLDER, "diaglib");
        } catch (Throwable e) {
            folder = new File(System.getProperty("java.io.tmpdir"), "diaglib");
        }
        return new File(folder, "settings.properties");
    }

    File file() { return file; }

    boolean enabled() {
        return "true".equalsIgnoreCase(load().getProperty(ENABLED, "false").trim());
    }

    /**
     * The TCP port of the {@link RlogServer}: {@code rlog.port} if it is a whole number from 1 to 65535, else
     * {@link RlogServer#DEFAULT_PORT} (5800, shared with the Limelight tunnel). Another port is RLOG's alone. Edit
     * the file by hand to change it (read at app start).
     */
    int rlogPort() {
        String v = load().getProperty(RLOG_PORT, "").trim();
        if (!v.matches("\\d{1,5}")) return RlogServer.DEFAULT_PORT;
        int port = Integer.parseInt(v);
        return port >= 1 && port <= 65535 ? port : RlogServer.DEFAULT_PORT;
    }

    /** Saves the choice; false if it couldn't be written (it then applies until the app restarts). */
    boolean setEnabled(boolean on) {
        Properties p = load();
        p.setProperty(ENABLED, String.valueOf(on));
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory()) dir.mkdirs();
        File tmp = new File(file.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            p.store(out, "diaglib settings");
        } catch (IOException e) {
            return false;
        }
        if (tmp.renameTo(file)) return true;
        file.delete();                                   // some file systems won't rename over a file
        return tmp.renameTo(file);
    }

    private Properties load() {
        Properties p = new Properties();
        if (!file.isFile()) return p;
        try (InputStream in = new FileInputStream(file)) {
            p.load(in);
        } catch (IOException | RuntimeException e) {
            p.clear();
        }
        return p;
    }
}
