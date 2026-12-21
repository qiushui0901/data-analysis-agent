package io.dataanaagent.core.sql;

import io.dataanaagent.spi.domain.DatasetDefinition;
import io.dataanaagent.spi.domain.DomainContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SqlSafetyAndTemplateTest {

    private static DomainContext sampleDomain() {
        DatasetDefinition orders = new DatasetDefinition(
                "orders", "orders", "h2", "Orders table",
                "order_date", "yyyy-MM-dd", "tenant_id", 31, true, true,
                List.of(
                        new DatasetDefinition.ColumnDefinition("order_date", "VARCHAR", "Date", true, true, List.of()),
                        new DatasetDefinition.ColumnDefinition("tenant_id", "VARCHAR", "Tenant", true, false, List.of()),
                        new DatasetDefinition.ColumnDefinition("region", "VARCHAR", "Region", true, true, List.of()),
                        new DatasetDefinition.ColumnDefinition("amount", "DOUBLE", "Amount", false, false, List.of()),
                        new DatasetDefinition.ColumnDefinition("store_id", "BIGINT", "Store", true, true, List.of())
                )
        );
        return new DomainContext("demo", "Demo", "Demo domain", "UTC",
                List.of(orders), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of());
    }

    @Test
    void allowsValidReadOnlyQueryAndAutoAppendsLimit() {
        SqlSafetyValidator validator = new SqlSafetyValidator(500, true);
        String sql = "SELECT region, SUM(amount) AS total FROM orders "
                + "WHERE tenant_id = 'acme' AND order_date BETWEEN '2026-12-01' AND '2026-12-10' GROUP BY region";
        SqlSafetyValidator.ValidationResult res = validator.validate(sampleDomain(), "acme", sql);

        assertTrue(res.ok(), "Expected valid SQL, errors: " + res.errors());
        assertTrue(res.normalizedSql().endsWith("LIMIT 500"));
        assertFalse(res.warnings().isEmpty());
    }

    @Test
    void blocksBackslashQuoteDialectInjectionAndAllowsAnsiDoubledQuotes() {
        SqlSafetyValidator validator = new SqlSafetyValidator(500, true);
        DomainContext ctx = sampleDomain();

        // Round-2 Blocker-1: Backslash-quote lexical differential attacks MUST be fail-closed rejected
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' "
                        + "AND region = 'x\\' OR 1=1 -- ' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' "
                        + "AND region = 'x\\' OR 1=1; DROP TABLE orders; -- ' LIMIT 10").ok());

        // Standard ANSI SQL '' escaping + # line comment MUST pass
        SqlSafetyValidator.ValidationResult ansiOk = validator.validate(ctx, "acme",
                "SELECT region FROM orders # trailing comment\n"
                        + "WHERE tenant_id = 'acme' AND order_date = '2026-12-01' AND region = 'O''Brien' LIMIT 10");
        assertTrue(ansiOk.ok(), "ANSI '' escaping should pass: " + ansiOk.errors());
    }

    @Test
    void blocksCommaJoinBypassIncludingAfterJoinAndAllowsFunctionInternalFrom() {
        SqlSafetyValidator validator = new SqlSafetyValidator(500, true);
        DomainContext ctx = sampleDomain();

        // Direct comma join to unwhitelisted table
        SqlSafetyValidator.ValidationResult commaJoin = validator.validate(ctx, "acme",
                "SELECT o.region FROM orders o, secret_users s "
                        + "WHERE o.tenant_id = 'acme' AND o.order_date = '2026-12-01' LIMIT 10");
        assertFalse(commaJoin.ok(), "Comma join to unwhitelisted table must be blocked");
        assertTrue(commaJoin.errors().stream().anyMatch(e -> e.contains("secret_users")));

        // Round-2 Blocker-3: Comma join AFTER an explicit JOIN MUST also be caught!
        SqlSafetyValidator.ValidationResult postJoinComma = validator.validate(ctx, "acme",
                "SELECT o.region FROM orders o JOIN orders p ON o.region = p.region, secret_users s "
                        + "WHERE o.tenant_id = 'acme' AND p.tenant_id = 'acme' AND o.order_date = '2026-12-01' LIMIT 10");
        assertFalse(postJoinComma.ok(), "Comma join after JOIN must be blocked");
        assertTrue(postJoinComma.errors().stream().anyMatch(e -> e.contains("secret_users")));

        // Function-internal FROM (EXTRACT/TRIM) must NOT cause false table rejection
        SqlSafetyValidator.ValidationResult extractFrom = validator.validate(ctx, "acme",
                "SELECT EXTRACT(MONTH FROM order_date) AS m, TRIM(BOTH ' ' FROM region) AS r, COUNT(*) AS cnt "
                        + "FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' GROUP BY order_date, region LIMIT 10");
        assertTrue(extractFrom.ok(), "Valid EXTRACT/TRIM FROM should pass, errors: " + extractFrom.errors());
    }

    @Test
    void enforcesStrictTopLevelConjunctMultiTenantIsolationIncludingSelfJoinAndCte() {
        SqlSafetyValidator validator = new SqlSafetyValidator(500, true);
        DomainContext ctx = sampleDomain();

        // Fail-closed on null/blank tenantId
        assertFalse(validator.validate(ctx, null,
                "SELECT region FROM orders WHERE order_date = '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "   ",
                "SELECT region FROM orders WHERE order_date = '2026-12-01' LIMIT 10").ok());

        // Top-level OR escapes
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' OR 1=1 AND order_date = '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' OR tenant_id = 'victim' AND order_date = '2026-12-01' LIMIT 10").ok());

        // Round-2 Blocker-2: Parenthesized OR, NOT(...), and CASE WHEN bypasses MUST fail
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE (tenant_id = 'acme' OR 1=1) AND order_date = '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE NOT (tenant_id = 'acme') AND order_date = '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE (CASE WHEN tenant_id = 'acme' THEN 1 ELSE 1 END) = 1 AND order_date = '2026-12-01' LIMIT 10").ok());

        // Round-2 Blocker-2: Self-join missing tenant filter on alias b MUST fail; binding both a & b MUST pass
        assertFalse(validator.validate(ctx, "acme",
                "SELECT a.region FROM orders a JOIN orders b ON a.region = b.region "
                        + "WHERE a.tenant_id = 'acme' AND a.order_date = '2026-12-01' LIMIT 10").ok());
        SqlSafetyValidator.ValidationResult safeSelfJoin = validator.validate(ctx, "acme",
                "SELECT a.region FROM orders a JOIN orders b ON a.region = b.region "
                        + "WHERE a.tenant_id = 'acme' AND b.tenant_id = 'acme' AND a.order_date = '2026-12-01' LIMIT 10");
        assertTrue(safeSelfJoin.ok(), "Properly tenant-bound self-join should pass: " + safeSelfJoin.errors());

        // Safe nested OR inside AND (...)
        SqlSafetyValidator.ValidationResult safeNestedOr = validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND (region = 'EU' OR region = 'NA') AND order_date = '2026-12-01' LIMIT 10");
        assertTrue(safeNestedOr.ok(), "Nested OR inside AND (...) should pass: " + safeNestedOr.errors());

        // UNION ALL (uppercase) tenant checks
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' "
                        + "UNION ALL SELECT region FROM orders WHERE order_date = '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' "
                        + "UNION SELECT region FROM orders WHERE tenant_id = 'victim' AND order_date = '2026-12-01' LIMIT 10").ok());
        SqlSafetyValidator.ValidationResult safeUnion = validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' "
                        + "UNION ALL SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-02' LIMIT 10");
        assertTrue(safeUnion.ok(), "Tenant-isolated uppercase UNION ALL should pass: " + safeUnion.errors());

        // Round-2 Major-1: CTE querying tenant table with filter passes outer query; CTE without filter is rejected!
        SqlSafetyValidator.ValidationResult validCte = validator.validate(ctx, "acme",
                "WITH t AS (SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01') "
                        + "SELECT region FROM t LIMIT 10");
        assertTrue(validCte.ok(), "CTE with proper tenant & date filters should pass: " + validCte.errors());

        SqlSafetyValidator.ValidationResult unsafeCte = validator.validate(ctx, "acme",
                "WITH t AS (SELECT region FROM orders WHERE order_date = '2026-12-01') "
                        + "SELECT region FROM t LIMIT 10");
        assertFalse(unsafeCte.ok(), "CTE missing tenant_id filter MUST be rejected");

        // Round-3: Nested subqueries inside non-SELECT outer parentheses (scalar arithmetic & EXISTS boolean blind)
        SqlSafetyValidator.ValidationResult pocScalar = validator.validate(ctx, "acme",
                "SELECT (0 + (SELECT MAX(o.amount) FROM orders o WHERE o.region = 'VICTIM_REGION')) AS leaked "
                        + "FROM orders o WHERE o.tenant_id = 'acme' AND o.order_date = '2026-12-01' LIMIT 10");
        assertFalse(pocScalar.ok(), "Nested subquery inside (0 + (SELECT ...)) missing tenant_id MUST be rejected");

        SqlSafetyValidator.ValidationResult pocExists = validator.validate(ctx, "acme",
                "SELECT o.region FROM orders o WHERE o.tenant_id = 'acme' AND o.order_date = '2026-12-01' "
                        + "AND (1 = 1 AND EXISTS (SELECT 1 FROM orders o WHERE o.region = 'VICTIM_REGION')) LIMIT 10");
        assertFalse(pocExists.ok(), "Nested EXISTS subquery inside (1 = 1 AND EXISTS (SELECT ...)) missing tenant_id MUST be rejected");

        SqlSafetyValidator.ValidationResult legitNested = validator.validate(ctx, "acme",
                "SELECT (0 + (SELECT MAX(o2.amount) FROM orders o2 WHERE o2.tenant_id = 'acme' AND o2.order_date = '2026-12-01')) AS max_amt "
                        + "FROM orders o WHERE o.tenant_id = 'acme' AND o.order_date = '2026-12-01' LIMIT 10");
        assertTrue(legitNested.ok(), "Properly tenant- and date-bound nested subquery should pass: " + legitNested.errors());
    }

    @Test
    void enforcesPerBranchDateBoundsImplicitAliasesAndCteColumnWhitelist() {
        SqlSafetyValidator validator = new SqlSafetyValidator(500, true);
        DomainContext ctx = sampleDomain();

        // LIMIT N OFFSET M and FETCH FIRST N ROWS ONLY
        SqlSafetyValidator.ValidationResult limOff = validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' LIMIT 20 OFFSET 40");
        assertTrue(limOff.ok(), "LIMIT N OFFSET M failed: " + limOff.errors());
        assertFalse(limOff.normalizedSql().endsWith("LIMIT 500"));
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' LIMIT 600 OFFSET 0").ok());

        SqlSafetyValidator.ValidationResult fetch = validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' FETCH FIRST 25 ROWS ONLY");
        assertTrue(fetch.ok(), "FETCH FIRST failed: " + fetch.errors());
        assertFalse(fetch.normalizedSql().endsWith("LIMIT 500"));
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' FETCH NEXT 999 ROWS ONLY").ok());

        // SELECT * variants blocked
        assertFalse(validator.validate(ctx, "acme",
                "SELECT DISTINCT * FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region, * FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT o.region, o.* FROM orders o WHERE o.tenant_id = 'acme' AND o.order_date = '2026-12-01' LIMIT 10").ok());

        // Round-2 Major-2: Date filter bypass via UNION ALL second branch & parenthesized OR
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' "
                        + "UNION ALL SELECT region FROM orders WHERE tenant_id = 'acme' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND (order_date = '2026-12-01' OR 1=1) LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date >= '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date != '2026-12-01' LIMIT 10").ok());
        assertTrue(validator.validate(ctx, "acme",
                "SELECT region FROM orders WHERE tenant_id = 'acme' AND order_date >= '2026-12-01' AND order_date <= '2026-12-10' LIMIT 10").ok());

        // Round-2 Major-2: Implicit column alias allowed (no AS keyword)
        SqlSafetyValidator.ValidationResult implicitAlias = validator.validate(ctx, "acme",
                "SELECT region, SUM(amount) total FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' GROUP BY region LIMIT 10");
        assertTrue(implicitAlias.ok(), "Implicit column alias 'SUM(amount) total' should pass: " + implicitAlias.errors());

        // Round-2 Major-2: Undeclared column inside CTE body MUST still be caught!
        assertFalse(validator.validate(ctx, "acme",
                "SELECT secret_ssn FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01' LIMIT 10").ok());
        assertFalse(validator.validate(ctx, "acme",
                "WITH t AS (SELECT region, non_existent_col FROM orders WHERE tenant_id = 'acme' AND order_date = '2026-12-01') "
                        + "SELECT region FROM t LIMIT 10").ok());
    }

    @Test
    void queryTemplateSkipsProtectedColumnsAndEnforcesTenantDomainScopeBinding() {
        String authorizedSql = "SELECT region, SUM(amount) FROM orders "
                + "WHERE tenant_id = 'acme' AND order_date BETWEEN '2026-12-01' AND '2026-12-07' "
                + "AND region = 'EU' AND store_id = 42 GROUP BY region LIMIT 100";

        Optional<QueryTemplate> tplOpt = QueryTemplate.extract(
                "E1", "sql.query", "acme", "ecommerce", authorizedSql, Set.of("tenant_id"));
        assertTrue(tplOpt.isPresent());
        QueryTemplate tpl = tplOpt.get();

        assertTrue(tpl.shape().contains("tenant_id = 'acme'"));
        assertTrue(tpl.slots().values().stream().noneMatch(s -> "tenant_id".equals(s.columnName())));
        assertEquals(4, tpl.slots().size());

        String rebound = tpl.bind("sql.query", "acme", "ecommerce", Map.of(
                "date1", "2026-12-10",
                "date2", "2026-12-15",
                "val3", "NA",
                "int4", "7"
        ));
        assertTrue(rebound.contains("tenant_id = 'acme'"));
        assertTrue(rebound.contains("'2026-12-10' AND '2026-12-15'"));
        assertTrue(rebound.contains("region = 'NA'"));
        assertTrue(rebound.contains("store_id = 7"));

        assertThrows(SecurityException.class,
                () -> tpl.bind("sql.query", "victim", "ecommerce", Map.of()));
        assertThrows(SecurityException.class,
                () -> tpl.bind("sql.query", "acme", "saas", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> tpl.bind("sql.query", "acme", "ecommerce", Map.of("val3", "EU' OR '1'='1")));
        assertThrows(IllegalArgumentException.class,
                () -> tpl.bind("wrong.tool", "acme", "ecommerce", Map.of()));
    }
}
