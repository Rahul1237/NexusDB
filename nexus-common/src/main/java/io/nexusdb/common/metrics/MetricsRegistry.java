package io.nexusdb.common.metrics;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * A tiny dependency-free metrics registry: cumulative counters and gauges
 * with a Prometheus text exposition renderer.
 *
 * <p>Names must match {@code [a-zA-Z_:][a-zA-Z0-9_:]*}. The registry is
 * thread-safe; {@link #inc} is a lock-free increment. Rendered output is
 * sorted by name so scrapes are deterministic for tests.
 */
public final class MetricsRegistry {

    private final Map<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final Map<String, Long> gauges = new ConcurrentHashMap<>();
    private final Map<String, String> help = new LinkedHashMap<>();

    /** Adds one to the counter named {@code name}. */
    public void inc(String name) {
        inc(name, 1);
    }

    /** Adds {@code delta} to the counter named {@code name}. */
    public void inc(String name, long delta) {
        validateName(name);
        if (delta < 0) {
            throw new IllegalArgumentException("counter delta must be >= 0");
        }
        counters.computeIfAbsent(name, ignored -> new LongAdder()).add(delta);
    }

    /** Sets the gauge named {@code name} to {@code value}. */
    public void set(String name, long value) {
        validateName(name);
        gauges.put(name, value);
    }

    /** Current value of a counter or gauge named {@code name}; 0 when absent. */
    public long get(String name) {
        Long gauge = gauges.get(name);
        if (gauge != null) {
            return gauge;
        }
        LongAdder counter = counters.get(name);
        return counter == null ? 0 : counter.sum();
    }

    /** Registers help text for a metric name. Used by the exposition renderer. */
    public MetricsRegistry help(String name, String text) {
        validateName(name);
        Objects.requireNonNull(text, "text");
        synchronized (help) {
            help.put(name, text);
        }
        return this;
    }

    /** Renders every series in Prometheus text format, sorted by name. */
    public String toPrometheusText() {
        StringBuilder out = new StringBuilder();
        for (String name : names()) {
            String description;
            synchronized (help) {
                description = help.get(name);
            }
            if (description != null) {
                out.append("# HELP ").append(name).append(' ').append(description).append('\n');
            }
            out.append("# TYPE ").append(name).append(' ')
                    .append(gauges.containsKey(name) ? "gauge" : "counter").append('\n');
            out.append(name).append(' ').append(get(name)).append('\n');
        }
        return out.toString();
    }

    private java.util.Set<String> names() {
        java.util.Set<String> all = new TreeSet<>(counters.keySet());
        all.addAll(gauges.keySet());
        return all;
    }

    static void validateName(String name) {
        Objects.requireNonNull(name, "name");
        if (name.isEmpty()) {
            throw new IllegalArgumentException("metric name must not be empty");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == ':'
                    || (i > 0 && c >= '0' && c <= '9');
            if (!ok) {
                throw new IllegalArgumentException("invalid metric name: " + name);
            }
        }
    }
}
