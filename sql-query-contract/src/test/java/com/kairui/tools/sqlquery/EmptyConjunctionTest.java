package com.kairui.tools.sqlquery;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EmptyConjunctionTest {
    @Test
    void dropsEmptyTermsBetweenAndAfterRealPredicates() {
        String sql = "SELECT id FROM t WHERE a = ? AND (\n ) AND b = ? and() ORDER BY id";
        String cleaned = EmptyConjunction.remove(sql);
        assertEquals("SELECT id FROM t WHERE a = ?  AND b = ?  ORDER BY id", cleaned);
        assertEquals(cleaned, EmptyConjunction.remove(cleaned));
    }

    @Test
    void preservesQuotedTextCommentsAndNonConjunctionParentheses() {
        for (String sql : List.of(
                "SELECT 'WHERE id = 1 AND ()', \"AND ()\", `AND ()` FROM t",
                "SELECT id FROM t WHERE id BETWEEN 1 AND ()",
                "SELECT id FROM t WHERE (a = 1 AND ()) OR b = 2",
                "SELECT id FROM t WHERE id IN () OR ()",
                "SELECT id FROM t WHERE a = 1 /* AND () */ # AND ()",
                "SELECT CASE WHEN a = 1 AND () THEN 1 END FROM t",
                "SELECT id FROM t WHERE CASE WHEN a = 1 AND () THEN 1 END = 1",
                "UPDATE t SET id = 1 WHERE a = 1 AND ()",
                "DELETE FROM t WHERE a = 1 AND ()")) {
            assertEquals(sql, EmptyConjunction.remove(sql));
        }
    }
}
