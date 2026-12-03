package com.kairui.tools.sqlverify.report;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CsvReportGeneratorTest {
    @TempDir Path directory;

    @Test void exportsAllEntriesAndKeepsExecutionOutcomeSeparateFromComparison() throws Exception {
        Map<String, Object> ok = Map.of("status", "SUCCESS", "rows", List.of());
        Map<String, Object> failed = Map.of("status", "FAILED", "error", Map.of("stage", "EXECUTE",
                "sqlState", "42000", "vendorCode", 1305, "message", "JSON_SERIALIZE 不存在"));
        List<Map<String, Object>> entries = new ArrayList<>();
        entries.add(Map.of("id", "different", "source", ok, "target", ok, "comparison", Map.of("status", "DIFFERENT")));
        entries.add(Map.of("id", "sourceFailed", "source", failed, "target", ok));
        entries.add(Map.of("id", "targetFailed", "source", ok, "target", failed));
        entries.add(Map.of("id", "notExecuted", "source", ok, "target", Map.of("status", "NOT_EXECUTED")));
        entries.add(Map.of("id", "generation", "sql", "SELECT JSON_SERIALIZE(?)", "error",
                Map.of("stage", "INPUT", "message", "参数无法生成")));
        List<Map<String, String>> rows = export(Map.of("queries", entries));
        assertEquals(4, rows.size());
        assertEquals(List.of("sourceFailed", "targetFailed", "notExecuted", "different"), rows.stream().map(row -> row.get("用例ID")).toList());
        assertEquals("成功", rows.get(3).get("运行结果"));
        assertEquals("DIFFERENT", rows.get(3).get("比较结论"));
        for (int index = 0; index < 3; index++) assertEquals("失败", rows.get(index).get("运行结果"));
        assertEquals("EXECUTE", rows.get(0).get("源库错误阶段"));
        assertEquals("42000", rows.get(0).get("源库SQLState"));
        assertEquals("1305", rows.get(1).get("目标库错误码"));
        assertTrue(rows.get(1).get("目标库执行报错").contains("JSON_SERIALIZE"));
        assertFalse(rows.get(0).containsKey("输入或生成报错"));
    }

    @Test void singleQueriesUseOnlyExecutionEvidenceAndDoNotInventSourceFailures() throws Exception {
        Map<String, Object> success = Map.of("status", "SUCCESS", "rows", List.of());
        Map<String, Object> failure = Map.of("status", "FAILED", "error", Map.of("stage", "EXECUTE", "message", "执行失败"));
        List<Map<String, String>> rows = export(Map.of("mode", "SINGLE_QUERY", "queries", List.of(
                Map.of("id", "empty", "execution", success), Map.of("id", "failed", "execution", failure),
                Map.of("id", "input", "status", "NOT_EXECUTED", "error", Map.of("message", "参数无法生成")))));
        assertEquals(2, rows.size());
        assertEquals("失败", rows.get(0).get("运行结果"));
        assertEquals("执行失败", rows.get(0).get("目标库执行报错"));
        assertEquals("成功", rows.get(1).get("运行结果"));
        assertEquals("NOT_APPLICABLE", rows.get(1).get("源库状态"));
        assertEquals("不适用", rows.get(1).get("源库结果(JSON)"));
        assertEquals("SUCCESS", rows.get(1).get("目标库状态"));
    }

    @Test void utf8BomRfc4180AndTextEscapingPreserveSqlParametersAndNullResults() throws Exception {
        String sql = "=危险,\"引号\"\r\nSELECT 中文";
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("status", "SUCCESS");
        source.put("rows", Arrays.asList(Arrays.asList(null, new BigDecimal("1234567890123456789.1250"))));
        List<Map<String, String>> rows = export(Map.of("queries", List.of(Map.of("id", "\t=危险ID", "sql", sql,
                "parameters", List.of(Map.of("jdbcType", "VARCHAR", "value", "=原值,\"引号\"\n下一行")),
                "source", source, "target", Map.of("status", "SUCCESS", "rows", List.of())),
                Map.of("id", "missing"))));
        byte[] bytes = Files.readAllBytes(directory.resolve("verification.csv"));
        assertEquals(0xef, bytes[0] & 255);
        assertEquals(0xbb, bytes[1] & 255);
        assertEquals(0xbf, bytes[2] & 255);
        assertEquals("'" + sql, rows.get(0).get("SQL"));
        assertEquals("'\t=危险ID", rows.get(0).get("用例ID"));
        assertTrue(rows.get(0).get("参数(JSON)").contains("=原值"));
        assertEquals(sql, JSON.parseObject(Files.readString(directory.resolve("verification.json")))
                .getJSONArray("queries").getJSONObject(0).getString("sql"));
        assertTrue(rows.get(0).get("源库结果(JSON)").contains("[null,1234567890123456789.1250]"));
        assertEquals("{\"rows\":[]}", rows.get(0).get("目标库结果(JSON)"));
        assertEquals(1, rows.size());
        Map<String, Object> explicitNull = new LinkedHashMap<>();
        explicitNull.put("rows", null);
        explicitNull.put("status", "SUCCESS");
        assertEquals("{\"rows\":null}", export(Map.of("queries", List.of(Map.of("source", explicitNull))))
                .get(0).get("源库结果(JSON)"));
    }

    @Test void dmlRequiresRollbackRestorationAndCleanupAndIncludesAllErrors() throws Exception {
        Map<String, Object> success = Map.of("execution", "SUCCESS", "rollback", "SUCCESS", "restoration", "PASS",
                "cleanup", "PASS", "errors", List.of(), "affectedRows", 1, "baseline", "PASS", "assertion", "PASS");
        List<Map<String, Object>> cases = new ArrayList<>();
        cases.add(Map.of("id", "ok", "source", success, "target", success, "verification", "PASS"));
        for (String field : List.of("rollback", "restoration", "cleanup")) {
            Map<String, Object> side = new LinkedHashMap<>(success);
            side.put(field, "UNKNOWN");
            cases.add(Map.of("id", field, "source", side, "target", success, "verification", "PASS"));
        }
        Map<String, Object> close = new LinkedHashMap<>(success);
        close.put("errors", List.of(Map.of("stage", "ROLLBACK", "sqlState", "08006", "vendorCode", 1, "message", "回滚失败"),
                Map.of("stage", "CLOSE", "sqlState", "08006", "vendorCode", 2, "message", "关闭失败")));
        cases.add(Map.of("id", "close", "source", success, "target", close, "verification", "PASS"));
        cases.add(Map.of("id", "delete", "verification", "NOT_EXECUTED", "error", Map.of("message", "不支持 DELETE")));
        cases.add(Map.of("id", "verification", "source", success, "target", success, "verification", "FAIL"));
        for (String field : List.of("baseline", "assertion")) {
            Map<String, Object> side = new LinkedHashMap<>(success);
            side.put(field, "FAIL");
            side.put(field + "Reason", "实际结果与预期不符");
            cases.add(Map.of("id", field, "source", success, "target", side, "verification", "PASS"));
        }
        List<Map<String, String>> rows = export(Map.of("mode", "DML_ROLLBACK", "cases", cases));
        assertEquals(8, rows.size());
        assertEquals("成功", rows.get(7).get("运行结果"));
        for (int index = 0; index < 7; index++) assertEquals("失败", rows.get(index).get("运行结果"));
        assertEquals("[\"ROLLBACK\",\"CLOSE\"]", rows.get(3).get("目标库错误阶段"));
        assertTrue(rows.get(3).get("目标库执行报错").contains("关闭失败"));
        assertTrue(rows.get(6).get("目标库结果(JSON)").contains("实际结果与预期不符"));
    }

    @Test void malformedJsonAndOutputFailureLeaveJsonAndOldCsvIntactAndNoTemporaryFiles() throws Exception {
        Path json = directory.resolve("verification.json");
        Path csv = directory.resolve("verification.csv");
        Files.writeString(json, "{\"queries\":[{}],\"queries\":[]}");
        Files.writeString(csv, "原CSV");
        assertThrows(IOException.class, () -> new CsvReportGenerator().generate(json));
        assertEquals("原CSV", Files.readString(csv));
        Files.writeString(json, "{\"queries\":[]}");
        Path nested = Files.createDirectory(directory.resolve("blocked"));
        Path blockedJson = nested.resolve("verification.json");
        Files.copy(json, blockedJson);
        Files.createDirectory(nested.resolve("verification.csv"));
        assertThrows(IOException.class, () -> new CsvReportGenerator().generate(blockedJson));
        assertTrue(Files.isRegularFile(blockedJson));
        try (var files = Files.list(nested)) { assertEquals(2, files.count()); }
        assertFalse(Files.readString(json).isEmpty());
    }

    @Test void emptyReportStillHasChineseHeader() throws Exception {
        assertEquals(List.of(), export(Map.of("queries", List.of())));
        assertTrue(Files.readString(directory.resolve("verification.csv")).startsWith("\ufeff\"序号\",\"用例ID\""));
    }

    private List<Map<String, String>> export(Map<String, Object> report) throws Exception {
        Path input = directory.resolve("verification.json");
        Files.writeString(input, JSON.toJSONString(report, JSONWriter.Feature.WriteMapNullValue,
                JSONWriter.Feature.WriteBigDecimalAsPlain));
        String csv = Files.readString(new CsvReportGenerator().generate(input));
        List<List<String>> records = parse(csv.substring(1));
        List<Map<String, String>> result = new ArrayList<>();
        for (int index = 1; index < records.size(); index++) {
            assertEquals(records.get(0).size(), records.get(index).size());
            Map<String, String> row = new LinkedHashMap<>();
            for (int column = 0; column < records.get(0).size(); column++) {
                row.put(records.get(0).get(column), records.get(index).get(column));
            }
            result.add(row);
        }
        return result;
    }

    /** 独立 CSV 状态机验证换行和双引号，没有按物理行拆分多行字段。 */
    private static List<List<String>> parse(String csv) {
        List<List<String>> records = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < csv.length(); index++) {
            char ch = csv.charAt(index);
            if (ch == '"') {
                if (quoted && index + 1 < csv.length() && csv.charAt(index + 1) == '"') { cell.append(ch); index++; }
                else quoted = !quoted;
            } else if (!quoted && (ch == ',' || ch == '\r')) {
                row.add(cell.toString()); cell.setLength(0);
                if (ch == '\r') { assertEquals('\n', csv.charAt(++index)); records.add(row); row = new ArrayList<>(); }
            } else cell.append(ch);
        }
        assertFalse(quoted);
        assertEquals("", cell.toString());
        return records;
    }
}
