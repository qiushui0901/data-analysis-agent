package io.dataanaagent.spi.security;

import java.util.Map;

/**
 * Pluggable authorization boundary checked on run creation, tool invocation,
 * evidence reuse, async polling, and live event streaming.
 */
public interface AuthorizationProvider {
    boolean isAllowed(String tenantId, String ownerId, String domainId, String permission, Map<String, Object> scope);

    static AuthorizationProvider allowAll() {
        return (tenantId, ownerId, domainId, permission, scope) -> true;
    }
}
