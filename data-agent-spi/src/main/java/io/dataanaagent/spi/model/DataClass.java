package io.dataanaagent.spi.model;

/**
 * Classification of data sensitivity allowed to be transmitted to a model provider.
 */
public enum DataClass {
    SYNTHETIC,
    AGGREGATE,
    REDACTED,
    RESTRICTED
}
