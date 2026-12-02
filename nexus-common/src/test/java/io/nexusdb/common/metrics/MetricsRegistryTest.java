package io.nexusdb.common.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MetricsRegistryTest {

    @Test
    void countsAndRendersSortedSeries() {
        MetricsRegistry registry = new MetricsRegistry();
        registry.help("kv_put_total", "acknowledged puts");
        registry.inc("kv_put_total");
        registry.inc("kv_put_total", 4);
        registry.inc("aaa_first");
        registry.set("live_gauge", 7);
        String text = registry.toPrometheusText();
        assertTrue(text.contains("# HELP kv_put_total acknowledged puts"));
        assertTrue(text.contains("# TYPE kv_put_total counter"));
        assertTrue(text.contains("kv_put_total 5"));
        assertTrue(text.contains("# TYPE live_gauge gauge"));
        assertTrue(text.contains("live_gauge 7"));
        assertTrue(text.indexOf("aaa_first") < text.indexOf("kv_put_total"), "series are sorted: " + text);
    }

    @Test
    void missingNamesReadAsZero() {
        assertEquals(0, new MetricsRegistry().get("absent"));
    }

    @Test
    void validatesNamesAndDeltas() {
        MetricsRegistry registry = new MetricsRegistry();
        assertThrows(IllegalArgumentException.class, () -> registry.inc(""));
        assertThrows(IllegalArgumentException.class, () -> registry.inc("bad name!"));
        assertThrows(IllegalArgumentException.class, () -> registry.inc("9starts"));
        assertThrows(IllegalArgumentException.class, () -> registry.inc("kv_put_total", -1));
        registry.inc("_ok:also_ok");
        assertEquals(1, registry.get("_ok:also_ok"));
    }
}
