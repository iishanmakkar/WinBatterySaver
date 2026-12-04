package com.batterysaver.service;

import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class SleepStudyServiceTest {
    @Test void commandUsesSeparateArgsAndAllowsDocumentedDuration() {
        var args = SleepStudyService.command(Path.of("C:\\Users\\A B\\study.html"), 7);
        assertEquals("powercfg", args.get(0));
        assertEquals("/sleepstudy", args.get(1));
        assertEquals("/duration", args.get(2));
        assertEquals("7", args.get(3));
        assertEquals("/output", args.get(4));
        assertEquals("C:\\Users\\A B\\study.html", args.get(5));
    }

    @Test void rejectsInvalidDurationAndMissingPath() {
        assertThrows(IllegalArgumentException.class, () -> SleepStudyService.command(Path.of("report.html"), 0));
        assertThrows(IllegalArgumentException.class, () -> SleepStudyService.command(Path.of("report.html"), 29));
        assertThrows(IllegalArgumentException.class, () -> SleepStudyService.command(null, 3));
    }
}
