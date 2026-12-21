package io.dataanaagent.spi.storage;

import java.util.Optional;

/**
 * Storage contract for short-term session memory isolated by (tenantId, ownerId, sessionId).
 */
public interface SessionStore {
    Optional<SessionMemory> load(String tenantId, String ownerId, String sessionId);
    void save(SessionMemory memory);
    void delete(String tenantId, String ownerId, String sessionId);
}
