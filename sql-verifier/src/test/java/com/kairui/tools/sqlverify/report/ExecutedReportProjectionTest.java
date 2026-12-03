package com.kairui.tools.sqlverify.report;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

class ExecutedReportProjectionTest {
    @TempDir Path directory;
    private final Map<String, Object> success = Map.of("status", "SUCCESS");

    @Test void keepsOnlyExecutedRowsFailuresFirstAndPreservesEverySqlError() throws Exception {
        Path report;
        try (ExecutionReportWriter writer = ExecutionReportWriter.open(directory, UnaryOperator.identity())) {
            writer.append(Map.of("id", "ok1", "source", success, "target", success));
            writer.append(Map.of("id", "input", "error", Map.of("stage", "INPUT", "message", "未生成")));
            writer.append(Map.of("id", "prepare", "source", failure("PREPARE"), "target", failure("BIND")));
            writer.append(Map.of("id", "failed1", "sql", "SELECT missing(?)", "parameters", List.of(1), "source", failure("EXECUTE"), "target", success));
            writer.append(Map.of("id", "ok2", "source", success, "target", success));
            writer.append(Map.of("id", "failed2", "source", success, "target", Map.of("status", "NOT_EXECUTED", "error", Map.of("stage", "CONNECT", "message", "连接失败"))));
            writer.append(Map.of("id", "read", "source", failure("READ"), "target", failure("PREPARE")));
            report = writer.finish(Map.of("createdAt", "原时间", "summary", Map.of("invalidQueries", 2)));
            assertEquals(7, writer.completedQueries());
        }
        JSONObject json = JSON.parseObject(Files.readString(report));
        assertEquals(List.of("failed1", "failed2", "read", "ok1", "ok2"), json.getJSONArray("queries").stream().map(raw -> ((JSONObject) raw).getString("id")).toList());
        assertEquals(5, json.getJSONObject("summary").getIntValue("reportedQueries"));
        assertEquals(3, json.getJSONObject("summary").getIntValue("failedQueries"));
        assertFalse(json.getJSONObject("summary").containsKey("invalidQueries"));
        assertEquals("FAILURES_FIRST", json.getJSONObject("execution").getString("resultOrder"));
        assertEquals("SELECT missing(?)", json.getJSONArray("queries").getJSONObject(0).getString("sql"));
        assertEquals("42000", json.getJSONArray("queries").getJSONObject(0).getJSONObject("source").getJSONObject("error").getString("sqlState"));
        String csv = Files.readString(new CsvReportGenerator().generate(report));
        assertTrue(csv.indexOf("failed1") < csv.indexOf("ok1"));
        assertFalse(csv.contains("输入或生成报错"));
        assertTrue(csv.startsWith("\ufeff\"序号\",\"用例ID\",\"类型\",\"运行结果\",\"SQL\",\"源库执行报错\",\"目标库执行报错\""));
    }

    @Test void normalizesExistingJsonWithoutChangingTimestampOrExecutingDatabase() throws Exception {
        Path report = directory.resolve("verification.json");
        Files.writeString(report, JSON.toJSONString(Map.of("createdAt", "原时间", "mode", "SINGLE_QUERY", "summary", Map.of("invalidQueries", 1),
                "queries", List.of(Map.of("id", "ok", "execution", success), Map.of("id", "input", "status", "NOT_EXECUTED"),
                        Map.of("id", "failed", "execution", failure("EXECUTE"))))));
        ExecutionReportWriter.normalize(report);
        JSONObject json = JSON.parseObject(Files.readString(report));
        assertEquals("原时间", json.getString("createdAt"));
        assertEquals(List.of("failed", "ok"), json.getJSONArray("queries").stream().map(raw -> ((JSONObject) raw).getString("id")).toList());
        assertEquals(2, json.getJSONObject("summary").getIntValue("reportedQueries"));
        String before = Files.readString(report);
        ExecutionReportWriter.normalize(report);
        assertEquals(before, Files.readString(report));
        try (var files = Files.list(directory)) { assertEquals(1, files.count()); }
    }

    @Test void dmlRequiresMainSqlAttemptAndKeepsCleanupFailureFirst() throws Exception {
        Map<String, Object> ok = Map.of("execution", "SUCCESS", "dmlAttempted", true, "baseline", "PASS", "assertion", "PASS", "rollback", "SUCCESS", "restoration", "PASS", "cleanup", "PASS");
        try (ExecutionReportWriter writer = ExecutionReportWriter.open(directory, UnaryOperator.identity(), "cases")) {
            writer.append(Map.of("id", "ok", "verification", "PASS", "source", ok, "target", ok));
            writer.append(Map.of("id", "before", "source", Map.of("execution", "NOT_EXECUTED", "baseline", "FAIL")));
            writer.append(Map.of("id", "prepare", "source", Map.of("execution", "FAILED", "dmlAttempted", false)));
            writer.append(Map.of("id", "cleanup", "verification", "FAIL", "source", ok, "target", ok));
            JSONObject json = JSON.parseObject(Files.readString(writer.finish(Map.of("mode", "DML_ROLLBACK"))));
            assertEquals(2, json.getJSONArray("cases").size());
            assertEquals("cleanup", json.getJSONArray("cases").getJSONObject(0).getString("id"));
            assertEquals(1, json.getJSONObject("summary").getIntValue("failed"));
        }
    }

    @Test void legacyDmlNeedsExecuteEvidenceAndComparisonCountUsesObservedRows() throws Exception {
        assertFalse(ReportEntries.included(Map.of("source", Map.of("execution", "FAILED")), true, false));
        assertTrue(ReportEntries.included(Map.of("source", Map.of("execution", "FAILED", "executeMillis", 0)), true, false));
        ReportEntries.Statistics statistics = new ReportEntries.Statistics(false, false);
        statistics.add(Map.of("source", success, "target", success,
                "comparison", Map.of("status", "INCONCLUSIVE", "observedStatus", "NOT_EVALUATED")));
        assertEquals(0, statistics.values().get("comparedQueries"));
        statistics.add(Map.of("source", success, "target", success,
                "comparison", Map.of("status", "INCONCLUSIVE", "observedStatus", "MATCH")));
        assertEquals(1, statistics.values().get("comparedQueries"));
    }

    private static Map<String, Object> failure(String stage) {
        return Map.of("status", "FAILED", "error", Map.of("stage", stage, "sqlState", "42000", "vendorCode", 1305, "message", "函数不存在"));
    }
}
