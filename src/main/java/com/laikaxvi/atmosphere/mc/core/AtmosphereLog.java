package com.laikaxvi.atmosphere.mc.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * High-capacity untruncated log ring buffer (2,500 entries) so full [mind] thoughts
 * and tool traces are logged completely in both the JVM console and `/atm logs`.
 */
public final class AtmosphereLog {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atmosphere");
    private static final int MAX_ENTRIES = 2500;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final ArrayDeque<String> BUFFER = new ArrayDeque<>(MAX_ENTRIES);

    private AtmosphereLog() {}

    public static synchronized void add(String message) {
        if (message == null || message.isBlank()) return;
        String ts = LocalTime.now().format(TIME_FMT);
        String entry = "[" + ts + "] " + message;
        if (BUFFER.size() >= MAX_ENTRIES) {
            BUFFER.removeFirst();
        }
        BUFFER.addLast(entry);
        LOGGER.info("{}", message);
    }

    public static synchronized void warn(String message) {
        if (message == null || message.isBlank()) return;
        String ts = LocalTime.now().format(TIME_FMT);
        String entry = "[" + ts + "] [warn] " + message;
        if (BUFFER.size() >= MAX_ENTRIES) {
            BUFFER.removeFirst();
        }
        BUFFER.addLast(entry);
        LOGGER.warn("{}", message);
    }

    public static synchronized List<String> recent(int count) {
        int cap = Math.max(1, Math.min(count, MAX_ENTRIES));
        List<String> all = new ArrayList<>(BUFFER);
        int from = Math.max(0, all.size() - cap);
        return all.subList(from, all.size());
    }
}
