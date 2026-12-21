package io.dataanaagent.spi.model;

/**
 * Logical task categories routed to different model tiers and reasoning efforts.
 */
public enum ModelTaskType {
    INTENT_CLASSIFY,
    PARAM_EXTRACT,
    DATA_SUMMARY,
    PLAN,
    REPLAN,
    SQL_GENERATE,
    SQL_REPAIR,
    ROOT_CAUSE_ANALYSIS,
    REPORT_GENERATE,
    VERIFY,
    REFLECT
}
