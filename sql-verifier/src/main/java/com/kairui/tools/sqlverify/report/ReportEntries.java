package com.kairui.tools.sqlverify.report;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 公开报告只包含实际执行的 SQL；排序、CSV 判定及统计共用同一规则。 */
final class ReportEntries {
    private ReportEntries() { }

    static boolean included(Map<String, Object> entry, boolean dml, boolean single) {
        return executed(map(entry.get(single ? "execution" : "source")), dml)
                || !single && executed(map(entry.get("target")), dml);
    }

    private static boolean executed(Map<?, ?> side, boolean dml) {
        String status = status(side, dml);
        if (dml && side.containsKey("dmlAttempted")) return Boolean.TRUE.equals(side.get("dmlAttempted"));
        if ("SUCCESS".equals(status)) return true;
        if (!"FAILED".equals(status)) return false;
        if (dml) return side.get("executeMillis") instanceof Number;
        Object stage = map(side.get("error")).get("stage");
        return "EXECUTE".equals(stage) || "READ".equals(stage);
    }

    static boolean successful(Map<String, Object> entry, boolean dml, boolean single) {
        return (single || sideSuccessful(map(entry.get("source")), dml))
                && sideSuccessful(map(entry.get(single ? "execution" : "target")), dml)
                && (!dml || "PASS".equals(entry.get("verification")));
    }

    private static boolean sideSuccessful(Map<?, ?> side, boolean dml) {
        if (!"SUCCESS".equals(status(side, dml))) return false;
        if (!dml) return true;
        return "PASS".equals(side.get("baseline")) && "PASS".equals(side.get("assertion"))
                && "SUCCESS".equals(side.get("rollback")) && "PASS".equals(side.get("restoration"))
                && "PASS".equals(side.get("cleanup"))
                && (!(side.get("errors") instanceof List<?> errors) || errors.isEmpty());
    }

    static String status(Map<?, ?> side, boolean dml) {
        Object value = side.get(dml ? "execution" : "status");
        return value == null ? "NOT_EXECUTED" : value.toString();
    }

    static Map<?, ?> map(Object value) { return value instanceof Map<?, ?> map ? map : Map.of(); }

    /** 统计只覆盖最终展示条目；运行级输入错误仍由调度器及退出码单独管理。 */
    static final class Statistics {
        private final boolean dml;
        private final boolean single;
        private final Map<String, Integer> counts = new LinkedHashMap<>();

        Statistics(boolean dml, boolean single) {
            this.dml = dml;
            this.single = single;
            for (String key : dml ? List.of("reportedCases", "passed", "failed", "successfulSides", "failedSides", "cleanupFailures", "comparedCases")
                    : List.of("reportedQueries", "successfulQueries", "failedQueries", "successfulSides", "failedSides")) counts.put(key, 0);
            if (!dml && !single) for (String key : List.of("matchedQueries", "differentQueries", "inconclusiveQueries", "comparedQueries")) counts.put(key, 0);
        }

        void add(Map<String, Object> entry) {
            increment(dml ? "reportedCases" : "reportedQueries");
            increment(successful(entry, dml, single) ? dml ? "passed" : "successfulQueries" : dml ? "failed" : "failedQueries");
            for (String key : single ? List.of("execution") : List.of("source", "target")) {
                Map<?, ?> side = map(entry.get(key));
                increment("SUCCESS".equals(status(side, dml)) ? "successfulSides" : "failedSides");
            }
            String comparison = String.valueOf(map(entry.get("comparison")).get("status"));
            if (dml) {
                if ("MATCH".equals(comparison) || "DIFFERENT".equals(comparison)) increment("comparedCases");
                if (!"PASS".equals(map(entry.get("source")).get("cleanup")) || !"PASS".equals(map(entry.get("target")).get("cleanup"))) increment("cleanupFailures");
            } else if (!single) {
                increment(switch (comparison) { case "MATCH" -> "matchedQueries"; case "DIFFERENT" -> "differentQueries"; default -> "inconclusiveQueries"; });
                Map<?, ?> detail = map(entry.get("comparison"));
                Object observed = detail.containsKey("observedStatus") ? detail.get("observedStatus") : detail.get("status");
                if ("MATCH".equals(observed) || "DIFFERENT".equals(observed)) increment("comparedQueries");
            }
        }

        private void increment(String key) { counts.compute(key, (ignored, value) -> value + 1); }
        Map<String, Integer> values() { return new LinkedHashMap<>(counts); }
    }
}
