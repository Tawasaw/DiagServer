package com.eclipse30618.ftc.diaglib.live;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The match logs in one folder, for {@code LOGS}, {@code GETLOG} and {@code DELLOG}. */
final class LogFiles {
    static final String SUFFIX = ".wpilog";
    private static final int MAX_HEADER = 64 * 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final File folder;

    LogFiles(File folder) {
        this.folder = folder;
    }

    File folder() { return folder; }

    /**
     * A plain file name ending in .wpilog: no path separators, NUL or other control characters, not starting
     * with a dot. Anything else could reach outside the folder.
     */
    static boolean validName(String name) {
        if (name == null || name.length() <= SUFFIX.length() || name.length() > 255) return false;
        if (!name.endsWith(SUFFIX) || name.startsWith(".")) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '/' || c == '\\' || c == ':') return false;
        }
        return true;
    }

    /** The file {@code name} if it is a valid name of a regular file directly in the folder, else null. */
    File find(String name) {
        if (!validName(name)) return null;
        File f = new File(folder, name);
        if (!f.isFile()) return null;
        try {
            File parent = f.getCanonicalFile().getParentFile();
            if (parent == null || !parent.equals(folder.getCanonicalFile())) return null;   // a link out of the folder
        } catch (IOException e) {
            return null;
        }
        return f;
    }

    /** {@code [{"name","size","opMode","started","recording"}, ...]}, newest first. */
    String listJson() {
        List<File> files = new ArrayList<>();
        File[] all = folder.listFiles();
        if (all != null) for (File f : all) if (f.isFile() && validName(f.getName())) files.add(f);
        Collections.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
        StringBuilder out = new StringBuilder("[");
        for (File f : files) {
            if (out.length() > 1) out.append(',');
            String header = header(f);
            MatchLog open = MatchLog.current();
            if (header.isEmpty() && open != null && open.file().getAbsoluteFile().equals(f.getAbsoluteFile())) {
                header = open.info().toJson();                 // just opened: the header isn't saved yet
            }
            out.append('{');
            Json.str(Json.key(out, "name"), f.getName());
            Json.key(out, "size").append(f.length());
            Json.str(Json.key(out, "opMode"), Json.flatString(header, "opMode"));
            Json.str(Json.key(out, "started"), Json.flatString(header, "started"));
            Json.key(out, "recording").append(MatchLog.isRecording(f));
            out.append('}');
        }
        return out.append(']').toString();
    }

    /** The WPILOG extra header (diaglib's run JSON), or "" if the file isn't a readable WPILOG. */
    static String header(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] head = new byte[12];
            if (readFully(in, head) < 12) return "";
            if (head[0] != 'W' || head[1] != 'P' || head[2] != 'I' || head[3] != 'L' || head[4] != 'O' || head[5] != 'G') return "";
            long len = (head[8] & 0xffL) | (head[9] & 0xffL) << 8 | (head[10] & 0xffL) << 16 | (head[11] & 0xffL) << 24;
            if (len > MAX_HEADER) return "";
            byte[] extra = new byte[(int) len];
            if (readFully(in, extra) < extra.length) return "";
            return new String(extra, UTF8);
        } catch (IOException e) {
            return "";
        }
    }

    private static int readFully(InputStream in, byte[] b) throws IOException {
        int n = 0;
        while (n < b.length) {
            int r = in.read(b, n, b.length - n);
            if (r < 0) break;
            n += r;
        }
        return n;
    }
}
