package com.kairui.tools.sqlexport.adaptation;

import com.alibaba.fastjson2.JSON;
import com.kairui.tools.sqlexport.model.ExtractedSql;
import com.kairui.tools.sqlexport.template.XmlSqlExpander;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SqlDialectAdaptationTest {
    @Test
    void synchronizesTemplateTopAndVariantBindingsAndSeparatesMetadata() {
        ExtractedSql sql = definition("com.kairui.aimb.mapper.compatibility.Fixture.query");
        List<Map<String, String>> errors = new ArrayList<>();
        SqlExtractionAdapters.load().adapt(sql, errors);
        assertTrue(errors.isEmpty(), errors.toString());
        assertEquals(List.of("filter", "sort", "sort"), sql.parameterPaths);
        assertEquals(List.of("variantFilter", "variantSort", "variantSort"), sql.variants.get(0).parameterPaths());
        assertTrue(sql.template.contains("IF(COALESCE(#{sort}, id) IS NULL"), sql.template);
        assertEquals(sql.sql, sql.parameterizedSql);
        assertTrue(sql.sql.contains("FROM ai_user_doctor"));
        assertEquals(Map.of("user_doctor", "ai_user_doctor"), sql.tableNameAdaptation.get("rewrites"));
        assertEquals(List.of("TO_CHAR", "DESC_NULLS_LAST"), sql.dialectAdaptation.get("rules"));
        assertTrue(JSON.toJSONString(sql).contains("\"dialectAdaptation\""));
        String first = sql.sql;
        SqlExtractionAdapters.load().adapt(sql, errors);
        assertEquals(first, sql.sql);
        assertEquals(List.of("filter", "sort", "sort"), sql.parameterPaths);
    }

    @Test
    void otherProjectsDoNotReceiveAimbDialectConversions() {
        ExtractedSql sql = definition("org.example.Fixture.query");
        String original = sql.sql;
        SqlExtractionAdapters.load().adapt(sql, new ArrayList<>());
        assertEquals(original, sql.sql);
        assertNull(sql.dialectAdaptation);
        assertNull(sql.tableNameAdaptation);
    }

    @Test
    void failsAtomicallyWhenCopiedExpressionLacksBindingIdentity() {
        ExtractedSql sql = definition("com.kairui.aimb.mapper.compatibility.Fixture.query");
        String original = sql.template;
        sql.parameterPaths = List.of();
        List<Map<String, String>> errors = new ArrayList<>();
        SqlExtractionAdapters.load().adapt(sql, errors);
        assertEquals(original, sql.template);
        assertNull(sql.sql);
        assertTrue(sql.variants.isEmpty());
        assertEquals("SQL适配", errors.get(0).get("phase"));
        assertTrue(errors.get(0).get("error").contains("缺少参数身份"));
    }

    private static ExtractedSql definition(String id) {
        ExtractedSql sql = new ExtractedSql(id, "XML", "Fixture.xml", "",
                "<script>SELECT TO_CHAR(d, 'YYYYMMDD') FROM user_doctor WHERE id=#{filter} ORDER BY COALESCE(#{sort}, id) DESC NULLS LAST</script>");
        sql.sql = "SELECT TO_CHAR(d, 'YYYYMMDD') FROM user_doctor WHERE id=? ORDER BY COALESCE(?, id) DESC NULLS LAST";
        sql.parameterizedSql = sql.sql;
        sql.parameterPaths = List.of("filter", "sort");
        sql.variants = List.of(new XmlSqlExpander.Variant(sql.sql, sql.sql, List.of("variantFilter", "variantSort")));
        sql.status = "FILLED";
        return sql;
    }
}
