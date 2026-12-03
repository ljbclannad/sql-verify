package com.kairui.tools.sqlgenerate.sampling;

import cn.hutool.core.util.StrUtil;
import com.kairui.tools.sqlgenerate.input.ExtractionCatalog;
import com.kairui.tools.sqlgenerate.parameter.ParameterCodec;
import com.kairui.tools.sqlgenerate.sql.SqlShape;
import com.kairui.tools.sqlgenerate.template.TemplateEngine;
import com.kairui.tools.sqlquery.QueryParameter;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.SetOperationList;

import java.math.BigDecimal;
import java.sql.JDBCType;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;

/** 条件兜底前恢复投影参数；来源仅为同作用域真实列或 CASE 明确的等值控制常量。 */
public final class ProjectionParameters {
    public record Result(Map<Integer, QueryParameter> parameters, String evidence) { }

    /** 固定结构只使用与 SQL 匹配的位置身份；旧输入无身份时，各问号保持独立。 */
    public static List<String> paths(ExtractionCatalog.Definition definition, String sql) {
        Object raw = Objects.equals(sql, definition.parameterizedSql()) ? definition.original().get("parameterPaths") : null;
        if (raw == null && definition.original().get("variants") instanceof List<?> variants) {
            for (Object item : variants) if (item instanceof Map<?, ?> variant
                    && Objects.equals(sql, variant.get("parameterizedSql")) && variant.containsKey("parameterPaths")) {
                raw = variant.get("parameterPaths"); break;
            }
        }
        int count = SqlShape.countParameters(sql);
        if (raw == null || raw instanceof List<?> unknown && unknown.isEmpty()) return IntStream.range(0, count).mapToObj(index -> "position-" + index).toList();
        if (!(raw instanceof List<?> list) || list.size() != count
                || list.stream().anyMatch(path -> !(path instanceof String text) || StrUtil.isBlank(text))) {
            throw new IllegalArgumentException("parameterPaths 必须与当前 SQL 问号数量和顺序一致");
        }
        return list.stream().map(String.class::cast).toList();
    }

    /** 所需真实参数必须由一个完整关联读取计划恢复，拒绝拼接无关作用域；失败留作生成缺口。 */
    public static Result resolve(String sql, List<String> paths, JdbcSamples samples) throws Exception {
        SqlShape.analyze(sql);
        ProjectionParameters projection = new ProjectionParameters(paths);
        projection.select((Select) CCJSqlParserUtil.parse(sql));
        if (projection.required.isEmpty()) return new Result(Map.of(), "");
        Map<String, QueryParameter> values = new LinkedHashMap<>(projection.constants);
        Set<String> missing = new LinkedHashSet<>(projection.required);
        missing.removeAll(values.keySet());
        String basis = values.isEmpty() ? "" : "SQL_CONTROL_CONSTANT：CASE 等值分支中的有限代表常量，不表示真实业务参数或分支穷尽";
        if (!missing.isEmpty()) {
            var placeholders = paths.stream().map(path -> new QueryParameter(JDBCType.VARCHAR, "__SQL_SAMPLE_PROTOTYPE__")).toList();
            var bound = new TemplateEngine.Bound(sql, placeholders, List.of(), paths);
            boolean recovered = false;
            for (var read : QuerySamplingPlan.buildProjection(bound, samples)) {
                if (!read.paths().keySet().containsAll(missing) || read.sql().isEmpty()) continue;
                var rows = samples.relationalRows(read).rows();
                if (rows.isEmpty()) continue;
                var row = rows.get(0);
                for (String path : projection.required) {
                    if (!read.paths().containsKey(path)) continue;
                    List<Integer> indexes = read.paths().get(path);
                    QueryParameter value = indexes.stream().map(row::get).filter(parameter -> parameter.value() != null)
                            .findFirst().orElse(row.get(indexes.get(0)));
                    values.put(path, value);
                }
                basis += (basis.isEmpty() ? "" : "；") + "PROJECTION_RELATIONAL_SAMPLE：SELECT 参数取自同一关联样本的真实列";
                recovered = true; break;
            }
            if (!recovered) throw new IllegalArgumentException("SELECT 表达式参数无法从同一作用域真实列或明确控制常量恢复");
        }
        Map<Integer, QueryParameter> positions = new LinkedHashMap<>();
        for (int i = 0; i < paths.size(); i++) if (values.containsKey(paths.get(i))) positions.put(i + 1, values.get(paths.get(i)));
        return new Result(Map.copyOf(positions), basis);
    }

    private final List<String> paths;
    private final Set<String> required = new LinkedHashSet<>();
    private final Map<String, QueryParameter> constants = new LinkedHashMap<>();

    private ProjectionParameters(List<String> paths) { this.paths = paths; }

    private void select(Select select) {
        if (select.getWithItemsList() != null) select.getWithItemsList().forEach(item -> select(item.getSelect()));
        if (select instanceof ParenthesedSelect nested) select(nested.getSelect());
        else if (select instanceof SetOperationList union) union.getSelects().forEach(this::select);
        else if (select instanceof PlainSelect plain) {
            if (plain.getSelectItems() != null) plain.getSelectItems().forEach(item -> projection(item.getExpression()));
            if (plain.getFromItem() instanceof ParenthesedSelect nested) select(nested);
            if (plain.getJoins() != null) plain.getJoins().forEach(join -> {
                if (join.getRightItem() instanceof ParenthesedSelect nested) select(nested);
            });
            nested(plain.getWhere()); nested(plain.getHaving());
        }
    }

    /** 只承认 CASE WHEN 参数=字面常量，不从函数名、参数名或示例值猜测控制值。 */
    private void projection(Expression expression) {
        expression.accept(new ExpressionVisitorAdapter() {
            @Override public void visit(JdbcParameter parameter) { required.add(paths.get(parameter.getIndex() - 1)); }
            @Override public void visit(WhenClause clause) {
                if (clause.getWhenExpression() instanceof EqualsTo equal) {
                    constant(equal.getLeftExpression(), equal.getRightExpression());
                    constant(equal.getRightExpression(), equal.getLeftExpression());
                }
                super.visit(clause);
            }
            @Override public void visit(ParenthesedSelect nested) { select(nested); }
            @Override public void visit(Select nested) { select(nested); }
        });
    }

    private void constant(Expression parameter, Expression literal) {
        if (!(parameter instanceof JdbcParameter jdbc)) return;
        Object value = literal instanceof LongValue number ? number.getValue()
                : literal instanceof DoubleValue decimal ? new BigDecimal(decimal.toString())
                : literal instanceof StringValue text ? text.getValue() : null;
        if (value != null) constants.putIfAbsent(paths.get(jdbc.getIndex() - 1), ParameterCodec.infer(value, null));
    }

    private void nested(Expression expression) {
        if (expression == null) return;
        expression.accept(new ExpressionVisitorAdapter() {
            @Override public void visit(ParenthesedSelect nested) { select(nested); }
            @Override public void visit(Select nested) { select(nested); }
        });
    }
}
