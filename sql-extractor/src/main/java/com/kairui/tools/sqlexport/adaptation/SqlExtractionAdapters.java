package com.kairui.tools.sqlexport.adaptation;

import com.kairui.tools.sqlexport.model.ExtractedSql;
import com.kairui.tools.sqlexport.template.XmlSqlExpander;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

/** 按定义作用域应用自动发现的适配器；排除有独立记录，改写失败不保留可执行成功状态。 */
public final class SqlExtractionAdapters {
    private final List<SqlExtractionAdapter> adapters;

    private SqlExtractionAdapters(List<SqlExtractionAdapter> adapters) { this.adapters = adapters; }

    public static SqlExtractionAdapters load() {
        return new SqlExtractionAdapters(ServiceLoader.load(SqlExtractionAdapter.class,
                SqlExtractionAdapters.class.getClassLoader()).stream().map(ServiceLoader.Provider::get).toList());
    }

    public boolean exclude(ExtractedSql sql, List<Map<String, String>> exclusions) {
        for (var adapter : adapters) {
            if (!adapter.supports(sql.id)) continue;
            String reason = adapter.exclusionReason(sql.id, sql.template);
            if (reason == null) reason = adapter.exclusionReason(sql.id, sql.parameterizedSql);
            if (reason == null) for (var variant : sql.variants) {
                reason = adapter.exclusionReason(sql.id, variant.parameterizedSql());
                if (reason != null) break;
            }
            if (reason != null) {
                exclusions.add(Map.of("id", sql.id, "sourceType", sql.sourceType, "source", sql.source,
                        "databaseId", sql.databaseId, "adapter", adapter.getClass().getName(), "reason", reason));
                return true;
            }
        }
        return false;
    }

    /** 单条定义原子改写模板、双字段与全部变体；失败保留原模板供诊断并清空执行结果。 */
    public void adapt(ExtractedSql sql, List<Map<String, String>> errors) {
        for (var adapter : adapters) {
            if (!adapter.supports(sql.id)) continue;
            try {
                Map<String, String> changes = new LinkedHashMap<>();
                Set<String> rules = new LinkedHashSet<>();
                String original = sql.template;
                var template = rewrite(adapter, sql.template, changes, rules);
                var parameterized = rewrite(adapter, sql.parameterizedSql, changes, rules);
                var rendered = rewrite(adapter, sql.sql, changes, rules);
                List<String> parameterPaths = parameterPaths(parameterized, sql.parameterPaths);
                List<XmlSqlExpander.Variant> variants = new ArrayList<>();
                for (var variant : sql.variants) {
                    var variantParameterized = rewrite(adapter, variant.parameterizedSql(), changes, rules);
                    var variantRendered = rewrite(adapter, variant.sql(), changes, rules);
                    variants.add(new XmlSqlExpander.Variant(variantParameterized.sql(), variantRendered.sql(),
                            parameterPaths(variantParameterized, variant.parameterPaths())));
                }
                sql.template = template.sql();
                sql.parameterizedSql = parameterized.sql();
                sql.sql = rendered.sql();
                sql.parameterPaths = parameterPaths;
                sql.variants = List.copyOf(variants);
                sql.tableNameAdaptation = Map.of("adapter", adapter.getClass().getName(), "rewrites", Map.copyOf(changes),
                        "originalTemplateFingerprint", fingerprint(original));
                if (!rules.isEmpty()) sql.dialectAdaptation = Map.of("adapter", adapter.getClass().getName(),
                        "rules", List.copyOf(rules), "originalTemplateFingerprint", fingerprint(original));
            } catch (Exception | LinkageError e) {
                sql.sql = null;
                sql.parameterizedSql = null;
                sql.parameterPaths = List.of();
                sql.variants = List.of();
                sql.status = sql.template == null ? "UNRESOLVED" : "TEMPLATE";
                String message = "业务 SQL 适配失败（表名或方言改写）：" + e.getMessage();
                sql.error = sql.error == null ? message : sql.error + "；" + message;
                errors.add(Map.of("source", sql.id, "phase", "SQL适配", "error", message));
                return;
            }
        }
    }

    public boolean excludeFragment(Map<String, Object> fragment, List<Map<String, String>> exclusions) {
        String identity = fragment.getOrDefault("package", "") + "." + fragment.getOrDefault("file", "");
        for (var adapter : adapters) {
            if (!adapter.supports(identity)) continue;
            String reason = adapter.exclusionReason(identity, (String) fragment.get("sql"));
            if (reason != null) {
                exclusions.add(Map.of("sourceType", "JAVA", "source", String.valueOf(fragment.get("file")),
                        "line", String.valueOf(fragment.get("line")), "adapter", adapter.getClass().getName(), "reason", reason));
                return true;
            }
        }
        return false;
    }

    private static SqlExtractionAdapter.Rewrite rewrite(SqlExtractionAdapter adapter, String text,
                                                        Map<String, String> changes, Set<String> rules) {
        if (text == null) return new SqlExtractionAdapter.Rewrite(null, Map.of());
        var result = adapter.rewrite(text);
        changes.putAll(result.tableNames());
        rules.addAll(result.dialectRules());
        return result;
    }

    /** 表达式复制时同步复制原参数身份；缺失身份时明确失败，避免生成器错绑到其他条件。 */
    private static List<String> parameterPaths(SqlExtractionAdapter.Rewrite result, List<String> paths) {
        List<Integer> order = result.parameterOrder();
        if (order == null) return paths;
        boolean unchanged = true;
        for (int index = 0; index < order.size(); index++) {
            if (order.get(index) != index) { unchanged = false; break; }
        }
        if (unchanged) return paths;
        List<String> reordered = new ArrayList<>();
        for (int original : order) {
            if (original >= paths.size()) throw new IllegalArgumentException("方言改写需要复制参数，但原问号缺少参数身份：" + original);
            reordered.add(paths.get(original));
        }
        return List.copyOf(reordered);
    }

    private static String fingerprint(String template) throws NoSuchAlgorithmException {
        return template == null ? "" : HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(template.getBytes(StandardCharsets.UTF_8)));
    }
}
