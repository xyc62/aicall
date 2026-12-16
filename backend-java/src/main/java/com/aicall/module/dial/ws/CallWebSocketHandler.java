package com.aicall.module.dial.ws;

import com.aicall.security.AuthUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class CallWebSocketHandler extends TextWebSocketHandler {
    public static final String ATTR_AUTH_USER = "aicall_ws_user";
    private static final Logger log = LoggerFactory.getLogger(CallWebSocketHandler.class);

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, Object> sessionLocks = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    public CallWebSocketHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        AuthUser user = (AuthUser) session.getAttributes().get(ATTR_AUTH_USER);
        if (user == null) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        sessionLocks.put(session.getId(), new Object());
        sessions.put(session.getId(), session);
        sendToSession(session, Map.of("type", "ws.ready", "username", user.username()));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        String payload = message.getPayload();
        if ("ping".equalsIgnoreCase(payload) || (payload != null && payload.contains("\"ping\""))) {
            sendToSession(session, Map.of("type", "pong", "ts", System.currentTimeMillis()));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
        sessionLocks.remove(session.getId());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        sessions.remove(session.getId());
        sessionLocks.remove(session.getId());
        closeQuietly(session, CloseStatus.SERVER_ERROR);
    }

    public int activeClientCount(Long tenantId, Long userId, boolean isAdmin) {
        return (int) sessions.values().stream()
                .filter(WebSocketSession::isOpen)
                .map(s -> (AuthUser) s.getAttributes().get(ATTR_AUTH_USER))
                .filter(Objects::nonNull)
                .filter(u -> Objects.equals(u.tenantId(), tenantId))
                .filter(u -> isAdmin || Objects.equals(u.id(), userId))
                .count();
    }

    /**
     * Broadcast real-time call event strictly scoped to tenant and owner (or ADMIN in same tenant).
     */
    public void broadcast(Long tenantId, Long ownerUserId, Map<String, Object> event) {
        if (sessions.isEmpty()) return;
        String json;
        try {
            json = objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            return;
        }
        TextMessage msg = new TextMessage(json);
        for (WebSocketSession s : sessions.values()) {
            if (!s.isOpen()) continue;
            AuthUser user = (AuthUser) s.getAttributes().get(ATTR_AUTH_USER);
            if (user == null) continue;
            if (!Objects.equals(user.tenantId(), tenantId)) continue;
            if (!user.isAdmin() && (ownerUserId == null || !Objects.equals(user.id(), ownerUserId))) continue;
            sendRaw(s, msg);
        }
    }

    private void sendToSession(WebSocketSession s, Map<String, Object> payload) {
        try {
            sendRaw(s, new TextMessage(objectMapper.writeValueAsString(payload)));
        } catch (Exception ignored) {
        }
    }

    private void sendRaw(WebSocketSession s, TextMessage msg) {
        Object lock = sessionLocks.get(s.getId());
        if (lock == null) return;
        synchronized (lock) {
            try {
                if (s.isOpen()) {
                    s.sendMessage(msg);
                }
            } catch (Exception e) {
                log.debug("WebSocket send failed for {}: {}", s.getId(), e.getMessage());
                sessions.remove(s.getId());
                sessionLocks.remove(s.getId());
                closeQuietly(s, CloseStatus.SESSION_NOT_RELIABLE);
            }
        }
    }

    private void closeQuietly(WebSocketSession s, CloseStatus status) {
        try {
            if (s.isOpen()) s.close(status);
        } catch (Exception ignored) {
        }
    }
}
