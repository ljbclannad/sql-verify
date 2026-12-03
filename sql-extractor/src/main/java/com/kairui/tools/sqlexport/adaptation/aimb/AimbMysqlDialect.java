package com.kairui.tools.sqlexport.adaptation.aimb;

import cn.hutool.core.util.StrUtil;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 对齐 AIMB 已启用的 MySQL 函数与排序规则；词法定位后只编辑语法 token，保留模板与原排版。 */
final class AimbMysqlDialect {
    private static final Set<String> FUNCTIONS = Set.of("LISTAGG", "TO_CHAR", "CONVERT", "TO_NUMBER");
    private static final Set<String> ORDER_END = Set.of("LIMIT", "OFFSET", "FETCH", "FOR", "UNION",
            "INTERSECT", "EXCEPT", "WINDOW", "QUALIFY");
    private static final Pattern XML_TAG = Pattern.compile(
            "</?(?:script|if|where|choose|when|otherwise|trim|foreach|bind|set|include|select|insert|update|delete|sql)\\b",
            Pattern.CASE_INSENSITIVE);

    private AimbMysqlDialect() { }

    record Result(String sql, List<String> rules, List<Integer> parameterOrder) { }
    private record Token(String text, int start, int end, int depth, Kind kind) {
        boolean is(String value) { return text.equalsIgnoreCase(value); }
    }
    private enum Kind { WORD, STRING, QUOTED, SYMBOL, TAG, PARAMETER }
    private record Edit(int start, int end, String text) { }

    /**
     * 用不会与输入冲突的词法标记追踪问号来源。排序表达式被复制时，参数来源同时复制，
     * 调用方据此更新绑定身份；字符串、注释、XML 属性中的问号不参与绑定。
     */
    static Result rewrite(String sql) {
        if (StrUtil.isBlank(sql)) return new Result(sql, List.of(), List.of());
        String marker = "__sql_tool_bound_";
        while (sql.contains(marker)) marker = "_" + marker;
        List<Edit> bindings = new ArrayList<>();
        Map<String, Integer> origins = new HashMap<>();
        for (Token token : tokens(sql)) {
            if (!token.is("?")) continue;
            String name = marker + origins.size() + "__";
            origins.put(name, origins.size());
            bindings.add(new Edit(token.start, token.end, name));
        }
        String result = apply(sql, bindings);
        Set<String> rules = new LinkedHashSet<>();
        result = functions(result, rules);
        result = fetchFirst(result, rules);
        String previous;
        do {
            previous = result;
            result = nullsLast(result, rules);
        } while (!result.equals(previous));
        List<Integer> order = new ArrayList<>();
        List<Edit> restore = new ArrayList<>();
        for (Token token : tokens(result)) {
            Integer original = origins.get(token.text);
            if (token.kind != Kind.WORD || original == null) continue;
            order.add(original);
            restore.add(new Edit(token.start, token.end, "?"));
        }
        return new Result(apply(result, restore), List.copyOf(rules), List.copyOf(order));
    }

    /** 按同层逗号识别函数参数；嵌套调用独立编辑，不用正则截断括号中的表达式。 */
    private static String functions(String sql, Set<String> rules) {
        List<Token> tokens = tokens(sql);
        List<Edit> edits = new ArrayList<>();
        for (int index = 0; index + 1 < tokens.size(); index++) {
            Token name = tokens.get(index);
            String function = name.text.toUpperCase(Locale.ROOT);
            if (name.kind != Kind.WORD || !FUNCTIONS.contains(function) || !tokens.get(index + 1).is("(")) continue;
            // 限定名可能属于用户自定义函数，不猜测其业务语义。
            if (index > 0 && tokens.get(index - 1).is(".")) continue;
            int close = closing(tokens, index + 1);
            if (close < 0) continue;
            List<Integer> commas = new ArrayList<>();
            for (int item = index + 2; item < close; item++) {
                Token token = tokens.get(item);
                if (token.kind == Kind.TAG) throw new IllegalArgumentException("方言函数跨越动态 XML 标签，无法安全改写：" + function);
                if (token.is(",") && token.depth == name.depth + 1) commas.add(item);
            }
            if (function.equals("LISTAGG") && commas.size() == 1) {
                int comma = commas.get(0);
                if (comma <= index + 2 || close != comma + 2 || tokens.get(comma + 1).kind != Kind.STRING) continue;
                edits.add(new Edit(name.start, name.end, "GROUP_CONCAT"));
                Token separator = tokens.get(comma);
                edits.add(new Edit(separator.start, separator.end, " SEPARATOR "));
            } else if (function.equals("TO_CHAR") && commas.size() == 1) {
                edits.add(new Edit(name.start, name.end, "DATE_FORMAT"));
                int comma = commas.get(0);
                if (close == comma + 2 && tokens.get(comma + 1).kind == Kind.STRING) {
                    Token format = tokens.get(comma + 1);
                    if (format.is("'YYYYMMDD'")) edits.add(new Edit(format.start, format.end, "'%Y%m%d'"));
                    else if (format.is("'YYYY-MM-DD'")) edits.add(new Edit(format.start, format.end, "'%Y-%m-%d'"));
                }
            } else if (function.equals("CONVERT") && commas.size() == 1
                    && commas.get(0) == index + 3 && tokens.get(index + 2).is("DATE")
                    && close > commas.get(0) + 1) {
                edits.add(new Edit(name.start, name.end, "DATE"));
                Token date = tokens.get(index + 2), comma = tokens.get(commas.get(0));
                edits.add(new Edit(date.start, date.end, ""));
                edits.add(new Edit(comma.start, comma.end, ""));
            } else if (function.equals("TO_NUMBER") && commas.isEmpty() && close > index + 2) {
                edits.add(new Edit(name.start, name.end, "CAST"));
                Token end = tokens.get(close);
                edits.add(new Edit(end.start, end.start, " AS UNSIGNED INT"));
            } else continue;
            rules.add(function);
        }
        return apply(sql, edits);
    }

    private static String fetchFirst(String sql, Set<String> rules) {
        List<Token> tokens = tokens(sql);
        List<Edit> edits = new ArrayList<>();
        for (int index = 0; index + 4 < tokens.size(); index++) {
            if (!tokens.get(index).is("FETCH") || !tokens.get(index + 1).is("FIRST")
                    || !tokens.get(index + 2).is("1") || !tokens.get(index + 3).is("ROWS")
                    || !tokens.get(index + 4).is("ONLY")) continue;
            for (int item = 0; item < 5; item++) {
                Token token = tokens.get(index + item);
                edits.add(new Edit(token.start, token.end, item == 0 ? "LIMIT" : item == 2 ? "1" : ""));
            }
            rules.add("FETCH_FIRST");
        }
        return apply(sql, edits);
    }

    /** 按排序项与括号层级定位 DESC NULLS LAST；多列、子查询和窗口排序不会互相吞并。 */
    private static String nullsLast(String sql, Set<String> rules) {
        List<Token> tokens = tokens(sql);
        Map<Integer, Integer> orderStarts = new HashMap<>();
        List<Edit> edits = new ArrayList<>();
        for (int index = 0; index < tokens.size(); index++) {
            Token token = tokens.get(index);
            if (token.is(")")) orderStarts.keySet().removeIf(depth -> depth > token.depth);
            if (token.is("ORDER") && index + 1 < tokens.size() && tokens.get(index + 1).is("BY")) {
                orderStarts.put(token.depth, index + 2);
                index++;
                continue;
            }
            if (token.kind == Kind.WORD && ORDER_END.contains(token.text.toUpperCase(Locale.ROOT)) || token.is(";")) {
                orderStarts.remove(token.depth);
                continue;
            }
            Integer start = orderStarts.get(token.depth);
            if (start == null) continue;
            if (token.is(",")) {
                orderStarts.put(token.depth, index + 1);
                continue;
            }
            if (!token.is("DESC") || index + 2 >= tokens.size() || !tokens.get(index + 1).is("NULLS")
                    || !tokens.get(index + 2).is("LAST") || start >= index) continue;
            for (int part = start; part < index; part++) {
                if (tokens.get(part).kind == Kind.TAG) {
                    throw new IllegalArgumentException("NULLS LAST 排序表达式跨越动态 XML 标签，无法安全改写");
                }
            }
            Token first = tokens.get(start), last = tokens.get(index - 1), nulls = tokens.get(index + 1), end = tokens.get(index + 2);
            String span = sql.substring(first.start, end.end);
            if (span.contains("<![CDATA[") || span.contains("]]>")) {
                throw new IllegalArgumentException("NULLS LAST 排序表达式跨越 CDATA 边界，无法安全复制");
            }
            String expression = sql.substring(first.start, last.end);
            String comments = sql.substring(token.end, nulls.start) + sql.substring(nulls.end, end.start);
            // 插入与后缀替换互不重叠，表达式中已经转换的函数和问号标记完整复制。
            edits.add(new Edit(first.start, first.start, "IF("));
            edits.add(new Edit(token.start, end.end, "IS NULL, 1, 0) ASC, " + expression + " DESC" + comments));
            rules.add("DESC_NULLS_LAST");
            index += 2;
        }
        return apply(sql, edits);
    }

    private static int closing(List<Token> tokens, int open) {
        for (int index = open + 1; index < tokens.size(); index++) {
            if (tokens.get(index).is(")") && tokens.get(index).depth == tokens.get(open).depth) return index;
        }
        return -1;
    }

    private static String apply(String sql, List<Edit> edits) {
        edits.sort(Comparator.comparingInt(Edit::start).thenComparingInt(Edit::end).reversed());
        StringBuilder result = new StringBuilder(sql);
        for (Edit edit : edits) result.replace(edit.start, edit.end, edit.text);
        return result.toString();
    }

    /** SQL 字符串、注释、占位符及 XML 属性作为不可拆分片段，词法深度仅由 SQL 括号改变。 */
    private static List<Token> tokens(String sql) {
        List<Token> result = new ArrayList<>();
        int depth = 0;
        for (int index = 0; index < sql.length();) {
            char character = sql.charAt(index);
            if (Character.isWhitespace(character)) { index++; continue; }
            if (sql.startsWith("<![CDATA[", index)) { index += 9; continue; }
            if (sql.startsWith("]]>", index)) { index += 3; continue; }
            if (sql.startsWith("<!--", index) || sql.startsWith("/*", index)) {
                String end = sql.startsWith("<!--", index) ? "-->" : "*/";
                int close = sql.indexOf(end, index + 2);
                index = close < 0 ? sql.length() : close + end.length();
                continue;
            }
            if (sql.startsWith("--", index) || character == '#' && !sql.startsWith("#{", index)) {
                int close = sql.indexOf('\n', index);
                index = close < 0 ? sql.length() : close + 1;
                continue;
            }
            int end = index + 1;
            Kind kind = Kind.SYMBOL;
            if (character == '\'' || character == '"' || character == '`') {
                end = quotedEnd(sql, index, character);
                kind = character == '\'' ? Kind.STRING : Kind.QUOTED;
            } else if ((character == '#' || character == '$') && sql.startsWith("{", end)) {
                int close = sql.indexOf('}', end + 1);
                end = close < 0 ? sql.length() : close + 1;
                kind = Kind.PARAMETER;
            } else if (character == '<' && XML_TAG.matcher(sql).region(index, sql.length()).lookingAt()) {
                while (end < sql.length() && sql.charAt(end) != '>') {
                    char value = sql.charAt(end);
                    end = value == '\'' || value == '"' ? quotedEnd(sql, end, value) : end + 1;
                }
                if (end < sql.length()) end++;
                kind = Kind.TAG;
            } else if (Character.isLetterOrDigit(character) || character == '_' || character == '$') {
                while (end < sql.length() && (Character.isLetterOrDigit(sql.charAt(end)) || sql.charAt(end) == '_' || sql.charAt(end) == '$')) end++;
                kind = Kind.WORD;
            }
            if (kind == Kind.SYMBOL && character == ')') depth = Math.max(0, depth - 1);
            result.add(new Token(sql.substring(index, end), index, end, depth, kind));
            if (kind == Kind.SYMBOL && character == '(') depth++;
            index = end;
        }
        return result;
    }

    private static int quotedEnd(String text, int start, char quote) {
        int index = start + 1;
        while (index < text.length()) {
            char value = text.charAt(index++);
            if (value == '\\' && index < text.length()) index++;
            else if (value == quote) {
                if (index < text.length() && text.charAt(index) == quote) index++;
                else break;
            }
        }
        return index;
    }
}
