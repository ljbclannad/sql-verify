package com.kairui.tools.sqlexport.adaptation.aimb;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AimbMysqlDialectTest {
    @Test
    void convertsNestedFunctionsAndLiteralDateFormatsOnly() {
        String input = "SELECT LISTAGG(DISTINCT concat(a, ',', b), ''), "
                + "to_char(CONVERT(date, coalesce(d, ?)), 'yyyy-mm-dd'), to_number(trim(?)), 'YYYYMMDD' FROM t";
        var result = AimbMysqlDialect.rewrite(input);
        assertEquals("SELECT GROUP_CONCAT(DISTINCT concat(a, ',', b) SEPARATOR  ''), "
                + "DATE_FORMAT(DATE( coalesce(d, ?)), '%Y-%m-%d'), CAST(trim(?) AS UNSIGNED INT), 'YYYYMMDD' FROM t", result.sql());
        assertEquals(List.of(0, 1), result.parameterOrder());
        assertTrue(result.rules().containsAll(List.of("LISTAGG", "TO_CHAR", "CONVERT", "TO_NUMBER")));
        assertEquals(result.sql(), AimbMysqlDialect.rewrite(result.sql()).sql());
    }

    @Test
    void preservesStringsCommentsQuotedIdentifiersAndUnrelatedFunctions() {
        String sql = "SELECT 'TO_CHAR(x, ''YYYYMMDD'') FETCH FIRST 1 ROWS ONLY ?', `TO_NUMBER`, "
                + "schema.TO_NUMBER(x), CONVERT(x, DATE), ADD_DAYS(d, 1), JSON_SERIALIZE(x) "
                + "/* LISTAGG(a, ',') ? */ FROM t -- TO_NUMBER(x) ?\nWHERE x=?";
        var result = AimbMysqlDialect.rewrite(sql);
        assertEquals(sql, result.sql());
        assertEquals(List.of(0), result.parameterOrder());
        assertTrue(result.rules().isEmpty());
    }

    @Test
    void preservesCommentsInsideConvertedFunctionsAndFetchClause() {
        var result = AimbMysqlDialect.rewrite("SELECT TO_CHAR/*fn*/(d, /*format*/'YYYYMMDD'), "
                + "CONVERT(/*type*/DATE/*date*/,/*arg*/d) FROM t FETCH /*fetch*/ FIRST 1 ROWS /*rows*/ ONLY");
        assertEquals("SELECT DATE_FORMAT/*fn*/(d, /*format*/'%Y%m%d'), DATE(/*type*//*date*//*arg*/d) "
                + "FROM t LIMIT /*fetch*/  1  /*rows*/ ", result.sql());
    }

    @Test
    void convertsMultipleOrderItemsAndTracksRepeatedParameters() {
        var result = AimbMysqlDialect.rewrite("SELECT ? FROM t ORDER BY COALESCE(?, a) DESC NULLS LAST, "
                + "b ASC, abs(?) desc nulls last FETCH FIRST 1 ROWS ONLY");
        assertEquals("SELECT ? FROM t ORDER BY IF(COALESCE(?, a) IS NULL, 1, 0) ASC, COALESCE(?, a) DESC  , "
                + "b ASC, IF(abs(?) IS NULL, 1, 0) ASC, abs(?) DESC   LIMIT  1  ", result.sql());
        assertEquals(List.of(0, 1, 1, 2, 2), result.parameterOrder());
        assertEquals(result.sql(), AimbMysqlDialect.rewrite(result.sql()).sql());
    }

    @Test
    void fullyConvertsNestedQueryOrderBeforeReturning() {
        String input = "SELECT 1 FROM t ORDER BY (SELECT ? FROM u ORDER BY ? DESC NULLS LAST LIMIT 1) DESC NULLS LAST";
        var result = AimbMysqlDialect.rewrite(input);
        assertFalse(result.sql().contains("NULLS LAST"), result.sql());
        assertEquals(List.of(0, 1, 1, 0, 1, 1), result.parameterOrder());
        assertEquals(result.sql(), AimbMysqlDialect.rewrite(result.sql()).sql());
    }

    @Test
    void preservesTemplateAttributesAndDuplicatesMybatisPlaceholders() {
        String input = "<script>SELECT TO_CHAR(d,'YYYYMMDD') FROM t "
                + "<if test=\"note == 'TO_CHAR' and d != null\">WHERE d=CONVERT(DATE,#{d,jdbcType=DATE})</if> "
                + "ORDER BY COALESCE(#{sort}, d) DESC NULLS LAST</script>";
        String output = AimbMysqlDialect.rewrite(input).sql();
        assertTrue(output.contains("DATE_FORMAT(d,'%Y%m%d')"));
        assertTrue(output.contains("test=\"note == 'TO_CHAR' and d != null\""));
        assertTrue(output.contains("WHERE d=DATE(#{d,jdbcType=DATE})"));
        assertTrue(output.contains("IF(COALESCE(#{sort}, d) IS NULL, 1, 0) ASC, COALESCE(#{sort}, d) DESC"));
        assertEquals(output, AimbMysqlDialect.rewrite(output).sql());
    }

    @Test
    void refusesAmbiguousDynamicXmlAndCdataCrossingWithExplicitReason() {
        var functionError = assertThrows(IllegalArgumentException.class, () -> AimbMysqlDialect.rewrite(
                "<script>SELECT TO_CHAR(<choose><when test='x'>x</when><otherwise>y</otherwise></choose>, 'YYYYMMDD') FROM t</script>"));
        assertTrue(functionError.getMessage().contains("动态 XML"));
        var orderError = assertThrows(IllegalArgumentException.class, () -> AimbMysqlDialect.rewrite(
                "<script>SELECT 1 FROM t ORDER BY <![CDATA[(x < 0)]]> DESC NULLS LAST</script>"));
        assertTrue(orderError.getMessage().contains("CDATA"));
        String cdata = "<script><![CDATA[SELECT 1 FROM t ORDER BY (x < 0) DESC NULLS LAST]]></script>";
        assertFalse(AimbMysqlDialect.rewrite(cdata).sql().contains("NULLS LAST"));
    }
}
