package com.kairui.tools.sqlverify.query;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlquery.QueryManifestReader;
import com.kairui.tools.sqlverify.config.VerificationConfig;
import com.kairui.tools.sqlverify.report.CsvReportGenerator;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 条件改写仍真正执行，空结果、非空聚合及数据库错误分别保留，不扩大兼容性结论。 */
class ParameterFallbackReportTest {
    @TempDir Path directory;

    private Map<String, Object> query(String id, String projection) {
        String original = "SELECT " + projection + " FROM SYSTEM_RANGE(1, 3) WHERE X=?";
        return Map.of("id", id, "sql", "SELECT " + projection + " FROM SYSTEM_RANGE(1, 3) WHERE 1=0",
                "parameterFallback", Map.of("mode", "PREDICATE_FALSE", "originalSql", original,
                        "reason", "源侧采样为空，无法恢复参数", "replacements", List.of(Map.of(
                                "originalExpression", "X=?", "replacement", "1=0", "parameterIndexes", List.of(1)))));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void executesFallbackAndKeepsOriginalSqlAndLimitedScopeInBothModes(boolean single) throws Exception {
        Path input = directory.resolve("queries.json");
        Files.writeString(input, JSON.toJSONString(Map.of("queries", List.of(query("empty", "X"),
                query("aggregate", "COUNT(*)"), query("unsupported", "UNKNOWN_COMPATIBILITY_FUNCTION(X)")))));
        Map<String, Object> datasource = Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", "jdbc:h2:mem:fallback",
                "username", "sa", "passwordEnv", "VERIFY_PASSWORD");
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("queries", "queries.json", "output", "reports"));
        if (single) { settings.put("mode", "single"); settings.put("datasource", datasource); }
        else settings.put("datasources", Map.of("source", datasource, "target", datasource));
        Path configFile = directory.resolve("verification.json");
        Files.writeString(configFile, JSON.toJSONString(settings));
        VerificationConfig config = VerificationConfig.read(configFile, Map.of("VERIFY_PASSWORD", "fixture-secret"));
        VerificationRun.Result result = new VerificationRun().run(config, new QueryManifestReader().read(input));
        assertEquals(3, result.queryCount());
        assertEquals(0, result.invalidQueries());
        assertEquals(single ? 1 : 2, result.failedSides());
        JSONObject report = JSON.parseObject(Files.readString(result.report()));
        for (Object value : report.getJSONArray("queries")) {
            JSONObject entry = (JSONObject) value;
            assertTrue(entry.getJSONObject("parameterFallback").getString("originalSql").contains("X=?"));
            assertTrue(entry.getString("verificationScope").contains("未验证被替换条件"));
            assertEquals("unsupported".equals(entry.getString("id")) ? "FAILED" : "SUCCESS",
                    entry.getJSONObject(single ? "execution" : "target").getString("status"));
            if (!single) {
                JSONObject comparison = entry.getJSONObject("comparison");
                assertEquals("INCONCLUSIVE", comparison.getString("status"));
                assertTrue(comparison.getString("reason").contains("1=0"));
                if ("aggregate".equals(entry.getString("id"))) {
                    assertEquals("MATCH", comparison.getString("observedStatus"));
                    assertEquals(1, comparison.getIntValue("sourceRows"));
                }
            }
        }
        String csv = Files.readString(new CsvReportGenerator().generate(result.report()));
        assertTrue(csv.contains("原始SQL"));
        assertTrue(csv.contains("条件替换说明(JSON)"));
        assertTrue(csv.contains("验证范围"));
        assertTrue(csv.contains("X=?"));
        assertTrue(csv.contains("PREDICATE_FALSE"));
        // H2 在准备阶段拒绝未知函数，两侧均未进入 execute，不进入执行报告。
        assertEquals(2, report.getJSONArray("queries").size());
        assertFalse(csv.contains("UNKNOWN_COMPATIBILITY_FUNCTION"));
        assertEquals(2, csv.lines().filter(line -> line.contains("\"成功\"")).count());
        assertEquals(0, csv.lines().filter(line -> line.contains("\"失败\"")).count());
    }
}
