package io.dataanaagent.core.sql;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Session-scoped parameterized query skeleton extracted from a previously authorized, non-truncated SQL query.
 * Security invariants:
 * - Only strongly-typed predicate literals (dates, integers, safe alphanumeric tokens) may be parameterized;
 * - Protected security columns (such as tenant/owner isolation columns) are NEVER extracted as mutable slots;
 * - Each template is immutably bound to {@code (toolName, tenantId, domainId)} and verified on {@link #bind}.
 */
public final class QueryTemplate {

    public enum SlotType {
        DATE_ISO,
        DATE_BASIC,
        INTEGER,
        SAFE_TOKEN
    }

    public record Slot(String key, String columnName, SlotType type, String defaultValue) {}

    private static final Set<String> DEFAULT_PROTECTED_COLUMNS = Set.of(
            "tenant_id", "owner_id", "org_id", "account_id", "organization_id");

    private static final Pattern EXTRACTABLE_PREDICATE = Pattern.compile(
            "(?i)\\b((?:[a-z_][a-z0-9_]*\\.)?([a-z_][a-z0-9_]*)\\s*(?:=|>=|<=|>|<|between\\s+)\\s*)'(\\d{4}-\\d{2}-\\d{2}|\\d{8})'"
                    + "(?:(\\s+and\\s+)'(\\d{4}-\\d{2}-\\d{2}|\\d{8})')?"
                    + "|\\b((?:[a-z_][a-z0-9_]*\\.)?([a-z_][a-z0-9_]*)\\s*=\\s*)([1-9]\\d{0,9})\\b(?![.])"
                    + "|\\b((?:[a-z_][a-z0-9_]*\\.)?([a-z_][a-z0-9_]*)\\s*=\\s*)'([A-Za-z][A-Za-z0-9_-]{0,47})'");

    private static final Pattern DISALLOWED_RAW_CHARS = Pattern.compile("(?s).*(?:--|/\\*|#|[{}`\\\\\"]).*");
    private static final Pattern SAFE_TOKEN_REGEX = Pattern.compile("^[A-Za-z][A-Za-z0-9_-]{0,47}$");

    private final String templateId;
    private final String toolName;
    private final String tenantId;
    private final String domainId;
    private final String shape;
    private final Map<String, Slot> slots;

    private QueryTemplate(String templateId,
                          String toolName,
                          String tenantId,
                          String domainId,
                          String shape,
                          Map<String, Slot> slots) {
        this.templateId = templateId;
        this.toolName = toolName;
        this.tenantId = tenantId;
        this.domainId = domainId;
        this.shape = shape;
        this.slots = Collections.unmodifiableMap(new LinkedHashMap<>(slots));
    }

    public static Optional<QueryTemplate> extract(String templateId, String toolName, String authorizedSql) {
        return extract(templateId, toolName, "default", "default", authorizedSql, Set.of());
    }

    public static Optional<QueryTemplate> extract(String templateId,
                                                  String toolName,
                                                  String tenantId,
                                                  String domainId,
                                                  String authorizedSql,
                                                  Set<String> protectedColumns) {
        if (authorizedSql == null || authorizedSql.isBlank() || DISALLOWED_RAW_CHARS.matcher(authorizedSql).matches()) {
            return Optional.empty();
        }
        Set<String> protectedSet = new HashSet<>(DEFAULT_PROTECTED_COLUMNS);
        if (protectedColumns != null) {
            for (String col : protectedColumns) {
                if (col != null && !col.isBlank()) {
                    protectedSet.add(col.trim().toLowerCase(Locale.ROOT));
                }
            }
        }

        Matcher m = EXTRACTABLE_PREDICATE.matcher(authorizedSql);
        StringBuffer sb = new StringBuffer();
        Map<String, Slot> slots = new LinkedHashMap<>();

        while (m.find()) {
            if (m.group(1) != null && m.group(3) != null) {
                String col = m.group(2).toLowerCase(Locale.ROOT);
                if (protectedSet.contains(col)) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                    continue;
                }
                String d1 = m.group(3);
                SlotType t1 = d1.length() == 8 ? SlotType.DATE_BASIC : SlotType.DATE_ISO;
                String k1 = nextKey(slots, "date");
                slots.put(k1, new Slot(k1, col, t1, d1));
                String rep = m.group(1) + "'{{" + k1 + "}}'";
                if (m.group(4) != null && m.group(5) != null) {
                    String d2 = m.group(5);
                    SlotType t2 = d2.length() == 8 ? SlotType.DATE_BASIC : SlotType.DATE_ISO;
                    String k2 = nextKey(slots, "date");
                    slots.put(k2, new Slot(k2, col, t2, d2));
                    rep += m.group(4) + "'{{" + k2 + "}}'";
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(rep));
            } else if (m.group(6) != null && m.group(8) != null) {
                String col = m.group(7).toLowerCase(Locale.ROOT);
                if (protectedSet.contains(col)) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                    continue;
                }
                String k = nextKey(slots, "int");
                slots.put(k, new Slot(k, col, SlotType.INTEGER, m.group(8)));
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(6) + "{{" + k + "}}"));
            } else if (m.group(9) != null && m.group(11) != null) {
                String col = m.group(10).toLowerCase(Locale.ROOT);
                if (protectedSet.contains(col)) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                    continue;
                }
                String k = nextKey(slots, "val");
                slots.put(k, new Slot(k, col, SlotType.SAFE_TOKEN, m.group(11)));
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(9) + "'{{" + k + "}}'"));
            }
        }
        m.appendTail(sb);
        if (slots.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new QueryTemplate(
                templateId,
                toolName,
                tenantId == null ? "default" : tenantId,
                domainId == null ? "default" : domainId,
                sb.toString(),
                slots));
    }

    private static String nextKey(Map<String, Slot> slots, String prefix) {
        return prefix + (slots.size() + 1);
    }

    public String templateId() { return templateId; }
    public String toolName() { return toolName; }
    public String tenantId() { return tenantId; }
    public String domainId() { return domainId; }
    public String shape() { return shape; }
    public Map<String, Slot> slots() { return slots; }

    public String bind(String expectedToolName,
                       String expectedTenantId,
                       String expectedDomainId,
                       Map<String, String> overrides) {
        if (!toolName.equals(expectedToolName)) {
            throw new IllegalArgumentException("Tool mismatch for query template: expected=" + toolName);
        }
        if (!Objects.equals(tenantId, expectedTenantId)) {
            throw new SecurityException("Tenant scope mismatch for query template: expected=" + tenantId);
        }
        if (!Objects.equals(domainId, expectedDomainId)) {
            throw new SecurityException("Domain scope mismatch for query template: expected=" + domainId);
        }
        Map<String, String> values = overrides == null ? Map.of() : overrides;
        for (String providedKey : values.keySet()) {
            if (!slots.containsKey(providedKey)) {
                throw new IllegalArgumentException("Unknown template parameter: " + providedKey);
            }
        }
        String result = shape;
        for (Slot slot : slots.values()) {
            String raw = values.getOrDefault(slot.key(), slot.defaultValue());
            String sanitized = sanitize(slot.type(), raw);
            result = result.replace("{{" + slot.key() + "}}", sanitized);
        }
        return result;
    }

    private String sanitize(SlotType type, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Template parameter value cannot be blank");
        }
        String trimmed = value.trim();
        return switch (type) {
            case DATE_ISO -> {
                LocalDate d = parseFlexibleDate(trimmed);
                yield d.format(DateTimeFormatter.ISO_LOCAL_DATE);
            }
            case DATE_BASIC -> {
                LocalDate d = parseFlexibleDate(trimmed);
                yield d.format(DateTimeFormatter.BASIC_ISO_DATE);
            }
            case INTEGER -> {
                if (!trimmed.matches("[1-9]\\d{0,9}")) {
                    throw new IllegalArgumentException("Invalid integer literal: " + trimmed);
                }
                yield trimmed;
            }
            case SAFE_TOKEN -> {
                if (!SAFE_TOKEN_REGEX.matcher(trimmed).matches()) {
                    throw new IllegalArgumentException("Unsafe string literal rejected: " + trimmed);
                }
                yield trimmed;
            }
        };
    }

    private LocalDate parseFlexibleDate(String text) {
        if (text.length() == 8 && text.matches("\\d{8}")) {
            return LocalDate.parse(text, DateTimeFormatter.BASIC_ISO_DATE);
        }
        return LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE);
    }
}
