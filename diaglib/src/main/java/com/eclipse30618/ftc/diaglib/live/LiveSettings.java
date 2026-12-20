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
 * diaglib's settings file, {@code /sdcard/FIRST/diaglib/settings.properties}: for now only whether the live
 * server is on ({@code live.enabled}, default off). Never throws: an unreadable file means "off".
 */
final class LiveSettings {
    static final String ENABLED = "live.enabled";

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
