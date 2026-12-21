package com.resolvos.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Open WebSocket sessions by channel. Events and pings are sent from different threads, which a plain
 * session does not support, so each session is wrapped in a decorator that sends one at a time and
 * closes clients that are too slow.
 */
class ChannelSessions<K> {

    private static final Logger log = LoggerFactory.getLogger(ChannelSessions.class);
    private static final int SEND_TIME_LIMIT_MS = 5_000;
    private static final int BUFFER_LIMIT_BYTES = 512 * 1024;

    private final Map<K, Map<String, WebSocketSession>> channels = new ConcurrentHashMap<>();

    void add(K channel, WebSocketSession session) {
        WebSocketSession safe = new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, BUFFER_LIMIT_BYTES);
        channels.compute(channel, (key, sessions) -> {
            Map<String, WebSocketSession> open = sessions != null ? sessions : new ConcurrentHashMap<>();
            open.put(session.getId(), safe);
            return open;
        });
    }

    void remove(K channel, WebSocketSession session) {
        channels.computeIfPresent(channel, (key, sessions) -> {
            sessions.remove(session.getId());
            return sessions.isEmpty() ? null : sessions;
        });
    }

    void send(K channel, WebSocketMessage<?> message) {
        for (WebSocketSession session : channels.getOrDefault(channel, Map.of()).values()) {
            if (!session.isOpen()) {
                continue;
            }
            try {
                session.sendMessage(message);
            } catch (IOException | RuntimeException e) {
                log.warn("Failed to send to WebSocket session {}, closing it: {}", session.getId(), e.getMessage());
                try {
                    session.close(CloseStatus.SESSION_NOT_RELIABLE);
                } catch (IOException ignored) {
                    // Already unusable
                }
                remove(channel, session);
            }
        }
    }

    void sendToAll(WebSocketMessage<?> message) {
        channels.keySet().forEach(channel -> send(channel, message));
    }
}
