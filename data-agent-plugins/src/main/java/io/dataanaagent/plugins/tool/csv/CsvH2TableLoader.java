package io.dataanaagent.plugins.tool.csv;

import org.h2.jdbcx.JdbcDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Loads CSV files from a directory into an embedded in-memory H2 {@link DataSource}
 * with automatic column type inference ({@code BIGINT}, {@code DOUBLE}, and {@code VARCHAR},
 * keeping ISO date strings such as {@code yyyy-MM-dd} as {@code VARCHAR} for lexicographical date comparisons),
 * enabling zero-database deployment for quickstarts and automated integration tests.
 */
public final class CsvH2TableLoader {

    private CsvH2TableLoader() {}

    public static DataSource loadDirectory(Path csvDir) throws IOException {
        JdbcDataSource ds = new JdbcDataSource();
        String dbName = "csvdb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        ds.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        try (Stream<Path> files = Files.list(csvDir)) {
            List<Path> csvFiles = files
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
                    .sorted()
                    .toList();
            try (Connection conn = ds.getConnection()) {
                for (Path csv : csvFiles) {
                    String tableName = sanitizeIdentifier(stripExtension(csv.getFileName().toString()));
                    loadCsvLines(conn, tableName, Files.readAllLines(csv, StandardCharsets.UTF_8));
                }
            } catch (SQLException ex) {
                throw new IOException("Failed loading CSV tables into H2", ex);
            }
        }
        return ds;
    }

    public static DataSource loadCsvContents(String dbNameHint, java.util.Map<String, String> fileContents) throws IOException {
        JdbcDataSource ds = new JdbcDataSource();
        String safeHint = sanitizeIdentifier(dbNameHint == null ? "csv" : dbNameHint);
        String dbName = "csvds_" + safeHint + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        ds.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        try (Connection conn = ds.getConnection()) {
            for (var entry : fileContents.entrySet()) {
                String tableName = sanitizeIdentifier(stripExtension(entry.getKey()));
                List<String> lines = java.util.Arrays.asList(entry.getValue().split("\\r?\\n"));
                loadCsvLines(conn, tableName, lines);
            }
        } catch (SQLException ex) {
            throw new IOException("Failed loading CSV contents into H2", ex);
        }
        return ds;
    }

    public static String sanitizeIdentifier(String raw) {
        String s = raw == null ? "table_1" : raw.trim().replace("\uFEFF", "").replaceAll("[^a-zA-Z0-9_]", "_").toLowerCase(Locale.ROOT);
        if (s.isEmpty() || Character.isDigit(s.charAt(0))) s = "t_" + s;
        return s;
    }

    private static void loadCsvLines(Connection conn, String tableName, List<String> rawLines) throws SQLException {
        List<String> lines = rawLines.stream()
                .map(l -> l.startsWith("\uFEFF") ? l.substring(1) : l)
                .filter(l -> !l.isBlank())
                .toList();
        if (lines.isEmpty()) return;

        List<String> headers = parseCsvLine(lines.get(0));
        List<List<String>> dataRows = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            dataRows.add(parseCsvLine(lines.get(i)));
        }

        String[] colTypes = new String[headers.size()];
        for (int c = 0; c < headers.size(); c++) {
            colTypes[c] = inferColumnType(dataRows, c);
        }

        StringBuilder ddl = new StringBuilder("CREATE TABLE ").append(tableName).append(" (");
        for (int c = 0; c < headers.size(); c++) {
            if (c > 0) ddl.append(", ");
            String colName = sanitizeIdentifier(headers.get(c));
            ddl.append(colName).append(' ').append(colTypes[c]);
        }
        ddl.append(')');
        try (Statement stmt = conn.createStatement()) {
            stmt.execute(ddl.toString());
        }

        if (dataRows.isEmpty()) return;
        String placeholders = String.join(",", java.util.Collections.nCopies(headers.size(), "?"));
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO " + tableName + " VALUES (" + placeholders + ")")) {
            for (List<String> row : dataRows) {
                for (int c = 0; c < headers.size(); c++) {
                    String val = c < row.size() ? row.get(c).trim() : "";
                    if (val.isEmpty()) {
                        ps.setObject(c + 1, null);
                    } else if ("BIGINT".equals(colTypes[c])) {
                        ps.setLong(c + 1, Long.parseLong(val));
                    } else if ("DOUBLE".equals(colTypes[c])) {
                        ps.setDouble(c + 1, Double.parseDouble(val));
                    } else {
                        ps.setString(c + 1, val);
                    }
                }
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static String inferColumnType(List<List<String>> rows, int colIdx) {
        boolean allInt = true;
        boolean allDouble = true;
        boolean hasValue = false;
        for (List<String> row : rows) {
            if (colIdx >= row.size()) continue;
            String v = row.get(colIdx).trim();
            if (v.isEmpty()) continue;
            hasValue = true;
            if (!v.matches("-?\\d+")) allInt = false;
            if (!v.matches("-?\\d+(\\.\\d+)?")) allDouble = false;
        }
        if (!hasValue) return "VARCHAR(1024)";
        if (allInt) return "BIGINT";
        if (allDouble) return "DOUBLE";
        return "VARCHAR(1024)";
    }

    static List<String> parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    current.append('"');
                    i++;
                } else if (c == '"') {
                    inQuotes = false;
                } else {
                    current.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    fields.add(current.toString());
                    current.setLength(0);
                } else {
                    current.append(c);
                }
            }
        }
        fields.add(current.toString());
        return fields;
    }

    private static String stripExtension(String name) {
        int idx = name.lastIndexOf('.');
        return idx > 0 ? name.substring(0, idx) : name;
    }
}
