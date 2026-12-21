package com.resolvos.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.UUID;

@Component
public class TenantWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(TenantWebSocketHandler.class);

    private final ChannelSessions<UUID> sessions = new ChannelSessions<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String tenantIdStr = (String) session.getAttributes().get("tenantId");
        if (tenantIdStr != null) {
            try {
                UUID tenantId = UUID.fromString(tenantIdStr);
                sessions.add(tenantId, session);
                log.debug("WebSocket connection opened for tenant {}", tenantId);
            } catch (IllegalArgumentException ignored) {}
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String tenantIdStr = (String) session.getAttributes().get("tenantId");
        if (tenantIdStr != null) {
            try {
                UUID tenantId = UUID.fromString(tenantIdStr);
                sessions.remove(tenantId, session);
            } catch (IllegalArgumentException ignored) {}
        }
    }

    public void broadcast(UUID tenantId, String messageJson) {
        sessions.send(tenantId, new TextMessage(messageJson));
    }
}
