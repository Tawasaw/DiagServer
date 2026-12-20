package com.eclipse30618.ftc.diaglib.live;

import java.io.File;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One client's outgoing lines, emptied by that client's writer thread. Bounded: droppable lines (DATA,
 * EVENT) are dropped and counted when it holds {@link #capacity} items, with a {@code DROPPED n} line once
 * there is room again; other lines are kept up to {@code 2 * capacity}, beyond which the client is
 * considered gone ({@link #overflowed()}). Never blocks the caller.
 */
final class OutQueue implements Session.Output {
    /** A file to stream after its LOGDATA line. */
    static final class FileSend {
        final File file;
        final long size;

        FileSend(File file, long size) {
            this.file = file;
            this.size = size;
        }
    }

    static final Object CLOSE = new Object();

    final int capacity;
    private final LinkedBlockingQueue<Object> items = new LinkedBlockingQueue<>();
    private final AtomicInteger size = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong();       // total, for status
    private long unreported;                                   // under this
    private volatile boolean overflowed;

    OutQueue(int capacity) {
        this.capacity = capacity;
    }

    @Override public void push(String line) {
        synchronized (this) {
            if (overflowed) return;
            if (size.get() >= capacity) {
                unreported++;
                dropped.incrementAndGet();
                return;
            }
            if (unreported > 0) {
                add("DROPPED " + unreported);
                unreported = 0;
            }
            add(line);
        }
    }

    @Override public void send(String line) {
        synchronized (this) {
            if (overflowed) return;
            if (size.get() >= 2 * capacity) {
                overflowed = true;
                items.clear();
                items.offer(CLOSE);
                return;
            }
            add(line);
        }
    }

    @Override public void sendFile(String line, File file, long size) {
        synchronized (this) {
            send(line);
            if (!overflowed) add(new FileSend(file, size));
        }
    }

    private void add(Object item) {
        size.incrementAndGet();
        items.offer(item);
    }

    /** The next item (a String, a {@link FileSend} or {@link #CLOSE}), or null after {@code timeoutMs}. */
    Object take(long timeoutMs) throws InterruptedException {
        Object o = items.poll(timeoutMs, TimeUnit.MILLISECONDS);
        if (o != null && o != CLOSE) size.decrementAndGet();
        return o;
    }

    /** Wakes the writer to close the connection. */
    void close() {
        items.offer(CLOSE);
    }

    boolean overflowed() { return overflowed; }
    long dropped() { return dropped.get(); }
    int size() { return size.get(); }
}
