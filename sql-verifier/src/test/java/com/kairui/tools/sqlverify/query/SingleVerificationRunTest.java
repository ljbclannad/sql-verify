package com.kairui.tools.sqlverify.query;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlquery.QueryManifestReader;
import com.kairui.tools.sqlverify.config.VerificationConfig;
import com.kairui.tools.sqlverify.report.CsvReportGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 单库入口全量执行、连接保护及 JSON/CSV 回归，不接受旧筛选或预算参数。 */
class SingleVerificationRunTest {
    @TempDir Path directory;

    private Map<String, Object> settings(String driver) throws Exception {
        Files.writeString(directory.resolve("queries.json"), JSON.toJSONString(Map.of("queries", List.of(
                Map.of("id", "empty", "sql", "SELECT 1 WHERE 1=0"),
                Map.of("id", "bad", "sql", "SELECT missing_column"),
                Map.of("id", "bound", "sql", "SELECT ?", "parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 7))),
                Map.of("id", "prefix", "sql", "SELECT X FROM SYSTEM_RANGE(1, 35)")))));
        return new LinkedHashMap<>(Map.of("mode", "single", "queries", "queries.json", "output", "reports",
                "datasource", Map.of("driverClassName", driver, "jdbcUrl", "jdbc:h2:mem:single",
                "username", "sa", "passwordEnv", "VERIFY_PASSWORD")));
    }

    private VerificationConfig read(Map<String, Object> settings) throws Exception {
        Path file = directory.resolve("verification.json");
        Files.writeString(file, JSON.toJSONString(settings));
        return VerificationConfig.read(file, Map.of("VERIFY_PASSWORD", "single-secret"));
    }

    @Test void executesEveryQuerySeriallyOrConcurrentlyAndExportsSingleSideOutcome() throws Exception {
        for (int concurrency : List.of(1, 3)) {
            VerificationConfig input = read(settings("org.h2.Driver"));
            assertTrue(input.singleMode());
            assertNull(input.source());
            assertEquals(16, input.concurrency());
            VerificationConfig config = new VerificationConfig(input.queries(), input.output(), input.rows(),
                    input.queryTimeoutSeconds(), input.maxResultBytes(), null, input.target(), concurrency, null, true);
            VerificationRun.Result result = new VerificationRun().run(config, new QueryManifestReader().read(config.queries()));
            assertFalse(result.executionSuccessful());
            assertEquals(4, result.queryCount());
            assertEquals(1, result.failedSides());
            JSONObject report = JSON.parseObject(Files.readString(result.report()));
            assertEquals("SINGLE_QUERY", report.getString("mode"));
            assertFalse(report.getBooleanValue("comparisonImplemented"));
            assertEquals(3, report.getJSONObject("summary").getIntValue("successfulQueries"));
            assertFalse(report.getJSONObject("datasources").containsKey("source"));
            for (Object value : report.getJSONArray("queries")) {
                JSONObject entry = (JSONObject) value;
                assertFalse(entry.containsKey("source"));
                assertFalse(entry.containsKey("target"));
                assertFalse(entry.containsKey("comparison"));
                if (!"bad".equals(entry.getString("id"))) assertEquals("SUCCESS", entry.getString("status"));
                if ("prefix".equals(entry.getString("id"))) assertTrue(entry.getJSONObject("execution").getBooleanValue("hasMore"));
            }
            Path csv = new CsvReportGenerator().generate(result.report());
            String document = Files.readString(csv);
            assertTrue(document.contains("单库查询"));
            assertTrue(document.contains("NOT_APPLICABLE"));
            assertEquals(3, document.lines().filter(line -> line.contains("\"成功\"")).count());
            assertEquals(0, document.lines().filter(line -> line.contains("\"失败\"")).count());
            try (var files = Files.list(result.report().getParent())) {
                assertEquals(List.of("verification.csv", "verification.json"),
                        files.map(path -> path.getFileName().toString()).sorted().toList());
            }
        }
    }

    @Test void emptyAndTruncatedQueriesPassWithoutComparisonDeclarations() throws Exception {
        VerificationConfig config = read(settings("org.h2.Driver"));
        Files.writeString(config.queries(), JSON.toJSONString(Map.of("queries", List.of(
                Map.of("id", "empty", "sql", "SELECT 1 WHERE 1=0"),
                Map.of("id", "prefix", "sql", "SELECT X FROM SYSTEM_RANGE(1, 35)")))));
        assertTrue(new VerificationRun().run(config, new QueryManifestReader().read(config.queries())).successful());
    }

    @Test void rejectsMixedModesDmlAndRemovedOptions() throws Exception {
        Map<String, Object> input = settings("org.h2.Driver");
        for (String field : List.of("datasources", "dmlCases", "comparison", "queryIds", "rows", "concurrency")) {
            Map<String, Object> invalid = new LinkedHashMap<>(input);
            invalid.put(field, "removed-or-mixed");
            assertThrows(IllegalArgumentException.class, () -> read(invalid));
        }
        input.put("mode", "unknown");
        assertThrows(IllegalArgumentException.class, () -> read(input));
    }

    @Test void invalidInputDoesNotConnectAndUnavailableConnectionsDoNotPassOrLeakSecrets() throws Exception {
        VerificationConfig config = read(settings("missing.single-secret.Driver"));
        VerificationRun.Result result = new VerificationRun().run(config, new QueryManifestReader().read(config.queries()));
        assertEquals(4, result.failedSides());
        assertFalse(result.successful());
        assertFalse(Files.readString(result.report()).contains("single-secret"));
        Files.writeString(config.queries(), "{\"queries\":[{\"id\":\"write\",\"sql\":\"DELETE FROM sample\"}]}");
        result = new VerificationRun().run(config, new QueryManifestReader().read(config.queries()));
        assertEquals(1, result.invalidQueries());
        JSONObject report = JSON.parseObject(Files.readString(result.report()));
        assertEquals("NOT_CONNECTED", report.getJSONObject("datasources").getJSONObject("target").getString("status"));
        Files.writeString(config.queries(), "{\"queries\":[]}");
        assertFalse(new VerificationRun().run(config, new QueryManifestReader().read(config.queries())).successful());
    }
}
