package app.pocketspeaker.receiver;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class PlaybackBuffer {
    static final String LATENCY_PREFERENCE = "playbackBufferMs";
    static final int MIN_MS = 50;
    static final int DEFAULT_MS = 300;
    static final int MAX_MS = 600;
    static final int STEP_MS = 25;
    private static final int BLOCK_MS = Wire.FRAMES * 1000 / Wire.RATE;
    private static final int MAX_BLOCKS = 240;
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private final LongSupplier now;
    private long firstQueuedAt;
    private int targetMs = DEFAULT_MS;
    private boolean closed;

    PlaybackBuffer() { this(System::nanoTime); }

    PlaybackBuffer(LongSupplier now) { this.now = now; }

    static int constrainMs(int millis) {
        int clamped = Math.max(MIN_MS, Math.min(MAX_MS, millis));
        return MIN_MS + ((clamped - MIN_MS + STEP_MS / 2) / STEP_MS) * STEP_MS;
    }

    synchronized void setTargetMs(int millis) {
        int target = constrainMs(millis);
        if (target == targetMs) return;
        if (target > targetMs && !pending.isEmpty()) firstQueuedAt = now.getAsLong();
        targetMs = target;
        notifyAll();
    }

    synchronized int targetBlocks() { return targetMs / BLOCK_MS; }

    synchronized boolean discardOldestAbove(int limit) {
        if (pending.size() <= limit) return false;
        while (pending.size() > limit) pending.removeFirst();
        return true;
    }

    synchronized boolean offer(byte[] pcm) {
        if (closed || pending.size() >= MAX_BLOCKS) return false;
        if (pending.isEmpty()) firstQueuedAt = now.getAsLong();
        pending.addLast(pcm);
        notifyAll();
        return true;
    }

    synchronized byte[] awaitStart() throws InterruptedException {
        while (!closed) {
            if (pending.isEmpty()) wait();
            else {
                long remaining = refillTimeRemaining();
                if (remaining <= 0 || pending.size() >= targetBlocks()) return pending.removeFirst();
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        }
        return null;
    }

    synchronized byte[] poll(boolean refilling) {
        if (refilling && pending.size() < targetBlocks() && refillTimeRemaining() > 0) return null;
        return pending.pollFirst();
    }

    private long refillTimeRemaining() {
        return TimeUnit.MILLISECONDS.toNanos(targetMs + 50) - (now.getAsLong() - firstQueuedAt);
    }

    synchronized int size() { return pending.size(); }

    synchronized void close() {
        closed = true;
        pending.clear();
        notifyAll();
    }
}
