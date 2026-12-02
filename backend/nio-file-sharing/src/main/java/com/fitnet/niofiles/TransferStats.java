package com.fitnet.niofiles;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Live counters for the file server. Only the selector thread updates them;
 * atomics let other threads (tests, the Gateway) read a consistent-enough view.
 */
public final class TransferStats {
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final AtomicInteger activeUploads = new AtomicInteger();
    private final AtomicInteger activeDownloads = new AtomicInteger();
    private final AtomicInteger peakConcurrentTransfers = new AtomicInteger();
    private final AtomicLong totalConnections = new AtomicLong();
    private final AtomicLong completedUploads = new AtomicLong();
    private final AtomicLong completedDownloads = new AtomicLong();
    private final AtomicLong failedTransfers = new AtomicLong();
    private final AtomicLong bytesReceived = new AtomicLong();
    private final AtomicLong bytesSent = new AtomicLong();
    private volatile String selectorThread = "";

    void selectorThread(String name) { selectorThread = name; }

    void connectionOpened() {
        activeConnections.incrementAndGet();
        totalConnections.incrementAndGet();
    }

    void connectionClosed() { activeConnections.decrementAndGet(); }

    void uploadStarted() {
        activeUploads.incrementAndGet();
        recordPeak();
    }

    void downloadStarted() {
        activeDownloads.incrementAndGet();
        recordPeak();
    }

    void uploadFinished(boolean success) {
        activeUploads.decrementAndGet();
        if (success) completedUploads.incrementAndGet(); else failedTransfers.incrementAndGet();
    }

    void downloadFinished(boolean success) {
        activeDownloads.decrementAndGet();
        if (success) completedDownloads.incrementAndGet(); else failedTransfers.incrementAndGet();
    }

    void received(long bytes) { bytesReceived.addAndGet(bytes); }

    void sent(long bytes) { bytesSent.addAndGet(bytes); }

    private void recordPeak() {
        int current = activeUploads.get() + activeDownloads.get();
        peakConcurrentTransfers.accumulateAndGet(current, Math::max);
    }

    public Snapshot snapshot() {
        return new Snapshot(activeConnections.get(), activeUploads.get(), activeDownloads.get(),
                peakConcurrentTransfers.get(), totalConnections.get(), completedUploads.get(),
                completedDownloads.get(), failedTransfers.get(), bytesReceived.get(), bytesSent.get(),
                selectorThread);
    }

    /** Point-in-time copy of the counters; also the STATS response body. */
    public record Snapshot(int activeConnections, int activeUploads, int activeDownloads,
                           int peakConcurrentTransfers, long totalConnections, long completedUploads,
                           long completedDownloads, long failedTransfers, long bytesReceived,
                           long bytesSent, String selectorThread) {

        ByteBuffer encode() {
            byte[] thread = selectorThread.getBytes(StandardCharsets.UTF_8);
            ByteBuffer buffer = ByteBuffer.allocate(1 + 4 * 4 + 8 * 6 + 2 + thread.length);
            buffer.put(FileProtocol.STATUS_OK)
                    .putInt(activeConnections).putInt(activeUploads).putInt(activeDownloads)
                    .putInt(peakConcurrentTransfers)
                    .putLong(totalConnections).putLong(completedUploads).putLong(completedDownloads)
                    .putLong(failedTransfers).putLong(bytesReceived).putLong(bytesSent);
            FileProtocol.putString(buffer, thread);
            return buffer.flip();
        }

        /** Size of the fixed part after the status byte, before the thread-name string. */
        static final int FIXED_BYTES = 4 * 4 + 8 * 6;

        static Snapshot decode(ByteBuffer fixed, String thread) {
            return new Snapshot(fixed.getInt(), fixed.getInt(), fixed.getInt(), fixed.getInt(),
                    fixed.getLong(), fixed.getLong(), fixed.getLong(), fixed.getLong(),
                    fixed.getLong(), fixed.getLong(), thread);
        }
    }
}
