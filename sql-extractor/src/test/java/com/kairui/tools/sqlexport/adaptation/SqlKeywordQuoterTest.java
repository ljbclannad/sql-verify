package com.kairui.tools.sqlexport.adaptation;

import com.kairui.tools.sqlexport.model.ExtractedSql;
import com.kairui.tools.sqlexport.template.XmlSqlExpander;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlKeywordQuoterTest {
    @Test
    void preservesParameterIdentityWhenQuotingVariants() {
        var sql = new ExtractedSql("sample.Mapper.find", "XML", "fixture", "", "SELECT key FROM t WHERE key = #{key}");
        sql.parameterizedSql = "SELECT key FROM t WHERE key = ?";
        sql.sql = sql.parameterizedSql;
        sql.parameterPaths = List.of("key");
        sql.variants = List.of(new XmlSqlExpander.Variant(sql.sql, sql.sql, sql.parameterPaths));

        SqlKeywordQuoter.quote(sql);

        assertEquals("SELECT `key` FROM t WHERE `key` = ?", sql.variants.get(0).sql());
        assertEquals(List.of("key"), sql.parameterPaths);
        assertEquals(sql.parameterPaths, sql.variants.get(0).parameterPaths());
    }

    @Test
    void quotesOnlyUnquotedReservedIdentifiersAndPreservesLayout() {
        String sql = "SELECT KEY, t.rank, `group`, name FROM order t\r\n\tWHERE key = ? ORDER BY key";
        String expected = "SELECT `KEY`, t.`rank`, `group`, name FROM `order` t\r\n\tWHERE `key` = ? ORDER BY `key`";
        assertEquals(expected, SqlKeywordQuoter.quote(sql));
        assertEquals(expected, SqlKeywordQuoter.quote(expected));
    }

    @Test
    void preservesLiteralsCommentsFunctionsAndSqlGrammar() {
        String sql = "SELECT 'key rank order', \"key\", rank() OVER (ORDER BY key), "
                + "IF(key IS NULL, 'key', key), position('x' IN name) FROM t "
                + "/* key rank */ WHERE key = ? -- key\nORDER BY key DESC";
        String expected = "SELECT 'key rank order', \"key\", rank() OVER (ORDER BY `key`), "
                + "IF(`key` IS NULL, 'key', `key`), position('x' IN name) FROM t "
                + "/* key rank */ WHERE `key` = ? -- key\nORDER BY `key` DESC";
        assertEquals(expected, SqlKeywordQuoter.quote(sql));
    }

    @Test
    void quotesDmlColumnsAndTableNamesWithoutChangingParameters() {
        assertEquals("INSERT INTO `order` (`key`,`rank`) VALUES (#{key},#{rank,jdbcType=INTEGER})",
                SqlKeywordQuoter.quote("INSERT INTO order (key,rank) VALUES (#{key},#{rank,jdbcType=INTEGER})"));
        assertEquals("UPDATE t SET `key` = ?, `rank` = ? WHERE `key` = ?",
                SqlKeywordQuoter.quote("UPDATE t SET key = ?, rank = ? WHERE key = ?"));
        assertEquals("DELETE FROM t WHERE `key` IN (?,?)",
                SqlKeywordQuoter.quote("DELETE FROM t WHERE key IN (?,?)"));
        assertEquals("SELECT t.`key` FROM (SELECT `key` FROM t WHERE `rank` = ?) t",
                SqlKeywordQuoter.quote("SELECT t.key FROM (SELECT key FROM t WHERE rank = ?) t"));
    }

    @Test
    void preservesUnsupportedSqlAndExistingQuoting() {
        assertEquals("not a SQL key", SqlKeywordQuoter.quote("not a SQL key"));
        assertEquals("SELECT `key`, `rank` FROM `order`", SqlKeywordQuoter.quote("SELECT `key`, `rank` FROM `order`"));
    }

    @Test
    void quotesDynamicUpdateAndChooseFragmentsWithoutTouchingAttributes() {
        var sql = new ExtractedSql("sample.Mapper.update", "XML", "fixture", "", """
                <update id="update">
                  UPDATE keyword_fixture
                  <set>
                    <if test="key != null">key = #{key},</if>
                    <choose>
                      <when test="rank != null">rank = #{rank},</when>
                      <otherwise>rank = 0,</otherwise>
                    </choose>
                  </set>
                  WHERE key = #{key}
                </update>
                """);
        SqlKeywordQuoter.quote(sql);
        assertTrue(sql.template.contains("`key` = #{key}"), sql.template);
        assertTrue(sql.template.contains("`rank` = #{rank}"), sql.template);
        assertTrue(sql.template.contains("`rank` = 0"), sql.template);
        assertTrue(sql.template.contains("test=\"key != null\""));
        assertTrue(sql.template.contains("test=\"rank != null\""));
    }

    @Test
    void quotesForeachAndCdataWithoutChangingCollectionOrItemNames() {
        var sql = new ExtractedSql("sample.Mapper.find", "XML", "fixture", "", """
                <select id="find">
                  SELECT key FROM keyword_fixture
                  <where>
                    <![CDATA[key < #{key}]]>
                    AND rank IN <foreach collection="ranks" item="rank" open="(" close=")" separator=",">#{rank}</foreach>
                  </where>
                </select>
                """);
        SqlKeywordQuoter.quote(sql);
        assertTrue(sql.template.contains("SELECT `key` FROM"), sql.template);
        assertTrue(sql.template.contains("`key` &lt; #{key}") || sql.template.contains("`key` < #{key}"), sql.template);
        assertTrue(sql.template.contains("AND `rank` IN"), sql.template);
        assertTrue(sql.template.contains("item=\"rank\""));
        assertTrue(sql.template.contains("#{rank}"));
    }
    @Test
    void quotesAllAdaptationKeywordsAsColumnsAndAliases() {
        for (String word : List.of("sql", "describe", "show", "key", "read", "usage", "force")) {
            String input = "SELECT " + word + ", t." + word + " AS " + word + ", 1 " + word + " FROM t";
            String expected = "SELECT `" + word + "`, t.`" + word + "` AS `" + word + "`, 1 `" + word + "` FROM t";
            assertEquals(expected, SqlKeywordQuoter.quote(input), word);
            assertEquals(expected, SqlKeywordQuoter.quote(expected), word);
        }
        assertEquals("SELECT sum(if(`show` = 1, 1, 0)) AS `show` FROM t",
                SqlKeywordQuoter.quote("SELECT sum(if(show = 1, 1, 0)) AS show FROM t"));
    }

    @Test
    void quotesSelectListWhenDynamicConditionsDoNotParseTogether() {
        var sql = new ExtractedSql("sample.Mapper.find", "XML", "fixture", "", """
                <select id="find">
                  SELECT sum(if(show = 1, 1, 0)) AS show FROM task WHERE
                  <if test="orgZero">org_zero = #{org}</if>
                  <if test="orgOne">org_one = #{org}</if>
                </select>
                """);
        sql.sql = "SELECT sum(if(show = 1, 1, 0)) AS show FROM task WHERE org_zero = ? org_one = ?";
        String projection = "SELECT sum(if(`show` = 1, 1, 0)) AS `show`";
        SqlKeywordQuoter.quote(sql);
        assertEquals(projection + " FROM task WHERE org_zero = ? org_one = ?", sql.sql);
        assertTrue(sql.template.contains(projection), sql.template);
        assertTrue(sql.template.contains("test=\"orgOne\""), sql.template);
        assertEquals(sql.sql, SqlKeywordQuoter.quote(sql.sql));
    }

    @Test
    void quotesTableAndSubqueryAliasesWithoutTouchingCastTypes() {
        assertEquals("SELECT `show`.id FROM t AS `show`",
                SqlKeywordQuoter.quote("SELECT show.id FROM t AS show"));
        assertEquals("SELECT `force`.id FROM t `force`",
                SqlKeywordQuoter.quote("SELECT force.id FROM t force"));
        assertEquals("SELECT `show`.id FROM (SELECT 1 AS id FROM DUAL) AS `show`",
                SqlKeywordQuoter.quote("SELECT show.id FROM (SELECT 1 AS id FROM DUAL) AS show"));
        assertEquals("SELECT CAST(`key` AS UNSIGNED INT) AS `read` FROM t",
                SqlKeywordQuoter.quote("SELECT CAST(key AS UNSIGNED INT) AS read FROM t"));
    }

    @Test
    void preservesDualPseudoTableAndExplicitTableQualification() {
        assertEquals("SELECT 1 FROM DUAL", SqlKeywordQuoter.quote("SELECT 1 FROM DUAL"));
        assertEquals("SELECT 1 FROM dual", SqlKeywordQuoter.quote("SELECT 1 FROM dual"));
        assertEquals("SELECT 1 FROM schema_name.`DUAL`", SqlKeywordQuoter.quote("SELECT 1 FROM schema_name.DUAL"));
        assertEquals("SELECT 1 FROM `DUAL`", SqlKeywordQuoter.quote("SELECT 1 FROM `DUAL`"));
        assertEquals("INSERT INTO `DUAL` (id) VALUES (1)", SqlKeywordQuoter.quote("INSERT INTO DUAL (id) VALUES (1)"));
        assertEquals("UPDATE `DUAL` SET id = 1", SqlKeywordQuoter.quote("UPDATE DUAL SET id = 1"));
        assertEquals("SELECT 1 FROM (SELECT 1 FROM DUAL) t", SqlKeywordQuoter.quote("SELECT 1 FROM (SELECT 1 FROM DUAL) t"));
    }

    @Test
    void fallbackParserPreservesLiteralsCommentsParametersAndIndexHints() {
        String input = "SELECT force, 'force show', \"show\", `force`, force_value FROM t FORCE INDEX (idx) "
                + "WHERE key = #{force} /* force AS show */ -- force\nORDER BY force";
        String expected = "SELECT `force`, 'force show', \"show\", `force`, force_value FROM t FORCE INDEX (idx) "
                + "WHERE `key` = #{force} /* force AS show */ -- force\nORDER BY `force`";
        assertEquals(expected, SqlKeywordQuoter.quote(input));
        assertEquals("SELECT `force` FROM t FORCE KEY (idx)", SqlKeywordQuoter.quote("SELECT force FROM t FORCE KEY (idx)"));
        assertEquals("SHOW TABLES", SqlKeywordQuoter.quote("SHOW TABLES"));
        assertEquals("DESCRIBE t", SqlKeywordQuoter.quote("DESCRIBE t"));
    }

    @Test
    void synchronizesAliasAndDualHandlingAcrossTemplateAndVariants() {
        var sql = new ExtractedSql("sample.Mapper.find", "XML", "fixture", "", """
                <select id="find">SELECT force AS show FROM DUAL <where><if test="show != null">key = #{show}</if></where></select>
                """);
        sql.parameterizedSql = "SELECT force AS show FROM DUAL WHERE key = ?";
        sql.sql = sql.parameterizedSql;
        sql.variants = List.of(new XmlSqlExpander.Variant(sql.sql, sql.sql, List.of("show")));
        SqlKeywordQuoter.quote(sql);
        String expected = "SELECT `force` AS `show` FROM DUAL WHERE `key` = ?";
        assertEquals(expected, sql.sql);
        assertEquals(expected, sql.parameterizedSql);
        assertEquals(expected, sql.variants.get(0).sql());
        assertEquals(List.of("show"), sql.variants.get(0).parameterPaths());
        assertTrue(sql.template.contains("SELECT `force` AS `show` FROM DUAL"), sql.template);
        assertTrue(sql.template.contains("test=\"show != null\""), sql.template);
        assertTrue(sql.template.contains("`key` = #{show}"), sql.template);
    }

}
