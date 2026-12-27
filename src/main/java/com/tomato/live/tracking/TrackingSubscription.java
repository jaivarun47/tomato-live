package com.tomato.live.tracking;

import com.tomato.live.demo.ExecutionScope;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

/** At most an initial frame, one coalesced update and one scheduled writer per connection. */
final class TrackingSubscription implements WriteListener, AsyncListener {

    private static final Frame KEEPALIVE = new Frame(": keepalive\n\n".getBytes(StandardCharsets.UTF_8), false);
    private final AsyncContext context;
    private final ServletOutputStream output;
    private final Instant deadline;
    private final ExecutionScope scope;
    private final UUID orderId;
    private final Consumer<TrackingSubscription> remove;
    private TrackingSnapshot observed;
    private Frame initial;
    private Frame newest;
    private boolean terminalQueued;
    private boolean awaitingWritable = true;
    private boolean scheduled;
    private boolean flushPending;
    private boolean completeAfterFlush;
    private boolean closed;
    private long lastWrite = System.nanoTime();

    TrackingSubscription(AsyncContext context, ServletOutputStream output, Instant deadline, ExecutionScope scope, TrackingSnapshot snapshot,
                         byte[] initial, Consumer<TrackingSubscription> remove) {
        this.context = context;
        this.output = output;
        this.deadline = deadline;
        this.scope = scope;
        this.remove = remove;
        orderId = snapshot.orderId();
        observed = snapshot;
        this.initial = new Frame(initial, snapshot.terminal());
        terminalQueued = snapshot.terminal();
    }

    void start() {
        context.addListener(this);
        output.setWriteListener(this);
    }

    ExecutionScope scope() {
        return scope;
    }

    UUID orderId() {
        return orderId;
    }

    synchronized boolean active() {
        return !closed && !terminalQueued;
    }

    synchronized boolean changed(TrackingSnapshot snapshot) {
        return active() && !snapshot.equals(observed);
    }

    synchronized void publish(TrackingSnapshot snapshot, byte[] event) {
        if (active()) {
            observed = snapshot;
            terminalQueued = snapshot.terminal();
            newest = new Frame(event, terminalQueued);
            scheduleWrite();
        }
    }

    synchronized void keepalive(long cutoff) {
        if (active() && initial == null && newest == null && lastWrite <= cutoff) {
            newest = KEEPALIVE;
            scheduleWrite();
        }
    }

    private void scheduleWrite() {
        if (awaitingWritable || scheduled) {
            return;
        }
        scheduled = true;
        try {
            context.start(this::runScheduledWrite);
        } catch (IllegalStateException ex) {
            close();
        }
    }

    private synchronized void runScheduledWrite() {
        scheduled = false;
        if (!awaitingWritable) {
            drain();
        }
    }

    @Override
    public synchronized void onWritePossible() {
        awaitingWritable = false;
        drain();
    }

    private void drain() {
        try {
            while (!closed && (initial != null || newest != null || flushPending || completeAfterFlush)) {
                if (!Instant.now().isBefore(deadline)) {
                    close();
                    return;
                }
                if (!output.isReady()) {
                    awaitingWritable = true;
                    return;
                }
                if (flushPending) {
                    output.flush();
                    flushPending = false;
                } else if (completeAfterFlush) {
                    close();
                } else {
                    Frame frame = takeFrame();
                    output.write(frame.bytes());
                    lastWrite = System.nanoTime();
                    flushPending = true;
                    completeAfterFlush = frame.terminal();
                }
            }
        } catch (IOException | IllegalStateException ex) {
            close();
        }
    }

    private Frame takeFrame() {
        if (initial != null) {
            Frame frame = initial;
            initial = null;
            return frame;
        }
        Frame frame = newest;
        newest = null;
        return frame;
    }

    synchronized void close() {
        if (release()) {
            try {
                context.complete();
            } catch (IllegalStateException ignored) {
                // The container may already have ended the async request.
            }
        }
    }

    private boolean release() {
        if (closed) {
            return false;
        }
        closed = true;
        initial = null;
        newest = null;
        remove.accept(this);
        return true;
    }

    @Override
    public void onError(Throwable throwable) {
        close();
    }

    @Override
    public void onError(AsyncEvent event) {
        close();
    }

    @Override
    public void onTimeout(AsyncEvent event) {
        close();
    }

    @Override
    public synchronized void onComplete(AsyncEvent event) {
        release();
    }

    @Override
    public void onStartAsync(AsyncEvent event) {
        // This endpoint does not redispatch the async request.
    }

    private record Frame(byte[] bytes, boolean terminal) {
    }
}
