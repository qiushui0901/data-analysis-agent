package io.dataanaagent.plugins.storage.memory;

import io.dataanaagent.spi.storage.SessionMemory;
import io.dataanaagent.spi.storage.SessionStore;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link SessionStore} strictly keyed by (tenantId, ownerId, sessionId).
 */
public final class InMemorySessionStore implements SessionStore {
    private final Map<String, SessionMemory> sessions = new ConcurrentHashMap<>();

    @Override
    public Optional<SessionMemory> load(String tenantId, String ownerId, String sessionId) {
        return Optional.ofNullable(sessions.get(key(tenantId, ownerId, sessionId)));
    }

    @Override
    public void save(SessionMemory memory) {
        sessions.put(key(memory.tenantId(), memory.ownerId(), memory.sessionId()), memory);
    }

    @Override
    public void delete(String tenantId, String ownerId, String sessionId) {
        sessions.remove(key(tenantId, ownerId, sessionId));
    }

    private static String key(String tenantId, String ownerId, String sessionId) {
        return tenantId + "|" + ownerId + "|" + sessionId;
    }
}
