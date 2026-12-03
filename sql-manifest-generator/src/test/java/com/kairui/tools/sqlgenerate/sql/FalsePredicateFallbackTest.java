package com.kairui.tools.sqlgenerate.sql;

import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class FalsePredicateFallbackTest {
    @Test void preservesBooleanStructureAndConstantPredicates() throws Exception {
        String sql = "SELECT id FROM (SELECT 1 id) t WHERE (id=? OR id=1) AND NOT (id BETWEEN ? AND ?)";
        var result = FalsePredicateFallback.rewrite(sql);
        assertTrue(result.sql().contains("(1 = 0 OR id = 1) AND NOT (1 = 0)"), result.sql());
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:fallback_boolean");
             var statement = connection.createStatement(); var rows = statement.executeQuery(result.sql())) {
            assertTrue(rows.next(), "OR 与 NOT 的位置保持，置假不承诺整条查询为空");
            assertEquals(1, rows.getInt(1));
        }
        assertEquals(List.of(1, 2, 3), indexes(result));
    }

    @Test void rewritesCteJoinNestedSubqueryHavingAndUnion() {
        String sql = "WITH c AS (SELECT id FROM a WHERE id IN (?,?)) "
                + "SELECT JSON_SERIALIZE(c.id) FROM c LEFT JOIN b ON c.id=b.id AND b.kind=? "
                + "WHERE EXISTS (SELECT 1 FROM d WHERE d.id=c.id AND d.name LIKE ?) "
                + "GROUP BY c.id HAVING COUNT(*) > ? UNION ALL SELECT id FROM a WHERE id=?";
        var result = FalsePredicateFallback.rewrite(sql);
        assertEquals(0, SqlShape.countParameters(result.sql()));
        assertTrue(result.sql().contains("JSON_SERIALIZE(c.id)"));
        assertTrue(result.sql().contains("EXISTS (SELECT 1 FROM d"));
        assertEquals(List.of(1, 2, 3, 4, 5, 6), indexes(result).stream().sorted().toList());
    }

    @Test void ignoresLiteralAndCommentQuestionMarks() {
        var result = FalsePredicateFallback.rewrite("SELECT '?' text FROM a WHERE id=? AND note='x?y' /* ? */");
        assertEquals(List.of(1), indexes(result));
        assertTrue(result.sql().contains("'x?y'"));
        assertTrue(result.sql().contains("'?'"));
    }

    @Test void rejectsRemainingNonPredicateParametersAndWrites() {
        for (String sql : List.of("SELECT ? FROM a WHERE id=?", "SELECT id FROM a WHERE id=? LIMIT ?",
                "SELECT id FROM a WHERE id=? ORDER BY ?", "DELETE FROM a WHERE id=?", "SELECT 1; DELETE FROM a")) {
            assertThrows(IllegalArgumentException.class, () -> FalsePredicateFallback.rewrite(sql), sql);
        }
    }

    @Test void keepsKnownParametersInOriginalOrderAcrossProjectionAndConditions() {
        String sql = "SELECT CASE WHEN ?=1 THEN id END FROM a WHERE kind=? AND id=? AND score BETWEEN ? AND ?";
        var result = FalsePredicateFallback.rewrite(sql, Set.of(1, 2, 4));
        assertEquals(List.of(1, 2), result.parameterIndexes());
        assertEquals(List.of(3, 4, 5), indexes(result));
        assertTrue(result.sql().contains("kind = ?"));
        assertEquals(2, SqlShape.countParameters(result.sql()));
    }

    @Test void keepsNestedProjectionParametersWithoutLeakingRemovedPredicatePositions() {
        String sql = "WITH c AS (SELECT id FROM a WHERE kind=?) SELECT (SELECT CASE WHEN ?=1 THEN b.id END FROM b WHERE b.id=?) FROM c WHERE c.id=?";
        var result = FalsePredicateFallback.rewrite(sql, Set.of(2));
        assertEquals(List.of(2), result.parameterIndexes());
        assertEquals(List.of(1, 3, 4), indexes(result).stream().sorted().toList());
        assertEquals(1, SqlShape.countParameters(result.sql()));
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> indexes(FalsePredicateFallback.Result result) {
        return ((List<Map<String, Object>>) result.evidence().get("replacements")).stream()
                .flatMap(replacement -> ((List<Integer>) replacement.get("parameterIndexes")).stream()).toList();
    }
}
