package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** A {@link Session} wired to a capture instead of a socket, and helpers shared by the live tests. */
final class Fake implements Session.Output {
    final List<String> lines = new ArrayList<>();
    final List<String> droppable = new ArrayList<>();
    final List<File> files = new ArrayList<>();
    final List<Long> sizes = new ArrayList<>();
    final Session session;

    Fake(LiveHub hub, File logFolder) {
        session = new Session(hub, new LogFiles(logFolder), this);
        hub.addClient(session);
    }

    @Override public synchronized void push(String line) {
        lines.add(line);
        droppable.add(line);
    }

    @Override public synchronized void send(String line) {
        lines.add(line);
    }

    @Override public synchronized void sendFile(String line, File file, long size) {
        lines.add(line);
        files.add(file);
        sizes.add(size);
    }

    /** Sends one line and returns everything it produced. */
    List<String> say(String line) {
        int from = lines.size();
        session.receive(line);
        return new ArrayList<>(lines.subList(from, lines.size()));
    }

    /** The one line {@code line} produced. */
    String reply(String line) {
        List<String> out = say(line);
        assertEquals("one reply to " + line + ": " + out, 1, out.size());
        return out.get(0);
    }

    /** Everything produced so far, then forgets it. */
    List<String> drain() {
        List<String> out = new ArrayList<>(lines);
        lines.clear();
        droppable.clear();
        return out;
    }

    String last() {
        return lines.isEmpty() ? null : lines.get(lines.size() - 1);
    }

    List<String> starting(String prefix) {
        List<String> out = new ArrayList<>();
        for (String l : lines) if (l.startsWith(prefix)) out.add(l);
        return out;
    }

    /** Ticks the hub at {@code t} and again once a change would have settled. */
    static long settle(LiveHub hub, long t) {
        hub.tick(t);
        long later = t + LiveHub.SETTLE_NS + 1;
        hub.tick(later);
        return later;
    }

    static void assertNoReply(Fake f, String line) {
        assertTrue(f.say(line).isEmpty());
    }
}
