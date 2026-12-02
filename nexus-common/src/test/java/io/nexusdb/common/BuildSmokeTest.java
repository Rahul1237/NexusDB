package io.nexusdb.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import org.junit.jupiter.api.Test;

class BuildSmokeTest {

    /** Java 21 class-file major version. */
    private static final int JAVA_21_MAJOR = 65;

    @Test
    void runsOnJava21OrNewer() {
        assertTrue(Runtime.version().feature() >= 21);
    }

    @Test
    void classFilesTargetRelease21() throws Exception {
        try (InputStream in = BuildSmokeTest.class.getResourceAsStream("BuildSmokeTest.class")) {
            assertNotNull(in);
            byte[] header = in.readNBytes(8);
            int major = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
            assertEquals(JAVA_21_MAJOR, major);
        }
    }
}
