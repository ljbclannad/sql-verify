package com.kairui.tools.sqlquery;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 条件参数无法恢复时的改写证据；只描述输入变更，不改变执行与只读检查。 */
public record ParameterFallback(String mode, String originalSql, String reason, List<Replacement> replacements) {
    public ParameterFallback {
        if (!"PREDICATE_FALSE".equals(mode)) throw new IllegalArgumentException("parameterFallback.mode 必须是 PREDICATE_FALSE");
        JsonFiles.string(originalSql, "parameterFallback.originalSql");
        JsonFiles.string(reason, "parameterFallback.reason");
        if (replacements == null || replacements.isEmpty()) throw new IllegalArgumentException("parameterFallback.replacements 不能为空");
        replacements = List.copyOf(replacements);
        Set<Integer> indexes = new HashSet<>();
        for (Replacement replacement : replacements) {
            for (int index : replacement.parameterIndexes()) {
                if (!indexes.add(index)) throw new IllegalArgumentException("parameterFallback 参数位置不能重复");
            }
        }
    }

    public record Replacement(String originalExpression, String replacement, List<Integer> parameterIndexes) {
        public Replacement {
            JsonFiles.string(originalExpression, "parameterFallback.originalExpression");
            if (!"1=0".equals(replacement)) throw new IllegalArgumentException("parameterFallback.replacement 必须是 1=0");
            if (parameterIndexes == null || parameterIndexes.isEmpty()
                    || parameterIndexes.stream().anyMatch(index -> index == null || index < 1)) {
                throw new IllegalArgumentException("parameterFallback.parameterIndexes 必须包含从 1 开始的参数位置");
            }
            parameterIndexes = List.copyOf(parameterIndexes);
        }

        Map<String, Object> toReport() {
            return Map.of("originalExpression", originalExpression, "replacement", replacement, "parameterIndexes", parameterIndexes);
        }
    }

    /** 严格读取有限元信息字段；无效改写证据作为该查询的输入错误，不执行。 */
    static ParameterFallback read(Object value) {
        Map<String, Object> input = JsonFiles.object(value, "parameterFallback");
        JsonFiles.requireKeys(input, Set.of("mode", "originalSql", "reason", "replacements"), "parameterFallback");
        if (!(input.get("replacements") instanceof List<?> entries)) throw new IllegalArgumentException("parameterFallback.replacements 必须是数组");
        List<Replacement> replacements = new ArrayList<>();
        for (Object entry : entries) {
            Map<String, Object> item = JsonFiles.object(entry, "parameterFallback 替换项");
            JsonFiles.requireKeys(item, Set.of("originalExpression", "replacement", "parameterIndexes"), "parameterFallback 替换项");
            if (!(item.get("parameterIndexes") instanceof List<?> indexes)) throw new IllegalArgumentException("parameterFallback.parameterIndexes 必须是数组");
            List<Integer> positions = new ArrayList<>();
            for (Object index : indexes) {
                if (!(index instanceof Integer number) || number < 1) throw new IllegalArgumentException("parameterFallback.parameterIndexes 必须是正整数数组");
                positions.add(number);
            }
            replacements.add(new Replacement(JsonFiles.string(item.get("originalExpression"), "originalExpression"),
                    JsonFiles.string(item.get("replacement"), "replacement"), positions));
        }
        return new ParameterFallback(JsonFiles.string(input.get("mode"), "parameterFallback.mode"),
                JsonFiles.string(input.get("originalSql"), "parameterFallback.originalSql"),
                JsonFiles.string(input.get("reason"), "parameterFallback.reason"), replacements);
    }

    /** 显式输出契约字段，避免报告依赖 JSON 库对 record 的默认序列化。 */
    public Map<String, Object> toReport() {
        return Map.of("mode", mode, "originalSql", originalSql, "reason", reason,
                "replacements", replacements.stream().map(Replacement::toReport).toList());
    }
}
