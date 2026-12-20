package com.eclipse30618.ftc.diaglib.live;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The camera tunnels running now, for {@code DESCRIBE}'s {@code cameras}. {@code LimelightTunnelManager}
 * adds itself when started and removes itself when closed; nothing else about it changes.
 */
public final class LiveCameras {
    private static final Map<Object, String> running = new LinkedHashMap<>();   // under the class
    private static volatile int version;

    private LiveCameras() {}

    /** Lists {@code owner}'s camera (replacing an earlier entry of the same owner). */
    public static void add(Object owner, String kind, int previewPort, int recordPort) {
        StringBuilder b = new StringBuilder("{");
        Json.str(Json.key(b, "kind"), kind);
        Json.key(b, "preview_port").append(previewPort);
        Json.key(b, "record_port").append(recordPort);
        String json = b.append('}').toString();
        synchronized (LiveCameras.class) {
            if (json.equals(running.get(owner))) return;
            running.put(owner, json);
            version++;
        }
    }

    public static void remove(Object owner) {
        synchronized (LiveCameras.class) {
            if (running.remove(owner) != null) version++;
        }
    }

    /** One JSON object per camera, in the order they started. */
    static List<String> list() {
        synchronized (LiveCameras.class) {
            return Collections.unmodifiableList(new ArrayList<>(running.values()));
        }
    }

    /** Goes up with every change. */
    static int version() {
        return version;
    }
}
