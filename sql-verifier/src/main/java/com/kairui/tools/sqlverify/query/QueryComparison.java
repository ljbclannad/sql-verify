package com.kairui.tools.sqlverify.query;

import com.kairui.tools.sqlquery.QueryCase;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 查询范围判定不进入行匹配器；串行和并发均在连接所属线程内调用。 */
final class QueryComparison {
    private QueryComparison() { }

    enum Mode { UNORDERED }
    enum Status { MATCH, DIFFERENT, INCONCLUSIVE }
    enum ObservedStatus { MATCH, DIFFERENT, NOT_EVALUATED }
    enum Scope { FULL, PAGE, PREFIX, UNKNOWN }

    /** 最终结论与观察差异独立保存；只有输出报告时才映射为原 JSON 字段。 */
    record Result(Mode mode, Status status, ObservedStatus observedStatus, Scope scope,
                  int sourceRows, int targetRows, int differenceCount,
                  List<Map<String, Object>> differences, String reason) {
        Map<String, Object> toReport() {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("mode", mode.name());
            report.put("status", status.name());
            report.put("observedStatus", observedStatus.name());
            report.put("scope", scope.name());
            report.put("sourceRows", sourceRows);
            report.put("targetRows", targetRows);
            report.put("differenceCount", differenceCount);
            report.put("differences", differences);
            if (reason != null) report.put("reason", reason);
            return report;
        }
    }

    /** 比较在脱敏、序列化之前完成；即使不能给出兼容性结论，也保留可用的观察差异。 */
    static Result evaluate(QueryCase query, QuerySideResult source,
            QuerySideResult target) {
        Status status = Status.INCONCLUSIVE;
        ObservedStatus observedStatus = ObservedStatus.NOT_EVALUATED;
        Scope scope = Scope.UNKNOWN;
        int differenceCount = 0;
        List<Map<String, Object>> differences = List.of();
        String reason = null;
        List<String> reasons = new ArrayList<>();
        if (query.parameterFallback() != null) {
            reasons.add("存在 1=0 条件替换，仅验证改写后 SQL，不能判定原条件及原查询数据结果兼容");
        }
        // 步骤 1：任一侧执行或读取失败就无法形成可靠比较结论，不能用残留的部分行判定通过。
        if (!source.successful() || !target.successful()) {
            reasons.add("一侧或两侧执行、读取失败或未执行");
        } else {
            QueryGuard.Inspection inspection = QueryGuard.inspect(query.sql());
            // 步骤 2：区分完整结果、双方均截断的前缀及不一致范围；SQL 自带分页时完整读取仅代表该页。
            boolean complete = source.exhausted() && target.exhausted() && !source.hasMore() && !target.hasMore();
            boolean prefix = source.hasMore() && target.hasMore();
            scope = complete ? (inspection.paged() ? Scope.PAGE : Scope.FULL)
                    : (prefix ? Scope.PREFIX : Scope.UNKNOWN);
            if (!complete && !prefix) reasons.add("两侧读取范围不一致或未确认读取完成");
            // 步骤 3：默认不推断范围稳定性；外层 ORDER BY 也不能证明分页或截断前缀完整。
            if (!complete || inspection.paged()) {
                reasons.add("分页或截断结果的范围未确认，不能据此判定完整结果一致");
            }
            try {
                List<List<Object>> first = source.rows();
                List<List<Object>> second = target.rows();
                // 步骤 4：先记录已读取行的观察差异；即使范围证据不足，报告仍保留 observedStatus。
                RowComparison.Result observed = RowComparison.compare(first, second, false);
                observedStatus = ObservedStatus.valueOf(observed.status());
                differenceCount = observed.differenceCount();
                differences = observed.differences();
                // 双方空结果只说明执行成功，不能证明业务内容已经覆盖。
                if (first.isEmpty() && second.isEmpty()) reasons.add("空结果一致，但内容覆盖不足");
                // 步骤 5：范围、执行及覆盖条件全部满足时，才将观察结果提升为最终 MATCH 或 DIFFERENT。
                if (reasons.isEmpty()) {
                    status = Status.valueOf(observed.status());
                    reason = observed.status().equals("MATCH")
                            ? "已确认范围内行数据一致" : "已确认范围内行数据存在差异";
                }
            } catch (IllegalArgumentException exception) {
                reasons.add(exception.getMessage());
            }
        }
        if (!reasons.isEmpty()) reason = String.join("；", reasons);
        return new Result(Mode.UNORDERED, status, observedStatus, scope,
                source.readRows(), target.readRows(), differenceCount, differences, reason);
    }
}
