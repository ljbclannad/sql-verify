package com.kairui.tools.sqlverify.report;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONWriter;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 将正式 JSON 中已执行条目按失败优先转换为 CSV；转换失败不修改 JSON 或已有 CSV。 */
public final class CsvReportGenerator {
    private static final List<String> HEADERS = List.of("序号", "用例ID", "类型", "运行结果", "SQL", "源库执行报错", "目标库执行报错",
            "源库状态", "目标库状态", "源库错误阶段", "源库SQLState", "源库错误码", "目标库错误阶段", "目标库SQLState",
            "目标库错误码", "参数(JSON)", "原始SQL", "条件替换说明(JSON)", "验证范围", "比较结论", "比较详情(JSON)",
            "源库结果(JSON)", "目标库结果(JSON)", "未执行原因", "源库回滚", "源库恢复", "源库清理",
            "目标库回滚", "目标库恢复", "目标库清理", "源库未执行原因", "目标库未执行原因", "DML验证结论");

    /** 先确认模式，再流式转换；每次内存仅持有当前 SQL 的证据。 */
    public Path generate(Path report) throws IOException {
        Path input = report.toAbsolutePath();
        ReportJsonStream.Metadata metadata = ReportJsonStream.read(input, entry -> { });
        boolean dml = "cases".equals(metadata.arrayName());
        boolean single = "SINGLE_QUERY".equals(metadata.fields().get("mode"));
        Path output = input.resolveSibling("verification.csv");
        Path temporary = Files.createTempFile(input.getParent(), ".verification-csv-", ".tmp");
        try {
            try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                writer.write('\ufeff');
                row(writer, HEADERS);
                for (boolean successGroup : new boolean[] {false, true}) {
                    ReportJsonStream.read(input, entry -> {
                        if (ReportEntries.included(entry, dml, single) && ReportEntries.successful(entry, dml, single) == successGroup)
                            row(writer, values(entry, dml, single));
                    });
                }
            }
            try { Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING);
            }
            return output;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static List<String> values(Map<String, Object> entry, boolean dml, boolean single) {
        Map<?, ?> source = map(entry.get("source"));
        Map<?, ?> target = map(entry.get(single ? "execution" : "target"));
        Map<?, ?> comparison = map(entry.get("comparison"));
        Map<String, String> cells = new LinkedHashMap<>();
        cells.put("序号", text(entry.get("sequence")));
        cells.put("用例ID", text(entry.get("id")));
        cells.put("类型", dml ? "DML" : single ? "单库查询" : "查询");
        cells.put("运行结果", ReportEntries.successful(entry, dml, single) ? "成功" : "失败");
        cells.put("源库状态", single ? "NOT_APPLICABLE" : status(source, dml));
        cells.put("目标库状态", status(target, dml));
        cells.put("源库结果(JSON)", single ? "不适用" : result(source, dml));
        cells.put("目标库结果(JSON)", result(target, dml));
        cells.put("SQL", text(entry.get("sql")));
        cells.put("参数(JSON)", entry.containsKey("parameters") ? json(entry.get("parameters")) : "未记录");
        cells.put("比较结论", text(comparison.get("status")));
        cells.put("比较详情(JSON)", json(entry.get("comparison")));
        for (String sideName : List.of("源库", "目标库")) {
            Map<?, ?> side = "源库".equals(sideName) ? source : target;
            cells.put(sideName + "错误阶段", errors(side, "stage"));
            cells.put(sideName + "SQLState", errors(side, "sqlState"));
            cells.put(sideName + "错误码", errors(side, "vendorCode"));
            cells.put(sideName + "执行报错", errors(side, "message"));
            cells.put(sideName + "回滚", text(side.get("rollback")));
            cells.put(sideName + "恢复", text(side.get("restoration")));
            cells.put(sideName + "清理", text(side.get("cleanup")));
            cells.put(sideName + "未执行原因", text(side.get("reason")));
        }
        cells.put("未执行原因", text(entry.get("reason")));
        cells.put("DML验证结论", text(entry.get("verification")));
        Map<?, ?> fallback = map(entry.get("parameterFallback"));
        cells.put("原始SQL", text(fallback.get("originalSql")));
        cells.put("条件替换说明(JSON)", fallback.isEmpty() ? "" : json(fallback));
        cells.put("验证范围", text(entry.get("verificationScope")));
        return HEADERS.stream().map(key -> cells.getOrDefault(key, "")).toList();
    }

    private static String status(Map<?, ?> side, boolean dml) {
        Object value = side.get(dml ? "execution" : "status");
        return value == null ? "NOT_EXECUTED" : text(value);
    }

    /** 区分未记录、显式 null、空结果 []；保留列信息和截断标记，避免把前缀当作完整结果。 */
    private static String result(Map<?, ?> side, boolean dml) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : dml ? List.of("affectedRows", "before", "after", "restored", "baseline", "baselineReason",
                "baselineDifferences", "assertion", "assertionReason", "assertionDifferences", "restorationReason",
                "restorationDifferences", "cleanupReason", "close", "readTransactionRollback")
                : List.of("columns", "rows", "readRows", "hasMore", "exhausted", "executeMillis", "readMillis")) {
            if (side.containsKey(key)) result.put(key, side.get(key));
        }
        return result.isEmpty() ? "未记录" : json(result);
    }

    private static String errors(Map<?, ?> side, String field) {
        if (side.get("errors") instanceof List<?> list) {
            List<Object> values = new ArrayList<>();
            for (Object error : list) values.add(map(error).get(field));
            return json(values);
        }
        return text(map(side.get("error")).get(field));
    }

    private static Map<?, ?> map(Object value) { return value instanceof Map<?, ?> map ? map : Map.of(); }
    private static String text(Object value) { return value == null ? "" : value.toString(); }
    private static String json(Object value) {
        return JSON.toJSONString(value, JSONWriter.Feature.WriteMapNullValue, JSONWriter.Feature.WriteBigDecimalAsPlain);
    }

    /** CSV 引号解决分隔符与换行；危险开头另加文本前缀，原始值继续保存在 JSON。 */
    private static void row(BufferedWriter writer, List<String> cells) throws IOException {
        for (int index = 0; index < cells.size(); index++) {
            if (index > 0) writer.write(',');
            String value = cells.get(index);
            String leading = value.stripLeading();
            if (!leading.isEmpty() && "=+-@".indexOf(leading.charAt(0)) >= 0
                    || value.startsWith("\t") || value.startsWith("\r") || value.startsWith("\n")) value = "'" + value;
            writer.write('"');
            writer.write(value.replace("\"", "\"\""));
            writer.write('"');
        }
        writer.write("\r\n");
    }
}
