package com.kairui.tools.sqlgenerate.sampling;

import com.kairui.tools.sqlquery.QueryParameter;

import java.math.BigDecimal;
import java.util.List;

/** 按 SQL 结构与参数语义选择自动样本，不按业务记录数量扩充用例。 */
public final class RepresentativeSamples {
    private RepresentativeSamples() { }

    /** 保留空值、空字符串、布尔分支及数值符号差异；结构由最终绑定 SQL 单独区分。 */
    public static List<String> signature(List<QueryParameter> parameters) {
        return parameters.stream().map(parameter -> parameter == null ? "UNBOUND" : parameter.jdbcType().name() + ":" + category(parameter.value())).toList();
    }

    private static String category(Object value) {
        if (value == null) return "NULL";
        if (value instanceof Boolean bool) return bool ? "TRUE" : "FALSE";
        if (value instanceof Number number) {
            try { return "NUMBER_" + new BigDecimal(number.toString()).signum(); }
            catch (NumberFormatException ignored) { return number.toString(); }
        }
        if (value instanceof String text) return text.isEmpty() ? "EMPTY" : "TEXT";
        return "VALUE";
    }
}
