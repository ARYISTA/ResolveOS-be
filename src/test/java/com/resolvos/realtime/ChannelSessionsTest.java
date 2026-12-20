package com.resolvos.realtime;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ChannelSessionsTest {

    private final ChannelSessions<String> channels = new ChannelSessions<>();

    /** Tomcat's session throws IllegalStateException when two threads send at once. */
    @Test
    void eventsAndPingsAreNeverSentToOneSessionAtTheSameTime() throws Exception {
        AtomicBoolean sending = new AtomicBoolean();
        AtomicInteger overlaps = new AtomicInteger();
        AtomicInteger sent = new AtomicInteger();
        WebSocketSession session = session("s1");
        doAnswer(call -> {
            if (!sending.compareAndSet(false, true)) overlaps.incrementAndGet();
            Thread.yield();
            sent.incrementAndGet();
            sending.set(false);
            return null;
        }).when(session).sendMessage(any());
        channels.add("case", session);

        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            for (Future<?> f : IntStream.range(0, threads).mapToObj(t -> executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                for (int i = 0; i < 100; i++) {
                    if (t % 2 == 0) channels.send("case", new TextMessage("e")); else channels.sendToAll(new PingMessage());
                }
                return null;
            })).toList()) {
                f.get(20, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(overlaps).hasValue(0);
        assertThat(sent).hasValue(threads * 100);
    }

    @Test
    void sendsOnlyToTheChannelAndStopsAfterRemoval() throws Exception {
        WebSocketSession mine = session("mine");
        WebSocketSession other = session("other");
        channels.add("a", mine);
        channels.add("b", other);

        channels.send("a", new TextMessage("1"));
        channels.remove("a", mine);
        channels.send("a", new TextMessage("2"));

        verify(mine, times(1)).sendMessage(any());
        verify(other, never()).sendMessage(any());
    }

    private static WebSocketSession session(String id) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        return session;
    }
}
