package com.eclipse30618.ftc.diaglib;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class MatchCsvBusTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private MatchCsvBus bus(File dir) {
        DiagSchema schema = DiagSchema.fromConfig(null,
                "{strict:true,groups:{test:{fields:{a:{unit:'m'},b:{type:'long'},c:{type:'string'}}}}}");
        return new MatchCsvBus(schema, dir);
    }

    @Test(timeout=8000) public void handlesOrderChangesMissingValuesAndDrain() throws Exception {
        File dir = tmp.newFolder();
        MatchCsvBus log = bus(dir);
        assertFalse(log.tryBegin());
        log.start();
        log.start();
        for (int i = 0; i < 140; i++) {
            assertTrue(log.tryBegin());
            if (i % 3 == 0) {
                log.put("a", 1.25);
                log.put("b", Long.MAX_VALUE);
                log.put("c", "left, \"right\"");
            } else if (i % 3 == 1) {
                log.put("c", "ok");
                log.put(new String("a"), 1.24, "%.1f");
            } else {
                log.put("a", Double.NaN);
            }
            log.publish();
            while (log.queueDepth() > 32) Thread.sleep(1);
        }
        log.close();
        assertTrue(log.awaitClosed(3000));
        assertFalse(log.tryBegin());
        assertNull(log.error());
        assertEquals(0, log.droppedSamples());
        File[] files = dir.listFiles();
        assertEquals(1, files.length);
        assertTrue(files[0].getName().endsWith(".csv"));
        List<String> lines = Files.readAllLines(files[0].toPath());
        assertEquals(141, lines.size());
        assertEquals("capture_ms,\"a\",\"b\",\"c\"", lines.get(0));
        for (int i = 0; i < 140; i++) {
            String expected = i % 3 == 0 ? ",1.25,9223372036854775807,\"left, \"\"right\"\"\""
                    : i % 3 == 1 ? ",\"1.2\",,\"ok\"" : ",,,";
            assertEquals(expected, lines.get(i+1).replaceFirst("^[0-9]+", ""));
        }
    }

    @Test(timeout=5000) public void stalledStorageDropsBeforeCollectingThe65thRow() throws Exception {
        CountDownLatch resume = new CountDownLatch(1);
        File slow = new File(tmp.getRoot(), "slow") {
            @Override public boolean mkdirs() {
                try {
                    resume.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                return super.mkdirs();
            }
        };
        MatchCsvBus log = bus(slow);
        log.start();
        try {
            for (int i = 0; i < 64; i++) {
                assertTrue(log.tryBegin());
                log.put("a", (double) i);
                log.publish();
            }
            assertFalse(log.tryBegin());
            assertEquals(1, log.droppedSamples());
            assertEquals(64, log.peakQueueDepth());
        } finally {
            log.close();
            resume.countDown();
        }
        assertTrue(log.awaitClosed(3000));
        assertNull(log.error());
        assertEquals(65, Files.readAllLines(slow.listFiles()[0].toPath()).size());
    }

    @Test public void failedStorageDisablesCollection() throws Exception {
        MatchCsvBus log = bus(tmp.newFile());
        log.start();
        assertTrue(log.awaitClosed(3000));
        assertFalse(log.tryBegin());
        assertNotNull(log.error());
        log.close();
    }

    @Test public void strictSchemaRejectsTyposAndAbandonedRowsCanBeReplaced() throws Exception {
        MatchCsvBus log = bus(tmp.newFolder());
        log.start();
        try {
            for (int i = 0; i < 100; i++) assertTrue(log.tryBegin());
            assertThrows(IllegalArgumentException.class, () -> log.put("missing", 1L));
        } finally {
            log.close();
            assertTrue(log.awaitClosed(3000));
        }
    }
}
