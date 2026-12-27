package com.tomato.live.tracking;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderStatus;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.ServletOutputStream;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrackingSubscriptionTest {

    @Test
    void backpressureKeepsInitialAndTerminalFramesAndWaitsForTerminalFlush() throws Exception {
        AsyncContext context = mock(AsyncContext.class);
        ServletOutputStream socket = mock(ServletOutputStream.class);
        AtomicInteger removed = new AtomicInteger();
        UUID order = UUID.randomUUID();
        byte[] initial = {1};
        byte[] terminal = {4};
        TrackingSubscription stream = new TrackingSubscription(context, socket, Instant.now().plusSeconds(30), ExecutionScope.LEGACY,
                snapshot(order, OrderStatus.PLACED), initial, ignored -> removed.incrementAndGet());

        stream.start();
        when(socket.isReady()).thenReturn(false);
        stream.onWritePossible();
        stream.publish(snapshot(order, OrderStatus.ACCEPTED), new byte[]{2});
        stream.publish(snapshot(order, OrderStatus.READY), new byte[]{3});
        stream.publish(snapshot(order, OrderStatus.CANCELLED), terminal);

        when(socket.isReady()).thenReturn(true, true, true, true, false);
        stream.onWritePossible();
        var writes = inOrder(socket);
        writes.verify(socket).write(initial);
        writes.verify(socket).flush();
        writes.verify(socket).write(terminal);
        writes.verify(socket).flush();
        verify(context, never()).complete();
        assertThat(removed.get()).isZero();

        when(socket.isReady()).thenReturn(true);
        stream.onWritePossible();
        stream.onComplete(new AsyncEvent(context));
        verify(context).complete();
        assertThat(removed.get()).isOne();
    }

    private static TrackingSnapshot snapshot(UUID order, OrderStatus status) {
        return new TrackingSnapshot(order, status, null, null, null, null, null);
    }
}
