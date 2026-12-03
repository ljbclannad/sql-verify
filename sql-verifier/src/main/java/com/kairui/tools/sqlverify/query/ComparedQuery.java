package com.kairui.tools.sqlverify.query;

import com.kairui.tools.sqlquery.QueryCase;

import java.util.LinkedHashMap;
import java.util.Map;

/** 可交付的单条查询：报告载荷与类型化统计依据一起传递，不从 JSON 字段反推统计。 */
record ComparedQuery(Map<String, Object> report, int failedSides, QueryComparison.Result comparison) {
    /** 在连接所属线程完成比较及报告值转换；交付后不再保留原始行值的额外副本。 */
    static ComparedQuery compare(int sequence, int workerId, QueryCase query,
                                 QuerySideResult source, QuerySideResult target) {
        return compare(sequence, workerId, query, source, target, false);
    }

    /** 单库记录唯一执行侧；双库同时保留执行证据与独立比较结论。 */
    static ComparedQuery compare(int sequence, int workerId, QueryCase query,
                                 QuerySideResult source, QuerySideResult target, boolean singleMode) {
        if (singleMode) {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("sequence", sequence);
            report.put("workerId", workerId);
            report.put("id", query.id());
            report.put("sql", query.sql());
            report.put("parameters", query.parameters());
            appendFallback(report, query);
            Map<String, Object> execution = target.toReport();
            report.put("execution", execution);
            report.put("status", execution.get("status"));
            return new ComparedQuery(report, target.successful() ? 0 : 1, null);
        }
        // 先用原始类型化行值比较，再转换为报告；提前转成文本或脱敏可能掩盖真实差异。
        QueryComparison.Result comparison = QueryComparison.evaluate(query, source, target);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("sequence", sequence);
        report.put("workerId", workerId);
        report.put("id", query.id());
        report.put("sql", query.sql());
        report.put("parameters", query.parameters());
        appendFallback(report, query);
        report.put("source", source.toReport());
        report.put("target", target.toReport());
        report.put("comparison", comparison.toReport());
        // 执行失败侧数与最终比较结论分别统计：两侧成功执行，仍可能存在差异或无法判定。
        int failedSides = (source.successful() ? 0 : 1) + (target.successful() ? 0 : 1);
        return new ComparedQuery(report, failedSides, comparison);
    }

    /** 原条件未验证的边界随单库及双库证据一起交付，执行成功不扩大验证范围。 */
    private static void appendFallback(Map<String, Object> report, QueryCase query) {
        if (query.parameterFallback() != null) {
            report.put("parameterFallback", query.parameterFallback().toReport());
            report.put("verificationScope", "仅验证条件替换后的 SQL 执行；未验证被替换条件及原查询数据结果");
        }
    }
}
