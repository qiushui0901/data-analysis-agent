package io.dataanaagent.learning.model;

/**
 * Isolation scope for learned analytical experiences.
 * Higher/narrower scopes may never leak across tenants, domains, projects, or users.
 */
public enum ExperienceScope {
    CORE,
    TOOL,
    DOMAIN,
    PROJECT,
    USER
}
