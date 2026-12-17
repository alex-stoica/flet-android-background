package dev.alexstoica.background;

import java.time.Instant;
import org.junit.Test;
import static org.junit.Assert.*;

public class BackgroundTest {
    @Test public void idsNeverTruncate() {
        assertEquals(1, TaskService.notificationId(1));
        assertEquals(Integer.MAX_VALUE, TaskService.notificationId(2147483647L));
        for (Object bad : new Object[]{null, true, 0, -1, 1.5, 2147483648L, 4294967297L})
            assertThrows(IllegalArgumentException.class, () -> TaskService.notificationId(bad));
    }

    @Test public void retryPolicyRespectsOutcomeAndBudget() {
        assertTrue(PythonWorker.shouldRetry("retry", false, 1, 2));
        assertFalse(PythonWorker.shouldRetry("failure", false, 1, 2));
        assertTrue(PythonWorker.shouldRetry("failure", true, 1, 2));
        assertFalse(PythonWorker.shouldRetry("success", true, 1, 2));
        assertFalse(PythonWorker.shouldRetry("retry", true, 2, 2));
    }

    @Test public void redeliveryPreservesCalendarDecision() {
        assertFalse(CalendarJobs.replay(100, 100, false));
        assertTrue(CalendarJobs.replay(100, 100, true));
        assertFalse(CalendarJobs.replay(200, 100, true));
    }

    @Test public void sundaySkipsGapAndNeverRepeatsOverlap() {
        int sunday = 1 << 6;
        String zone = "America/New_York";
        assertEquals(at("2026-03-15T06:30:00Z"),
            CalendarJobs.next(zone, 2, 30, sunday, at("2026-03-08T05:00:00Z")));
        long first = at("2026-11-01T05:30:00Z");
        assertEquals(first, CalendarJobs.next(zone, 1, 30, sunday, first - 1));
        assertEquals(at("2026-11-08T06:30:00Z"), CalendarJobs.next(zone, 1, 30, sunday, first));
        assertThrows(IllegalArgumentException.class, () -> CalendarJobs.next("Unknown", 1, 30, sunday, first));
    }

    private static long at(String time) { return Instant.parse(time).toEpochMilli(); }
}
