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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 生成缺口不进入执行报告，但仍使整轮失败，不能被空报告或其他成功查询掩盖。 */
class GenerationIssueReportTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void generationIssuesStayOutsideReportWithoutChangingRunFailure(boolean executable) throws Exception {
        Path manifest = directory.resolve("queries.json");
        Files.writeString(manifest, JSON.toJSONString(Map.of(
                "queries", executable ? List.of(Map.of("id", "ready", "sql", "SELECT 1")) : List.of(),
                "generationIssues", List.of(Map.of("id", "missing", "sql", "SELECT JSON_SERIALIZE(data) FROM demo WHERE id=?",
                        "message", "PARAMETERS_UNAVAILABLE：未取得完整参数")))));
        Map<String, Object> datasource = Map.of("driverClassName", executable ? "org.h2.Driver" : "missing.Driver",
                "jdbcUrl", "jdbc:h2:mem:generation_issues", "username", "sa", "passwordEnv", "VERIFY_PASSWORD");
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("queries", "queries.json");
        settings.put("output", "reports");
        settings.put("datasources", Map.of("source", datasource, "target", datasource));
        Path configFile = directory.resolve("verification.json");
        Files.writeString(configFile, JSON.toJSONString(settings));
        VerificationConfig config = VerificationConfig.read(configFile, Map.of("VERIFY_PASSWORD", "fixture-secret"));
        VerificationRun.Result result = new VerificationRun().run(config, new QueryManifestReader().read(manifest));
        assertFalse(result.successful());
        assertEquals(1, result.invalidQueries());
        assertEquals(executable ? 2 : 1, result.queryCount());
        JSONObject report = JSON.parseObject(Files.readString(result.report()));
        assertEquals(executable ? 1 : 0, report.getJSONObject("summary").getIntValue("reportedQueries"));
        assertEquals(executable ? 1 : 0, report.getJSONArray("queries").size());
        assertFalse(report.getJSONObject("summary").containsKey("invalidQueries"));
        if (executable) assertEquals("ready", report.getJSONArray("queries").getJSONObject(0).getString("id"));
        if (!executable) {
            assertEquals("NOT_CONNECTED", report.getJSONObject("datasources").getJSONObject("target").getString("status"));
        }
        Path csv = new CsvReportGenerator().generate(result.report());
        String document = Files.readString(csv);
        assertFalse(document.contains("missing"));
        assertFalse(document.contains("查询未生成：PARAMETERS_UNAVAILABLE"));
        assertFalse(document.contains("JSON_SERIALIZE"));
        assertFalse(document.contains("NOT_EXECUTED"));
    }
}
