/*
 Copyright 2016-2024 Orange

 This software is distributed under the MIT license, see LICENSE.txt file for more details.

 @author Mathieu LEFEBVRE <mathieu1.lefebvre@orange.com>
 @generated GitHub Copilot (Claude Sonnet 5.5)
 */
package com.orange.iot3mobility;

import com.orange.iot3mobility.messages.EtsiConverter;

import org.apache.commons.net.ntp.NTPUDPClient;
import org.apache.commons.net.ntp.TimeInfo;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Provides an accurate UTC time based on periodic NTP synchronization.
 * Compatible with Java 8 and Android.
 */
public final class TrueTime {

    private static final Logger LOGGER = Logger.getLogger(TrueTime.class.getName());

    // Configuration
    private static final String DEFAULT_NTP_SERVER = "0.pool.ntp.org";
    private static final long SYNC_PERIOD_SECONDS = 10;
    private static final long VALIDITY_DURATION_MS = 20_000;
    private static final int SOCKET_TIMEOUT_MS = 5_000;
    private static final int MAX_SAMPLES = 10;

    // Single daemon thread so it never prevents the process from exiting
    private static final ScheduledExecutorService EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread ntpThread = new Thread(runnable, "TrueTime-NTP");
                ntpThread.setDaemon(true);
                return ntpThread;
            });

    // Immutable snapshot, replaced atomically
    private static volatile List<String> ntpServers = Collections.singletonList(DEFAULT_NTP_SERVER);
    private static final AtomicInteger currentServerIndex = new AtomicInteger(0);
    private static final AtomicLong offsetMs = new AtomicLong(0);       // server time - local time
    private static final AtomicLong lastSyncNanos = new AtomicLong(0);  // monotonic timestamp of last successful sync
    private static volatile boolean everSynced = false;

    // Circular buffer of the latest offsets (guarded by the class lock)
    private static final long[] samples = new long[MAX_SAMPLES];
    private static int sampleCount = 0;
    private static int sampleIndex = 0;

    private static ScheduledFuture<?> syncTask;

    private TrueTime() {
        throw new UnsupportedOperationException("TrueTime class cannot be instantiated");
    }

    // ------------------------------------------------------------------ Public API

    /**
     * Starts (or restarts) the periodic NTP synchronization.
     * Calling it several times never results in parallel sync tasks.
     */
    public static synchronized void initTrueTime() {
        if (syncTask != null) {
            syncTask.cancel(false);
        }
        syncTask = EXECUTOR.scheduleWithFixedDelay(
                TrueTime::safeSync, 0, SYNC_PERIOD_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Stops the synchronization and releases the executor.
     * After this call, {@link #initTrueTime()} can no longer be used.
     */
    public static synchronized void shutdown() {
        if (syncTask != null) {
            syncTask.cancel(false);
            syncTask = null;
        }
        EXECUTOR.shutdown();
    }

    /**
     * @return true if at least one sync succeeded and the last one is recent enough.
     */
    public static boolean isTrueTimeAvailable() {
        if (!everSynced) return false;
        // nanoTime is monotonic: unaffected by system clock changes
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastSyncNanos.get());
        return elapsedMs <= VALIDITY_DURATION_MS;
    }

    /**
     * @return the corrected UTC time in milliseconds (Unix epoch).
     */
    public static long getAccurateTime() {
        return System.currentTimeMillis() + offsetMs.get();
    }

    /**
     * @return the corrected UTC time as an ETSI timestamp in milliseconds.
     */
    public static long getAccurateETSITime() {
        return EtsiConverter.unixToEtsiTimestampMs(getAccurateTime());
    }

    /**
     * Replaces the server list with a single NTP server.
     */
    public static void setTimeServer(String server) {
        if (isNullOrBlank(server)) return;
        ntpServers = Collections.singletonList(server.trim());
        currentServerIndex.set(0);
    }

    /**
     * Sets the list of NTP servers. The first one is used by default;
     * the next ones are used as fallback if a server fails.
     */
    public static void setTimeServers(List<String> servers) {
        if (servers == null || servers.isEmpty()) return;

        List<String> cleaned = new ArrayList<>();
        for (String server : servers) {
            if (!isNullOrBlank(server)) cleaned.add(server.trim());
        }
        if (cleaned.isEmpty()) return;

        ntpServers = Collections.unmodifiableList(cleaned);
        currentServerIndex.set(0);
    }

    // ------------------------------------------------------------------ Internal

    private static boolean isNullOrBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static void safeSync() {
        try {
            sync();
        } catch (Exception e) {
            // Never let an exception cancel the scheduled task
            LOGGER.log(Level.SEVERE, "Unexpected error during NTP sync", e);
        }
    }

    private static void sync() {
        List<String> servers = ntpServers; // snapshot: never modified afterwards
        int size = servers.size();
        if (size == 0) return;

        int start = currentServerIndex.get();
        for (int attempt = 0; attempt < size; attempt++) {
            int idx = (start + attempt) % size;
            String server = servers.get(idx);
            try {
                updateOffset(queryOffset(server));
                currentServerIndex.set(idx); // remember the working server
                return;
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "NTP error with server " + server, e);
            }
        }
    }

    private static long queryOffset(String server) throws IOException {
        NTPUDPClient client = new NTPUDPClient();
        client.setDefaultTimeout(SOCKET_TIMEOUT_MS);
        // open() is outside the try block: if it fails, there is nothing to close
        client.open();
        try {
            InetAddress address = InetAddress.getByName(server);
            TimeInfo info = client.getTime(address);
            info.computeDetails();
            // Offset computed with the standard NTP algorithm (server - local)
            Long offset = info.getOffset();
            if (offset == null) {
                throw new IOException("NTP offset unavailable");
            }
            return offset;
        } finally {
            // Always release the UDP socket
            client.close();
        }
    }

    private static synchronized void updateOffset(long offset) {
        // Store the sample in the circular buffer
        samples[sampleIndex] = offset;
        sampleIndex = (sampleIndex + 1) % MAX_SAMPLES;
        if (sampleCount < MAX_SAMPLES) sampleCount++;

        // Use the median rather than the mean: more robust against outliers
        long[] copy = Arrays.copyOf(samples, sampleCount);
        Arrays.sort(copy);
        long median = (sampleCount % 2 == 1)
                ? copy[sampleCount / 2]
                : (copy[sampleCount / 2 - 1] + copy[sampleCount / 2]) / 2;

        offsetMs.set(median);
        lastSyncNanos.set(System.nanoTime());
        everSynced = true;
        LOGGER.log(Level.INFO, "TrueTime synchronized: offset = " + median + " ms");
    }
}
