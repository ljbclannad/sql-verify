package com.kairui.tools.sqlquery;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 提取和模板重放共用的空条件规则。 */
public final class EmptyConjunction {
    private static final Pattern EMPTY = Pattern.compile("\\(\\s*\\)");
    private static final Pattern AFTER_AND = Pattern.compile("\\s*\\(\\s*\\)");
    private static final Pattern TOKEN = Pattern.compile(
            "/\\*[\\s\\S]*?(?:\\*/|\\z)|--(?=\\s|\\z)[^\\r\\n]*|#[^\\r\\n]*"
                    + "|'(?:\\\\[\\s\\S]|''|[^'\\\\])*+(?:'|\\z)"
                    + "|\"(?:\\\\[\\s\\S]|\"\"|[^\"\\\\])*+(?:\"|\\z)"
                    + "|`(?:``|[^`])*+(?:`|\\z)|[\\p{L}\\p{N}_$]+|\\S");
    private static final Set<String> WHERE_END = Set.of("GROUP", "HAVING", "WINDOW", "ORDER", "LIMIT", "OFFSET",
            "FETCH", "FOR", "LOCK", "INTO", "UNION", "INTERSECT", "EXCEPT", "QUALIFY");

    private EmptyConjunction() { }

    /** 仅跳过 SELECT 顶层 WHERE 内的空 AND 条件，保留其他 SQL 文本、注释与问号顺序。 */
    public static String remove(String sql) {
        if (!EMPTY.matcher(sql).find()) return sql;
        var tokens = TOKEN.matcher(sql);
        var empty = AFTER_AND.matcher(sql);
        StringBuilder result = new StringBuilder(sql.length());
        int copied = 0;
        int depth = 0;
        int cases = 0;
        boolean first = true;
        boolean inWhere = false;
        boolean between = false;
        while (tokens.find()) {
            String token = tokens.group();
            if (token.startsWith("/*!")) return sql;
            if (token.startsWith("/*") || token.startsWith("--") || token.startsWith("#")) continue;
            String keyword = token.toUpperCase(Locale.ROOT);
            if (first) {
                if (!keyword.equals("SELECT")) return sql;
                first = false;
            }
            if (token.equals(";")) break;
            if (token.equals("(")) depth++;
            else if (token.equals(")")) depth--;
            else if (depth == 0) {
                if (keyword.equals("CASE")) cases++;
                else if (keyword.equals("END") && cases > 0) cases--;
                else if (cases == 0) {
                    if (keyword.equals("WHERE")) inWhere = true;
                    else if (WHERE_END.contains(keyword)) { inWhere = false; between = false; }
                    else if (inWhere && keyword.equals("BETWEEN")) between = true;
                    else if (inWhere && keyword.equals("AND")) {
                        if (!between && empty.region(tokens.end(), sql.length()).lookingAt()) {
                            result.append(sql, copied, tokens.start());
                            copied = empty.end();
                        }
                        between = false;
                    }
                }
            }
        }
        return copied == 0 ? sql : result.append(sql, copied, sql.length()).toString();
    }
}
