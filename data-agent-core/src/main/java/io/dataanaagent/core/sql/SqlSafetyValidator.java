package io.dataanaagent.core.sql;

import io.dataanaagent.spi.domain.DatasetDefinition;
import io.dataanaagent.spi.domain.DomainContext;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Domain-agnostic SQL safety validator driven purely by {@link DomainContext} dataset whitelists.
 * Enforces:
 * - Strict ANSI SQL {@code ''} string literal escaping; fail-closed rejection of {@code \'} to prevent
 *   cross-dialect lexical ambiguity attacks (e.g. MySQL vs ANSI/H2/PostgreSQL);
 * - Lexical stripping of {@code --}, {@code /* ... *\/}, and {@code #} comments outside literals;
 * - Read-only SELECT/WITH and single-statement enforcement;
 * - Full FROM-clause parsing across JOIN chains AND trailing comma-joins while ignoring function-internal FROM
 *   (EXTRACT/TRIM/SUBSTRING/OVERLAY);
 * - Per-scope (top-level query, UNION/INTERSECT/EXCEPT branches, CTE bodies, and parenthesized subqueries)
 *   strict top-level AND conjunct checks for fail-closed multi-tenant isolation (including self-join aliases),
 *   closed date ranges, and declared column whitelists (including implicit SELECT aliases);
 * - LIMIT / LIMIT offset,count / LIMIT count OFFSET offset / FETCH FIRST N ROWS ONLY support.
 */
public final class SqlSafetyValidator {

    public static final int DEFAULT_MAX_ROWS = 500;
    public static final int MAX_SQL_LENGTH = 16_000;

    private static final Pattern FORBIDDEN_KEYWORDS = Pattern.compile(
            "(?i)(?<![a-z0-9_])(insert|update|delete|drop|alter|create|truncate|replace|merge|grant|revoke|"
                    + "exec|execute|call|load|outfile|dumpfile|into\\s+outfile|into\\s+dumpfile|set|use|show|"
                    + "describe|explain|sleep|benchmark|handler|lock|unlock|prepare|deallocate|attach|detach|copy)(?![a-z0-9_])");

    private static final Pattern CTE_NAME = Pattern.compile("(?i)(?:\\bwith|,\\s*)\\s*([a-z_][a-z0-9_]*)\\s+as\\s*\\(");
    private static final Pattern JOIN_TABLE_REF = Pattern.compile("(?i)\\bjoin\\s+([`\"a-z0-9_.]+)(?:\\s+(?:as\\s+)?([a-z_][a-z0-9_]*))?");
    private static final Pattern FUNCTION_INTERNAL_FROM = Pattern.compile(
            "(?i)\\b(extract|trim|substring|overlay)\\s*\\(([^()]*)\\)");

    // Compatible with LIMIT N, LIMIT M, N, LIMIT N OFFSET M, and FETCH FIRST/NEXT N ROW(S) ONLY
    private static final Pattern LIMIT_OFFSET_PATTERN = Pattern.compile(
            "(?i)\\blimit\\s+(\\d+)\\s+offset\\s+(\\d+)\\s*$");
    private static final Pattern LIMIT_COMMA_OR_SIMPLE = Pattern.compile(
            "(?i)\\blimit\\s+(\\d+)\\s*(?:,\\s*(\\d+))?\\s*$");
    private static final Pattern FETCH_FIRST_PATTERN = Pattern.compile(
            "(?i)\\bfetch\\s+(?:first|next)\\s+(\\d+)\\s+rows?\\s+only\\s*$");

    private static final Pattern ISO_DATE = Pattern.compile("'(20\\d{2}-\\d{2}-\\d{2})'");
    private static final Pattern BASIC_DATE = Pattern.compile("'(20\\d{6})'");

    // Terminates an entire FROM clause (explicitly NOT JOIN/ON/USING so JOIN ... , extra_table is parsed!)
    private static final Set<String> FROM_CLAUSE_TERMINATORS = Set.of(
            "where", "group", "having", "order", "limit", "fetch", "union", "intersect", "except",
            "window", "qualify");

    private static final Set<String> NON_ALIAS_KEYWORDS = Set.of(
            "where", "group", "having", "order", "limit", "fetch", "union", "intersect", "except",
            "join", "inner", "left", "right", "full", "outer", "cross", "natural", "on", "using",
            "window", "qualify", "set", "values", "as");

    private static final Set<String> SQL_KEYWORDS_AND_FUNCS = Set.of(
            "select", "distinct", "all", "from", "where", "and", "or", "not", "in", "between", "is", "null",
            "as", "case", "when", "then", "else", "end", "group", "by", "having", "order", "asc", "desc",
            "limit", "offset", "fetch", "first", "next", "row", "rows", "only", "join", "inner", "left",
            "right", "full", "outer", "cross", "natural", "on", "using", "with", "union", "intersect", "except",
            "like", "ilike", "exists", "true", "false", "cast", "extract", "trim", "substring", "overlay",
            "leading", "trailing", "both", "for", "placing", "year", "month", "day", "hour", "minute", "second",
            "sum", "count", "avg", "min", "max", "coalesce", "nullif", "abs", "round", "floor", "ceil",
            "upper", "lower", "length", "concat", "substr", "date", "timestamp", "varchar", "int", "integer",
            "bigint", "double", "decimal", "numeric", "float", "boolean", "char", "text", "over", "partition",
            "rank", "dense_rank", "row_number", "lag", "lead", "filter", "within", "nulls", "last");

    public record ValidationResult(
            boolean ok,
            String normalizedSql,
            List<String> errors,
            List<String> warnings,
            Set<String> referencedTables
    ) {
        public ValidationResult {
            errors = errors == null ? List.of() : List.copyOf(errors);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            referencedTables = referencedTables == null ? Set.of() : Set.copyOf(referencedTables);
        }
    }

    private record TableOccurrence(String tableName, String alias) {
        String effectiveQualifier() {
            return (alias != null && !alias.isBlank()) ? alias : tableName;
        }
    }

    private record QueryScope(
            String rawSql,
            String maskedSql,
            String rawTopLevel,
            String maskedTopLevel
    ) {}

    private final int maxRows;
    private final boolean forbidSelectStar;

    public SqlSafetyValidator(int maxRows, boolean forbidSelectStar) {
        this.maxRows = Math.max(1, maxRows);
        this.forbidSelectStar = forbidSelectStar;
    }

    public SqlSafetyValidator() {
        this(DEFAULT_MAX_ROWS, true);
    }

    public ValidationResult validate(DomainContext domainContext, String tenantId, String rawSql) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> referencedTables = new LinkedHashSet<>();

        if (domainContext == null || domainContext.datasets().isEmpty()) {
            return new ValidationResult(false, "", List.of("Domain context has no whitelisted datasets"), List.of(), Set.of());
        }
        if (rawSql == null || rawSql.isBlank()) {
            return new ValidationResult(false, "", List.of("SQL must not be empty"), List.of(), Set.of());
        }

        // Blocker-1: Fail-closed on backslash-quote (\') inside string literals to eliminate cross-dialect lexical bypass
        if (containsBackslashQuoteInLiteral(rawSql)) {
            return new ValidationResult(false, "",
                    List.of("Backslash-quote (\\') inside string literals is forbidden due to cross-dialect lexical ambiguity; use standard ANSI SQL '' escaping"),
                    List.of(), Set.of());
        }

        String cleaned = stripComments(rawSql).trim().replaceFirst(";\\s*$", "").trim();
        if (cleaned.isEmpty()) {
            return new ValidationResult(false, "", List.of("SQL must not be empty after removing comments"), List.of(), Set.of());
        }
        if (cleaned.length() > MAX_SQL_LENGTH) {
            errors.add("SQL exceeds max length of " + MAX_SQL_LENGTH + " characters");
        }

        String masked = maskStringLiterals(cleaned);
        if (masked.contains(";")) {
            errors.add("Multiple SQL statements are forbidden");
        }
        String upper = masked.trim().toUpperCase(Locale.ROOT);
        if (!upper.startsWith("SELECT") && !upper.startsWith("WITH")) {
            errors.add("Only read-only SELECT or WITH queries are permitted");
        }
        Matcher badKw = FORBIDDEN_KEYWORDS.matcher(masked);
        if (badKw.find()) {
            errors.add("Forbidden SQL keyword detected: " + badKw.group(1));
        }
        if (forbidSelectStar && containsSelectStar(masked)) {
            errors.add("SELECT * (including DISTINCT * and table.*) is forbidden; specify explicit columns or aggregations");
        }

        // Extract CTE names so they are not treated as physical tables
        Set<String> ctes = new HashSet<>();
        Matcher cteMatcher = CTE_NAME.matcher(masked);
        while (cteMatcher.find()) {
            ctes.add(cteMatcher.group(1).toLowerCase(Locale.ROOT));
        }

        // Strip function-internal FROM (EXTRACT/TRIM/SUBSTRING/OVERLAY) before extracting table refs
        String maskedWithoutFuncFrom = stripFunctionInternalFrom(masked);
        String cleanedWithoutFuncFrom = stripFunctionInternalFromKeepingOffsets(cleaned, masked);

        List<TableOccurrence> allRefs = extractAllTableOccurrences(maskedWithoutFuncFrom);
        List<DatasetDefinition> matchedDatasets = new ArrayList<>();
        for (TableOccurrence occ : allRefs) {
            String normalizedRef = occ.tableName();
            if (normalizedRef.isEmpty() || normalizedRef.startsWith("(") || ctes.contains(normalizedRef)) {
                continue;
            }
            Optional<DatasetDefinition> ds = domainContext.findDataset(normalizedRef);
            if (ds.isEmpty()) {
                errors.add("Table '" + normalizedRef + "' is not in the domain whitelist");
            } else {
                referencedTables.add(ds.get().tableName().toLowerCase(Locale.ROOT));
                if (!matchedDatasets.contains(ds.get())) {
                    matchedDatasets.add(ds.get());
                }
            }
        }
        if (referencedTables.isEmpty()) {
            errors.add("No whitelisted physical table referenced in query");
        }

        // Collect all independent query scopes (top-level UNION branches, CTE bodies, and parenthesized subqueries)
        List<QueryScope> scopes = collectQueryScopes(cleanedWithoutFuncFrom, maskedWithoutFuncFrom);

        // Per-scope declared column whitelist validation (works cleanly even when CTEs exist)
        validateDeclaredColumnsPerScope(scopes, domainContext, ctes, errors);

        // Dataset-level guards per scope: fail-closed multi-tenant isolation & closed top-level date bounds
        for (DatasetDefinition ds : matchedDatasets) {
            if (ds.tenantColumn() != null && !ds.tenantColumn().isBlank()) {
                if (tenantId == null || tenantId.isBlank()) {
                    errors.add("Dataset '" + ds.tableName() + "' requires a non-empty tenantId for tenant isolation");
                } else {
                    validateTenantIsolationAcrossScopes(scopes, ds, tenantId, errors);
                }
            }
            if (ds.requireDateFilter() && ds.dateColumn() != null && !ds.dateColumn().isBlank()) {
                validateDateFilterAndSpanAcrossScopes(scopes, ds, errors);
            }
        }

        // Enforce or auto-append LIMIT (handling LIMIT N, LIMIT M,N, LIMIT N OFFSET M, FETCH FIRST N ROWS ONLY)
        String normalized = cleaned;
        Matcher limitOffset = LIMIT_OFFSET_PATTERN.matcher(masked);
        Matcher limitSimple = LIMIT_COMMA_OR_SIMPLE.matcher(masked);
        Matcher fetchFirst = FETCH_FIRST_PATTERN.matcher(masked);

        if (limitOffset.find()) {
            int count = Integer.parseInt(limitOffset.group(1));
            if (count <= 0 || count > maxRows) {
                errors.add("LIMIT row count must be between 1 and " + maxRows + ", got " + count);
            }
        } else if (limitSimple.find()) {
            int count = Integer.parseInt(limitSimple.group(2) != null ? limitSimple.group(2) : limitSimple.group(1));
            if (count <= 0 || count > maxRows) {
                errors.add("LIMIT row count must be between 1 and " + maxRows + ", got " + count);
            }
        } else if (fetchFirst.find()) {
            int count = Integer.parseInt(fetchFirst.group(1));
            if (count <= 0 || count > maxRows) {
                errors.add("FETCH row count must be between 1 and " + maxRows + ", got " + count);
            }
        } else {
            normalized = cleaned + " LIMIT " + maxRows;
            warnings.add("Auto-appended LIMIT " + maxRows + " to protect memory and query latency");
        }

        return new ValidationResult(errors.isEmpty(), errors.isEmpty() ? normalized : "", errors, warnings, referencedTables);
    }

    /**
     * Checks SELECT projection lists for bare {@code *}, {@code DISTINCT *}, or {@code alias.*}
     * while allowing {@code COUNT(*)} and arithmetic multiplication like {@code a * b}.
     */
    static boolean containsSelectStar(String maskedSql) {
        for (String list : extractSelectLists(maskedSql)) {
            for (String item : splitTopLevel(list, ',')) {
                String trimmed = item.trim().replaceFirst("(?i)^(?:distinct|all)\\s+", "").trim();
                if ("*".equals(trimmed) || trimmed.matches("(?i)^[`\"a-z_][`\"a-z0-9_]*\\.\\*$")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> extractSelectLists(String maskedSql) {
        List<String> lists = new ArrayList<>();
        Pattern sel = Pattern.compile("(?i)\\bselect\\b");
        Matcher m = sel.matcher(maskedSql);
        while (m.find()) {
            int start = m.end();
            int depth = 0;
            int end = maskedSql.length();
            for (int i = start; i < maskedSql.length(); i++) {
                char c = maskedSql.charAt(i);
                if (c == '(') depth++;
                else if (c == ')') {
                    if (depth == 0) {
                        end = i;
                        break;
                    }
                    depth--;
                } else if (depth == 0 && matchesKeywordAt(maskedSql, i, "from")) {
                    end = i;
                    break;
                }
            }
            lists.add(maskedSql.substring(start, end));
        }
        return lists;
    }

    static String stripFunctionInternalFrom(String maskedSql) {
        String current = maskedSql;
        for (int pass = 0; pass < 4; pass++) {
            Matcher m = FUNCTION_INTERNAL_FROM.matcher(current);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (m.find()) {
                // Keep exact length by replacing 'from' with 4 spaces
                String inner = m.group(2).replaceAll("(?i)\\bfrom\\b", "    ");
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + "(" + inner + ")"));
                changed = true;
            }
            m.appendTail(sb);
            current = sb.toString();
            if (!changed) break;
        }
        return current;
    }

    private static String stripFunctionInternalFromKeepingOffsets(String cleanedSql, String maskedSql) {
        // Length-preserving replacement of function-internal FROM keywords using masked positions
        String strippedMasked = stripFunctionInternalFrom(maskedSql);
        if (strippedMasked.length() != cleanedSql.length()) {
            return cleanedSql;
        }
        char[] out = cleanedSql.toCharArray();
        for (int i = 0; i < out.length; i++) {
            if (maskedSql.charAt(i) != strippedMasked.charAt(i) && strippedMasked.charAt(i) == ' ') {
                out[i] = ' ';
            }
        }
        return new String(out);
    }

    /**
     * Blocker-3 fix: parses EVERY FROM clause completely through JOIN chains AND trailing comma joins
     * (stopping only at WHERE/GROUP/HAVING/ORDER/LIMIT/FETCH/UNION/INTERSECT/EXCEPT/WINDOW/QUALIFY or unmatched ')').
     */
    static List<TableOccurrence> extractAllTableOccurrences(String maskedNoFuncFrom) {
        List<TableOccurrence> refs = new ArrayList<>();
        Pattern fromPattern = Pattern.compile("(?i)\\bfrom\\b");
        Matcher fm = fromPattern.matcher(maskedNoFuncFrom);
        while (fm.find()) {
            int start = fm.end();
            int depth = 0;
            int end = maskedNoFuncFrom.length();
            for (int i = start; i < maskedNoFuncFrom.length(); i++) {
                char c = maskedNoFuncFrom.charAt(i);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    if (depth == 0) {
                        end = i;
                        break;
                    }
                    depth--;
                } else if (depth == 0 && Character.isLetter(c)
                        && (i == start || !isIdentChar(maskedNoFuncFrom.charAt(i - 1)))) {
                    int j = i;
                    while (j < maskedNoFuncFrom.length() && isIdentChar(maskedNoFuncFrom.charAt(j))) j++;
                    String word = maskedNoFuncFrom.substring(i, j).toLowerCase(Locale.ROOT);
                    if (FROM_CLAUSE_TERMINATORS.contains(word)) {
                        end = i;
                        break;
                    }
                    i = j - 1;
                }
            }
            String fromSegment = maskedNoFuncFrom.substring(start, end);
            for (String item : splitTopLevel(fromSegment, ',')) {
                parseFromItemTables(item, refs);
            }
        }
        return refs;
    }

    private static void parseFromItemTables(String item, List<TableOccurrence> out) {
        String trimmed = item.trim();
        if (trimmed.isEmpty()) return;
        // 1) Leading table reference of this comma-separated FROM item (if not a derived table subquery)
        if (!trimmed.startsWith("(")) {
            Matcher leading = Pattern.compile(
                    "(?i)^([`\"a-z0-9_.]+)(?:\\s+(?:as\\s+)?([a-z_][a-z0-9_]*))?").matcher(trimmed);
            if (leading.find()) {
                String tbl = cleanIdent(leading.group(1));
                String alias = cleanAlias(leading.group(2));
                if (!tbl.isEmpty()) {
                    out.add(new TableOccurrence(tbl, alias));
                }
            }
        }
        // 2) Every explicit JOIN <tableRef> [AS] [alias] at top-level of this FROM item
        String topItem = blankAllParentheses(trimmed);
        Matcher jm = JOIN_TABLE_REF.matcher(topItem);
        while (jm.find()) {
            String tbl = cleanIdent(jm.group(1));
            String alias = cleanAlias(jm.group(2));
            if (!tbl.isEmpty() && !tbl.startsWith("(")) {
                out.add(new TableOccurrence(tbl, alias));
            }
        }
    }

    private static String cleanIdent(String raw) {
        if (raw == null) return "";
        return raw.replace("`", "").replace("\"", "").trim().toLowerCase(Locale.ROOT);
    }

    private static String cleanAlias(String raw) {
        if (raw == null) return null;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return (lower.isEmpty() || NON_ALIAS_KEYWORDS.contains(lower)) ? null : lower;
    }

    /**
     * Major-2 fix: Per-scope declared column whitelist validation supporting BOTH explicit {@code AS alias}
     * and implicit aliases ({@code SUM(amount) total}, {@code region r}), and validating physical-table CTE bodies
     * even when CTEs are present in the query.
     */
    private void validateDeclaredColumnsPerScope(List<QueryScope> scopes,
                                                 DomainContext domainContext,
                                                 Set<String> ctes,
                                                 List<String> errors) {
        for (QueryScope scope : scopes) {
            List<TableOccurrence> topRefs = extractAllTableOccurrences(scope.maskedTopLevel());
            if (topRefs.isEmpty()) continue;

            boolean referencesCte = false;
            List<DatasetDefinition> scopeDatasets = new ArrayList<>();
            Set<String> tableAndAliases = new HashSet<>(ctes);

            for (TableOccurrence occ : topRefs) {
                if (ctes.contains(occ.tableName())) {
                    referencesCte = true;
                    tableAndAliases.add(occ.tableName());
                    if (occ.alias() != null) tableAndAliases.add(occ.alias());
                    continue;
                }
                Optional<DatasetDefinition> ds = domainContext.findDataset(occ.tableName());
                if (ds.isPresent()) {
                    scopeDatasets.add(ds.get());
                    tableAndAliases.add(ds.get().tableName().toLowerCase(Locale.ROOT));
                    if (occ.alias() != null) tableAndAliases.add(occ.alias());
                }
            }
            if (scopeDatasets.isEmpty()) continue;

            boolean allDeclareColumns = scopeDatasets.stream().allMatch(d -> !d.columns().isEmpty());
            if (!allDeclareColumns) continue;

            Set<String> allowedCols = new HashSet<>();
            for (DatasetDefinition ds : scopeDatasets) {
                for (DatasetDefinition.ColumnDefinition col : ds.columns()) {
                    allowedCols.add(col.name().toLowerCase(Locale.ROOT));
                }
            }

            // Collect explicit (AS alias) AND implicit (SUM(x) total / col alias) SELECT output aliases
            Set<String> outputAliases = extractSelectOutputAliases(scope.maskedTopLevel());

            // 1) Validate qualified references (qualifier.col) on physical tables
            Pattern qualCol = Pattern.compile("(?i)\\b([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)\\b");
            Matcher qm = qualCol.matcher(scope.maskedTopLevel());
            while (qm.find()) {
                String qualifier = qm.group(1).toLowerCase(Locale.ROOT);
                String col = qm.group(2).toLowerCase(Locale.ROOT);
                if (ctes.contains(qualifier)) continue;
                if (tableAndAliases.contains(qualifier) && !allowedCols.contains(col)) {
                    errors.add("Column '" + qualifier + "." + col + "' is not in the declared dataset column whitelist");
                }
            }

            // 2) Validate unqualified identifiers when this scope directly queries physical tables (no CTE in its FROM)
            if (!referencesCte) {
                String strippedQual = qualCol.matcher(scope.maskedTopLevel()).replaceAll(" ");
                // Strip CTE declarations (WITH name AS (...)) and FROM/JOIN table/alias declarations
                String withoutCteHeader = strippedQual.replaceFirst("(?is)^\\s*with\\s+.*?\\bselect\\b", "SELECT");
                String withoutFromTables = stripFromTableDeclarations(withoutCteHeader);

                Pattern identPat = Pattern.compile("(?i)(?<![a-z0-9_.])([a-z_][a-z0-9_]*)(?![a-z0-9_.]|\\s*\\()");
                Matcher im = identPat.matcher(withoutFromTables);
                while (im.find()) {
                    String tok = im.group(1).toLowerCase(Locale.ROOT);
                    if (SQL_KEYWORDS_AND_FUNCS.contains(tok) || allowedCols.contains(tok)
                            || tableAndAliases.contains(tok) || outputAliases.contains(tok)) {
                        continue;
                    }
                    errors.add("Column '" + tok + "' is not in the declared dataset column whitelist");
                }
            }
        }
    }

    private static Set<String> extractSelectOutputAliases(String maskedTopLevel) {
        Set<String> aliases = new HashSet<>();
        // Explicit AS <alias>
        Pattern explicitAs = Pattern.compile("(?i)\\bas\\s+([a-z_][a-z0-9_]*)\\b");
        Matcher em = explicitAs.matcher(maskedTopLevel);
        while (em.find()) {
            aliases.add(em.group(1).toLowerCase(Locale.ROOT));
        }
        // Implicit trailing alias in SELECT list items: e.g., "SUM(amount) total" or "region r" or "a.region reg"
        for (String selectList : extractSelectLists(maskedTopLevel)) {
            for (String item : splitTopLevel(selectList, ',')) {
                String trimmed = item.trim();
                if (trimmed.isEmpty()) continue;
                // Case A: ends with ") <alias>" (e.g. SUM(amount) total, CASE ... END flag)
                Matcher afterParenOrEnd = Pattern.compile("(?i)(?:\\)|\\bend)\\s+([a-z_][a-z0-9_]*)\\s*$").matcher(trimmed);
                if (afterParenOrEnd.find()) {
                    String cand = afterParenOrEnd.group(1).toLowerCase(Locale.ROOT);
                    if (!SQL_KEYWORDS_AND_FUNCS.contains(cand)) {
                        aliases.add(cand);
                        continue;
                    }
                }
                // Case B: "<colRef> <alias>" where <colRef> is an identifier/qualified column and <alias> is a single trailing ident
                Matcher implicitColAlias = Pattern.compile(
                        "(?i)^(?:distinct\\s+|all\\s+)?(?:[a-z_][a-z0-9_]*\\.)?[a-z_][a-z0-9_]*\\s+([a-z_][a-z0-9_]*)\\s*$")
                        .matcher(trimmed);
                if (implicitColAlias.find()) {
                    String cand = implicitColAlias.group(1).toLowerCase(Locale.ROOT);
                    if (!SQL_KEYWORDS_AND_FUNCS.contains(cand)) {
                        aliases.add(cand);
                    }
                }
            }
        }
        return aliases;
    }

    private static String stripFromTableDeclarations(String sql) {
        // Remove table name + optional alias after FROM, JOIN, or comma inside FROM clause, preserving ON predicates
        String out = sql.replaceAll("(?i)\\b(?:from|join)\\s+[`\"a-z0-9_.]+(?:\\s+(?:as\\s+)?(?!(?:where|group|having|order|limit|fetch|union|intersect|except|join|inner|left|right|full|cross|natural|on|using)\\b)[a-z_][a-z0-9_]*)?", " ");
        return out;
    }

    /**
     * Blocker-2 & Major-1 fix:
     * - Checks ONLY scopes whose own top-level FROM/JOIN references {@code ds} (avoiding CTE/derived-table false positives);
     * - Splits top-level WHERE by top-level AND into strict conjuncts (rejecting top-level OR);
     * - Requires every table occurrence / self-join alias of {@code ds} to have its own strict top-level equality
     *   conjunct {@code [alias.]tenantCol = 'tenantId'} (blocking (tenant_id='x' OR 1=1), NOT(...), CASE WHEN...);
     * - Rejects any comparison on {@code tenantCol} referencing another tenant anywhere in the WHERE clause.
     */
    private void validateTenantIsolationAcrossScopes(List<QueryScope> scopes,
                                                     DatasetDefinition ds,
                                                     String tenantId,
                                                     List<String> errors) {
        String targetTable = ds.tableName().toLowerCase(Locale.ROOT);
        String tenantCol = ds.tenantColumn();

        Pattern strictTenantConjunct = Pattern.compile(
                "(?i)^\\s*(?:([a-z_][a-z0-9_]*)\\.)?" + Pattern.quote(tenantCol)
                        + "\\s*=\\s*'" + Pattern.quote(tenantId) + "'\\s*$");
        Pattern anyTenantComp = Pattern.compile(
                "(?i)(?:\\b[a-z_][a-z0-9_]*\\.)?\\b" + Pattern.quote(tenantCol)
                        + "\\s*(?:=|!=|<>|in\\s*\\(|not\\s+in\\s*\\(|like)\\s*([^)\\s,;]+)");

        for (QueryScope scope : scopes) {
            List<TableOccurrence> dsOccurrences = extractAllTableOccurrences(scope.maskedTopLevel()).stream()
                    .filter(occ -> occ.tableName().equals(targetTable))
                    .toList();
            if (dsOccurrences.isEmpty()) {
                continue;
            }

            String[] wherePair = extractTopLevelWhere(scope.rawTopLevel(), scope.maskedTopLevel());
            if (wherePair == null) {
                errors.add("Every query branch referencing '" + ds.tableName()
                        + "' must include WHERE " + tenantCol + " = '" + tenantId + "'");
                continue;
            }
            String rawWhere = wherePair[0];
            String maskedWhere = wherePair[1];

            if (hasTopLevelOr(maskedWhere)) {
                errors.add("Top-level OR in WHERE clause is forbidden on tenant-isolated dataset '"
                        + ds.tableName() + "'; parenthesize OR predicates inside AND (...)");
            }

            // Reject any reference to another tenant value anywhere in WHERE
            Matcher tm = anyTenantComp.matcher(rawWhere);
            while (tm.find()) {
                String rhs = tm.group(1).trim();
                if (!("'" + tenantId + "'").equalsIgnoreCase(rhs)) {
                    errors.add("Disallowed tenant filter predicate on '" + tenantCol + "': only '"
                            + tenantId + "' is permitted");
                }
            }

            // Split top-level WHERE into strict AND conjuncts
            List<String[]> conjuncts = splitTopLevelAnd(rawWhere, maskedWhere);
            Set<String> matchedQualifiers = new HashSet<>();
            boolean hasUnqualifiedMatch = false;

            for (String[] conj : conjuncts) {
                String candidate = stripRedundantSimpleParens(conj[0]);
                if (candidate == null) {
                    continue;
                }
                Matcher m = strictTenantConjunct.matcher(candidate);
                if (m.matches()) {
                    String qual = m.group(1);
                    if (qual == null || qual.isBlank()) {
                        hasUnqualifiedMatch = true;
                    } else {
                        matchedQualifiers.add(qual.toLowerCase(Locale.ROOT));
                    }
                }
            }

            if (dsOccurrences.size() == 1) {
                TableOccurrence only = dsOccurrences.get(0);
                boolean satisfied = hasUnqualifiedMatch
                        || matchedQualifiers.contains(only.effectiveQualifier())
                        || matchedQualifiers.contains(targetTable);
                if (!satisfied) {
                    errors.add("Query branch referencing '" + ds.tableName()
                            + "' is missing a strict top-level AND tenant filter "
                            + tenantCol + " = '" + tenantId + "'");
                }
            } else {
                // Self-join / multi-occurrence: EVERY alias must be explicitly bound by its own top-level conjunct
                for (TableOccurrence occ : dsOccurrences) {
                    String qual = occ.effectiveQualifier();
                    if (!matchedQualifiers.contains(qual)) {
                        errors.add("Self-joined table '" + ds.tableName() + "' (qualifier '" + qual
                                + "') is missing its own top-level AND tenant filter "
                                + qual + "." + tenantCol + " = '" + tenantId + "'");
                    }
                }
            }
        }
    }

    /**
     * Major-2 fix: Validates closed date filters per scope using ONLY strict top-level AND conjuncts
     * (blocking UNION branch omission and parenthesized (order_date = '...' OR 1=1) bypasses).
     */
    private void validateDateFilterAndSpanAcrossScopes(List<QueryScope> scopes,
                                                       DatasetDefinition ds,
                                                       List<String> errors) {
        String targetTable = ds.tableName().toLowerCase(Locale.ROOT);
        String col = ds.dateColumn();
        boolean basicFmt = "yyyyMMdd".equals(ds.dateFormat());
        String litRegex = basicFmt ? "'(20\\d{6})'" : "'(20\\d{2}-\\d{2}-\\d{2})'";
        DateTimeFormatter formatter = basicFmt ? DateTimeFormatter.BASIC_ISO_DATE : DateTimeFormatter.ISO_LOCAL_DATE;

        String colExpr = "(?:[a-z_][a-z0-9_]*\\.)?" + Pattern.quote(col);
        Pattern eqPat = Pattern.compile("(?i)^\\s*" + colExpr + "\\s*=\\s*" + litRegex + "\\s*$");
        Pattern inPat = Pattern.compile("(?i)^\\s*" + colExpr + "\\s+in\\s*\\(\\s*" + litRegex + "(?:\\s*,\\s*" + litRegex + ")*\\s*\\)\\s*$");
        Pattern betweenPat = Pattern.compile("(?i)^\\s*" + colExpr + "\\s+between\\s+" + litRegex + "\\s+and\\s+" + litRegex + "\\s*$");
        Pattern lowerPat = Pattern.compile("(?i)^\\s*" + colExpr + "\\s*(?:>=|>)\\s*" + litRegex + "\\s*$");
        Pattern upperPat = Pattern.compile("(?i)^\\s*" + colExpr + "\\s*(?:<=|<)\\s*" + litRegex + "\\s*$");

        for (QueryScope scope : scopes) {
            boolean usesTable = extractAllTableOccurrences(scope.maskedTopLevel()).stream()
                    .anyMatch(occ -> occ.tableName().equals(targetTable));
            if (!usesTable) continue;

            String[] wherePair = extractTopLevelWhere(scope.rawTopLevel(), scope.maskedTopLevel());
            if (wherePair == null) {
                errors.add("Every query branch referencing '" + ds.tableName()
                        + "' requires a closed date filter on '" + col + "'");
                continue;
            }
            if (hasTopLevelOr(wherePair[1])) {
                errors.add("Top-level OR in WHERE clause is forbidden on date-partitioned dataset '"
                        + ds.tableName() + "'");
            }

            List<String[]> conjuncts = splitTopLevelAnd(wherePair[0], wherePair[1]);
            boolean hasClosed = false;
            boolean hasLower = false;
            boolean hasUpper = false;
            List<LocalDate> boundDates = new ArrayList<>();

            for (String[] conj : conjuncts) {
                String candidate = stripRedundantSimpleParens(conj[0]);
                if (candidate == null) continue;

                if (eqPat.matcher(candidate).matches()
                        || inPat.matcher(candidate).matches()
                        || betweenPat.matcher(candidate).matches()) {
                    hasClosed = true;
                    extractDates(candidate, basicFmt ? BASIC_DATE : ISO_DATE, formatter, boundDates);
                } else if (lowerPat.matcher(candidate).matches()) {
                    hasLower = true;
                    extractDates(candidate, basicFmt ? BASIC_DATE : ISO_DATE, formatter, boundDates);
                } else if (upperPat.matcher(candidate).matches()) {
                    hasUpper = true;
                    extractDates(candidate, basicFmt ? BASIC_DATE : ISO_DATE, formatter, boundDates);
                }
            }

            if (!hasClosed && !(hasLower && hasUpper)) {
                errors.add("Query branch referencing '" + ds.tableName()
                        + "' requires a closed top-level AND date range on '" + col
                        + "' (format " + ds.dateFormat() + ")");
                continue;
            }
            if (boundDates.isEmpty()) {
                errors.add("Dataset '" + ds.tableName() + "' requires explicit date literals in format " + ds.dateFormat());
                continue;
            }
            LocalDate min = boundDates.stream().min(LocalDate::compareTo).orElseThrow();
            LocalDate max = boundDates.stream().max(LocalDate::compareTo).orElseThrow();
            long spanDays = ChronoUnit.DAYS.between(min, max) + 1;
            if (spanDays > ds.maxScanDays()) {
                errors.add("Date scan span (" + spanDays + " days) exceeds maxScanDays (" + ds.maxScanDays()
                        + ") for dataset '" + ds.tableName() + "'");
            }
        }
    }

    private static void extractDates(String text, Pattern pat, DateTimeFormatter fmt, List<LocalDate> out) {
        Matcher m = pat.matcher(text);
        while (m.find()) {
            try {
                out.add(LocalDate.parse(m.group(1), fmt));
            } catch (Exception ignored) {
                // ignore unparseable literals
            }
        }
    }

    /**
     * Strips purely redundant outer parentheses around a single predicate (e.g. {@code (tenant_id = 'acme')}),
     * returning {@code null} if the expression contains boolean combinators ({@code OR}, {@code NOT}, {@code CASE}, {@code WHEN}).
     */
    private static String stripRedundantSimpleParens(String rawConjunct) {
        String s = rawConjunct.trim();
        while (s.startsWith("(") && s.endsWith(")") && matchingParenEnd(s, 0) == s.length() - 1) {
            s = s.substring(1, s.length() - 1).trim();
        }
        String masked = maskStringLiterals(s);
        if (Pattern.compile("(?i)\\b(?:or|not|case|when)\\b").matcher(masked).find()) {
            return null;
        }
        return s;
    }

    private static List<QueryScope> collectQueryScopes(String rawSql, String maskedSql) {
        List<QueryScope> scopes = new ArrayList<>();
        collectScopesRecursive(rawSql, maskedSql, scopes);
        return scopes;
    }

    private static void collectScopesRecursive(String rawSql, String maskedSql, List<QueryScope> out) {
        for (String[] branch : splitQueryBranches(rawSql, maskedSql)) {
            String rawBranch = branch[0];
            String maskedBranch = branch[1];
            String[] topMaskedPair = blankSubqueryParens(rawBranch, maskedBranch);
            out.add(new QueryScope(rawBranch, maskedBranch, topMaskedPair[0], topMaskedPair[1]));

            // Recursively collect every parenthesized SELECT / WITH subquery (including CTE bodies)
            for (int i = 0; i < maskedBranch.length(); i++) {
                if (maskedBranch.charAt(i) == '(') {
                    int end = matchingParenEnd(maskedBranch, i);
                    if (end > i) {
                        String innerMasked = maskedBranch.substring(i + 1, end);
                        String trimmedLower = innerMasked.trim().toLowerCase(Locale.ROOT);
                        if (trimmedLower.startsWith("select") || trimmedLower.startsWith("with")) {
                            String innerRaw = rawBranch.substring(i + 1, end);
                            collectScopesRecursive(innerRaw, innerMasked, out);
                            i = end;
                        }
                    }
                }
            }
        }
    }

    /**
     * Replaces parenthesized SELECT/WITH subquery/CTE bodies inside a branch with equal-length spaces
     * so top-level FROM/WHERE inspection sees only this scope's own tables and predicates.
     */
    private static String[] blankSubqueryParens(String rawBranch, String maskedBranch) {
        char[] rawChars = rawBranch.toCharArray();
        char[] maskedChars = maskedBranch.toCharArray();
        for (int i = 0; i < maskedChars.length; i++) {
            if (maskedChars[i] == '(') {
                int end = matchingParenEnd(maskedBranch, i);
                if (end > i) {
                    String inner = maskedBranch.substring(i + 1, end).trim().toLowerCase(Locale.ROOT);
                    if (inner.startsWith("select") || inner.startsWith("with")) {
                        for (int k = i + 1; k < end; k++) {
                            rawChars[k] = ' ';
                            maskedChars[k] = ' ';
                        }
                        i = end;
                    }
                }
            }
        }
        return new String[]{new String(rawChars), new String(maskedChars)};
    }

    private static String blankAllParentheses(String text) {
        char[] chars = text.toCharArray();
        int depth = 0;
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] == '(') {
                depth++;
                chars[i] = ' ';
            } else if (chars[i] == ')') {
                if (depth > 0) depth--;
                chars[i] = ' ';
            } else if (depth > 0) {
                chars[i] = ' ';
            }
        }
        return new String(chars);
    }

    private static int matchingParenEnd(String text, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /**
     * Minor-2 fix: case-insensitive handling of {@code UNION [ALL|DISTINCT]}, {@code INTERSECT}, and {@code EXCEPT}.
     */
    private static List<String[]> splitQueryBranches(String rawSql, String maskedSql) {
        List<String[]> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        int len = maskedSql.length();
        for (int i = 0; i < len; i++) {
            char c = maskedSql.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0 && (matchesKeywordAt(maskedSql, i, "union")
                    || matchesKeywordAt(maskedSql, i, "intersect")
                    || matchesKeywordAt(maskedSql, i, "except"))) {
                out.add(new String[]{rawSql.substring(start, i), maskedSql.substring(start, i)});
                int skip = matchesKeywordAt(maskedSql, i, "union") ? 5
                        : (matchesKeywordAt(maskedSql, i, "except") ? 6 : 9);
                int pos = i + skip;
                while (pos < len && Character.isWhitespace(maskedSql.charAt(pos))) pos++;
                if (matchesKeywordAt(maskedSql, pos, "all")) {
                    pos += 3;
                } else if (matchesKeywordAt(maskedSql, pos, "distinct")) {
                    pos += 8;
                }
                start = pos;
                i = pos - 1;
            }
        }
        out.add(new String[]{rawSql.substring(start), maskedSql.substring(start)});
        return out;
    }

    private static String[] extractTopLevelWhere(String rawBranch, String maskedBranch) {
        int depth = 0;
        int whereStart = -1;
        for (int i = 0; i < maskedBranch.length(); i++) {
            char c = maskedBranch.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0 && matchesKeywordAt(maskedBranch, i, "where")) {
                whereStart = i + 5;
                break;
            }
        }
        if (whereStart < 0) return null;
        int end = maskedBranch.length();
        depth = 0;
        for (int i = whereStart; i < maskedBranch.length(); i++) {
            char c = maskedBranch.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0 && (matchesKeywordAt(maskedBranch, i, "group")
                    || matchesKeywordAt(maskedBranch, i, "having")
                    || matchesKeywordAt(maskedBranch, i, "order")
                    || matchesKeywordAt(maskedBranch, i, "limit")
                    || matchesKeywordAt(maskedBranch, i, "fetch"))) {
                end = i;
                break;
            }
        }
        return new String[]{rawBranch.substring(whereStart, end), maskedBranch.substring(whereStart, end)};
    }

    /**
     * Splits a WHERE clause into top-level {@code AND} conjuncts while keeping {@code BETWEEN a AND b} intact.
     */
    private static List<String[]> splitTopLevelAnd(String rawWhere, String maskedWhere) {
        List<String[]> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        boolean pendingBetweenAnd = false;
        for (int i = 0; i < maskedWhere.length(); i++) {
            char c = maskedWhere.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0) {
                if (matchesKeywordAt(maskedWhere, i, "between")) {
                    pendingBetweenAnd = true;
                    i += 6;
                } else if (matchesKeywordAt(maskedWhere, i, "and")) {
                    if (pendingBetweenAnd) {
                        pendingBetweenAnd = false;
                        i += 2;
                    } else {
                        out.add(new String[]{rawWhere.substring(start, i), maskedWhere.substring(start, i)});
                        start = i + 3;
                        i += 2;
                    }
                }
            }
        }
        out.add(new String[]{rawWhere.substring(start), maskedWhere.substring(start)});
        return out;
    }

    private static boolean hasTopLevelOr(String maskedWhere) {
        int depth = 0;
        for (int i = 0; i < maskedWhere.length(); i++) {
            char c = maskedWhere.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0 && matchesKeywordAt(maskedWhere, i, "or")) {
                return true;
            }
        }
        return false;
    }

    private static List<String> splitTopLevel(String input, char delimiter) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (c == delimiter && depth == 0) {
                parts.add(input.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(input.substring(start));
        return parts;
    }

    private static boolean matchesKeywordAt(String text, int index, String keyword) {
        int len = keyword.length();
        if (index + len > text.length()) return false;
        if (index > 0 && isIdentChar(text.charAt(index - 1))) return false;
        if (index + len < text.length() && isIdentChar(text.charAt(index + len))) return false;
        return text.regionMatches(true, index, keyword, 0, len);
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /**
     * Blocker-1: Detects any {@code \'} sequence inside a single-quoted string literal
     * (using ANSI SQL scanning rules) so dialect-dependent backslash-quote escapes are fail-closed rejected.
     */
    static boolean containsBackslashQuoteInLiteral(String sql) {
        boolean inSingle = false;
        int len = sql.length();
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (inSingle) {
                if (c == '\\' && i + 1 < len && sql.charAt(i + 1) == '\'') {
                    return true;
                }
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        i++; // ANSI escaped quote ''
                    } else {
                        inSingle = false;
                    }
                }
            } else {
                if (c == '\'') {
                    inSingle = true;
                } else if (c == '#') {
                    while (i < len && sql.charAt(i) != '\n') i++;
                } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                    i += 2;
                    while (i < len && sql.charAt(i) != '\n') i++;
                } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                    i += 2;
                    while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                    i++;
                }
            }
        }
        return false;
    }

    /**
     * Strips {@code --}, {@code /* ... *\/}, and {@code #} comments outside single-quoted literals,
     * honoring strictly ANSI SQL {@code ''} escaping (never backslash escaping).
     */
    static String stripComments(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        boolean inSingle = false;
        int len = sql.length();
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (inSingle) {
                out.append(c);
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        out.append(sql.charAt(++i));
                    } else {
                        inSingle = false;
                    }
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                out.append(c);
            } else if (c == '#') {
                while (i < len && sql.charAt(i) != '\n') i++;
                out.append(' ');
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n') i++;
                out.append(' ');
            } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i++;
                out.append(' ');
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * Masks string literal interiors with spaces of equal length (strictly ANSI {@code ''} escaping)
     * so character indices align between {@code cleanedSql} and {@code maskedSql}.
     */
    static String maskStringLiterals(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        boolean inSingle = false;
        int len = sql.length();
        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        out.append("  ");
                        i++;
                    } else {
                        inSingle = false;
                        out.append('\'');
                    }
                } else {
                    out.append(' ');
                }
            } else {
                if (c == '\'') {
                    inSingle = true;
                    out.append('\'');
                } else {
                    out.append(c);
                }
            }
        }
        return out.toString();
    }
}
