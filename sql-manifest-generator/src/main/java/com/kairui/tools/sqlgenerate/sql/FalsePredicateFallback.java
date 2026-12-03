package com.kairui.tools.sqlgenerate.sql;

import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.conditional.XorExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SetOperationList;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Collectors;

/** 参数不能恢复时，仅将含参数的条件谓词置假；保留查询主体供数据库检查兼容性。 */
public final class FalsePredicateFallback {
    public record Result(String sql, Map<String, Object> evidence, List<Integer> parameterIndexes) { }

    private final List<Map<String, Object>> replacements = new ArrayList<>();
    private final Set<Integer> boundIndexes;

    /** 不猜测参数值；非谓词参数、解析失败及非只读结构仍交付明确失败原因。 */
    public static Result rewrite(String sql) {
        return rewrite(sql, Set.of());
    }

    /** 已恢复的参数继续绑定；仅替换仍有缺失参数的谓词，输出剩余问号的原始位置。 */
    public static Result rewrite(String sql, Set<Integer> boundIndexes) {
        SqlShape.Shape original = SqlShape.analyze(sql);
        if (!original.operation().equals("SELECT")) throw new IllegalArgumentException("条件置假只适用于查询");
        if (original.parameterCount() == 0) throw new IllegalArgumentException("查询没有需要替换的参数");
        try {
            Select select = (Select) CCJSqlParserUtil.parse(sql);
            FalsePredicateFallback rewrite = new FalsePredicateFallback(boundIndexes);
            rewrite.select(select);
            String rewritten = select.toString();
            Set<Integer> removed = rewrite.replacements.stream()
                    .flatMap(item -> ((List<?>) item.get("parameterIndexes")).stream()).map(Integer.class::cast)
                    .collect(Collectors.toSet());
            List<Integer> retained = IntStream.rangeClosed(1, original.parameterCount()).boxed()
                    .filter(index -> !removed.contains(index)).toList();
            if (!boundIndexes.containsAll(retained) || SqlShape.countParameters(rewritten) != retained.size()) {
                throw new IllegalArgumentException("参数位于投影、分页、排序或其他非条件位置，不能以 1=0 替换");
            }
            if (rewrite.replacements.isEmpty()) throw new IllegalArgumentException("未找到可替换的参数条件");
            SqlShape.analyze(rewritten);
            return new Result(rewritten, Map.of("mode", "PREDICATE_FALSE", "originalSql", sql,
                    "reason", "无法恢复完整查询参数，含未绑定参数的条件谓词替换为 1=0；仅检查改写后查询兼容性",
                    "replacements", List.copyOf(rewrite.replacements)), retained);
        } catch (IllegalArgumentException error) { throw error; }
        catch (Exception error) { throw new IllegalArgumentException("条件置假无法可靠解析查询", error); }
    }

    /** 逐查询作用域处理 CTE、集合分支、派生表及表达式中的子查询。 */
    private void select(Select select) {
        if (select == null) return;
        if (select.getWithItemsList() != null) select.getWithItemsList().forEach(item -> select(item.getSelect()));
        if (select instanceof ParenthesedSelect parenthesed) select(parenthesed.getSelect());
        else if (select instanceof SetOperationList set) set.getSelects().forEach(this::select);
        else if (select instanceof PlainSelect plain) {
            from(plain.getFromItem());
            joins(plain.getJoins());
            plain.setWhere(predicate(plain.getWhere()));
            plain.setHaving(predicate(plain.getHaving()));
            if (plain.getSelectItems() != null) plain.getSelectItems().forEach(item -> nested(item.getExpression()));
            if (plain.getGroupBy() != null && plain.getGroupBy().getGroupByExpressionList() != null) {
                for (Object value : plain.getGroupBy().getGroupByExpressionList()) nested((Expression) value);
            }
        }
        if (select.getOrderByElements() != null) select.getOrderByElements().forEach(order -> nested(order.getExpression()));
    }

    private void from(FromItem from) {
        if (from instanceof ParenthesedSelect subquery) select(subquery);
        else if (from instanceof ParenthesedFromItem parenthesed) {
            from(parenthesed.getFromItem()); joins(parenthesed.getJoins());
        }
    }

    private void joins(List<Join> joins) {
        if (joins == null) return;
        for (Join join : joins) {
            from(join.getRightItem());
            if (join.getOnExpressions() != null) {
                List<Expression> rewritten = new ArrayList<>();
                join.getOnExpressions().forEach(on -> rewritten.add(predicate(on)));
                join.setOnExpressions(rewritten);
            }
        }
    }

    /** 保持 AND/OR/NOT 与括号位置，仅替换含参数的最小条件，不删除整个 WHERE。 */
    private Expression predicate(Expression expression) {
        if (expression == null) return null;
        if (expression instanceof Parenthesis parenthesis) {
            parenthesis.setExpression(predicate(parenthesis.getExpression())); return parenthesis;
        }
        if (expression instanceof NotExpression not) {
            not.setExpression(predicate(not.getExpression())); return not;
        }
        if (expression instanceof AndExpression || expression instanceof OrExpression || expression instanceof XorExpression) {
            BinaryExpression binary = (BinaryExpression) expression;
            binary.setLeftExpression(predicate(binary.getLeftExpression()));
            binary.setRightExpression(predicate(binary.getRightExpression()));
            return binary;
        }
        // 子查询内部条件先在自己的作用域处理，不能把 EXISTS 等整个查询体抹掉。
        String originalExpression = expression.toString();
        nested(expression);
        List<Integer> indexes = new ArrayList<>();
        expression.accept(new ExpressionVisitorAdapter() {
            @Override public void visit(JdbcParameter parameter) { indexes.add(parameter.getIndex()); }
            @Override public void visit(ParenthesedSelect ignored) { }
            @Override public void visit(Select ignored) { }
        });
        if (indexes.isEmpty() || boundIndexes.containsAll(indexes)) return expression;
        replacements.add(Map.of("originalExpression", originalExpression, "replacement", "1=0",
                "parameterIndexes", List.copyOf(indexes)));
        return new EqualsTo(new LongValue(1), new LongValue(0));
    }

    private void nested(Expression expression) {
        if (expression == null) return;
        expression.accept(new ExpressionVisitorAdapter() {
            @Override public void visit(ParenthesedSelect subquery) { select(subquery); }
            @Override public void visit(Select subquery) { select(subquery); }
        });
    }

    private FalsePredicateFallback(Set<Integer> boundIndexes) { this.boundIndexes = Set.copyOf(boundIndexes); }
}
