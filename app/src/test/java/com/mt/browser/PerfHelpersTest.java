package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/** Performance-fix helpers: probe per-host gate, tab LRU, probe header parsing. */
public class PerfHelpersTest {

    // ---- ProbeGate ----

    @Test
    public void slowHostCannotOccupyAllProbeSlots() throws Exception {
        List<Runnable> queued = new ArrayList<>();
        Executor manual = queued::add;
        ProbeGate gate = new ProbeGate(manual);
        AtomicInteger ran = new AtomicInteger();

        // Two probes for the slow host start, the third waits in the gate...
        assertTrue(gate.submit("slow.example", ran::incrementAndGet));
        assertTrue(gate.submit("slow.example", ran::incrementAndGet));
        assertTrue(gate.submit("slow.example", ran::incrementAndGet));
        assertEquals(2, queued.size());
        assertEquals(1, gate.pendingCount());
        assertEquals(2, gate.activeCount("slow.example"));

        // ...while another host starts immediately.
        assertTrue(gate.submit("fast.example", ran::incrementAndGet));
        assertEquals(3, queued.size());
        assertEquals(1, gate.activeCount("fast.example"));

        // Finishing one slow probe promotes the queued slow probe.
        queued.remove(0).run();
        assertEquals(1, ran.get());
        assertEquals(0, gate.pendingCount());
        assertEquals(2, gate.activeCount("slow.example"));
    }

    @Test
    public void gateRejectsOnlyWhenPendingQueueFull() {
        Executor never = r -> {
        };
        ProbeGate gate = new ProbeGate(never);
        assertTrue(gate.submit("a.example", () -> {
        }));
        assertTrue(gate.submit("a.example", () -> {
        }));
        for (int i = 0; i < ProbeGate.MAX_PENDING; i++) {
            assertTrue(gate.submit("a.example", () -> {
            }));
        }
        assertFalse(gate.submit("a.example", () -> {
        }));
        // A different host is unaffected by the full queue for a.example.
        assertTrue(gate.submit("b.example", () -> {
        }));
    }

    @Test
    public void gateRunsWorkOnRealExecutor() throws Exception {
        ProbeGate gate = new ProbeGate(Runnable::run);
        AtomicInteger ran = new AtomicInteger();
        gate.submit("x.example", ran::incrementAndGet);
        gate.submit("x.example", ran::incrementAndGet);
        gate.submit("x.example", ran::incrementAndGet);
        assertEquals(3, ran.get());
        assertEquals(0, gate.activeCount("x.example"));
    }

    // ---- TabLru ----

    @Test
    public void lruHibernatesOldestBeyondBudget() {
        List<Long> used = Arrays.asList(500L, 100L, 400L, 200L, 300L, 600L);
        List<Boolean> eligible = Arrays.asList(true, true, true, true, true, true);
        // Keep 4 eligible live -> hibernate the 2 oldest (100, 200).
        assertEquals(Arrays.asList(1, 3), TabLru.chooseVictims(used, eligible, 4));
    }

    @Test
    public void lruExemptsIneligibleTabs() {
        // Index 0 = active, index 1 = private: neither counts nor is chosen,
        // even though they are the oldest.
        List<Long> used = Arrays.asList(10L, 20L, 300L, 200L, 400L, 500L, 600L);
        List<Boolean> eligible = Arrays.asList(false, false, true, true, true, true, true);
        assertEquals(Arrays.asList(3), TabLru.chooseVictims(used, eligible, 4));
    }

    @Test
    public void lruNoVictimsWithinBudget() {
        List<Long> used = Arrays.asList(1L, 2L, 3L);
        List<Boolean> eligible = Arrays.asList(true, true, true);
        assertTrue(TabLru.chooseVictims(used, eligible, 4).isEmpty());
        assertTrue(TabLru.chooseVictims(used, eligible, 3).isEmpty());
    }

    // ---- Probe total-length header parsing ----

    @Test
    public void totalLengthFromContentRange() {
        assertEquals(123456L,
                MediaSniffer.totalLength("bytes 0-2047/123456", null, 206));
        assertEquals(-1L, MediaSniffer.totalLength("bytes 0-2047/*", null, 206));
        assertEquals(-1L, MediaSniffer.totalLength("garbage", null, 206));
    }

    @Test
    public void totalLengthFromContentLengthOnlyOn200() {
        assertEquals(999L, MediaSniffer.totalLength(null, "999", 200));
        assertEquals(-1L, MediaSniffer.totalLength(null, "999", 206));
        assertEquals(-1L, MediaSniffer.totalLength(null, null, 200));
        assertEquals(-1L, MediaSniffer.totalLength(null, "abc", 200));
    }
}
