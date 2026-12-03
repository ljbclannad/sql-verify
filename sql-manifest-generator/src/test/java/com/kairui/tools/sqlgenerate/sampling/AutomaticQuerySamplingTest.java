package com.kairui.tools.sqlgenerate.sampling;

import com.kairui.tools.sqlgenerate.InputFixture;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.generation.ManifestGeneration;
import com.kairui.tools.sqlgenerate.support.JsonSupport;

import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlquery.QueryManifestReader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.JDBCType;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 使用完全不同的业务夹具验证通用采样，不配置 statement 参数或表列映射。 */
class AutomaticQuerySamplingTest {
    private final InputFixture inputFixture = new InputFixture();
    @TempDir Path temporary;
    private JSONObject config;
    private String url;

    private void assertFallback(ManifestGeneration.Result result) throws Exception {
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(1, manifest.queries().size());
        var query = manifest.queries().get(0);
        assertNotNull(query.parameterFallback());
        assertTrue(query.parameters().isEmpty());
        assertTrue(query.sql().contains("1 = 0"));
        assertTrue(manifest.issues().isEmpty());
    }

    @BeforeEach void database() throws Exception {
        url = "jdbc:h2:mem:" + temporary.getFileName() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE tenant(id BIGINT PRIMARY KEY, name VARCHAR(40))");
            sql.execute("CREATE TABLE purchase(id BIGINT PRIMARY KEY, tenant_id BIGINT, sku VARCHAR(20), active INTEGER, amount DECIMAL(20,4), created TIMESTAMP)");
            sql.execute("INSERT INTO tenant VALUES(1,'甲租户'),(2,'乙租户')");
            sql.execute("INSERT INTO purchase VALUES(10,1,'A',0,1234567890123.4567,TIMESTAMP '2025-01-01 12:00:00'),"
                    + "(11,1,'B',0,9.5000,TIMESTAMP '2025-01-02 12:00:00'),(12,2,'无效',1,1,TIMESTAMP '2025-01-03 12:00:00'),"
                    + "(13,2,'C',0,2,TIMESTAMP '2025-01-04 12:00:00')");
        }
        Path input = temporary.resolve("input"); Files.createDirectory(input);
        Path password = temporary.resolve("password.txt"); Files.writeString(password, "fixture");
        config = new JSONObject(); config.put("input", input.toString()); config.put("output", temporary.resolve("output").toString());
        config.put("datasource", Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", url, "username", "sa", "passwordFile", password.toString()));

    }

    @Test void samplesJoinedNestedParametersLikeAndNonEmptyCollectionsFromConsistentRows() throws Exception {
        var result = run("other.PurchaseMapper.search", """
                <select>SELECT o.id,c.name FROM purchase o INNER JOIN tenant c ON c.id=o.tenant_id
                WHERE o.active=0 AND c.id=#{criteria.customerId}
                AND c.name LIKE concat('%',concat(#{keyword},'%'))
                <if test="keys != null">AND o.id IN <foreach collection="keys" item="key" open="(" close=")" separator=",">#{key}</foreach></if>
                </select>
                """, "SELECT o.id,c.name FROM purchase o INNER JOIN tenant c ON c.id=o.tenant_id WHERE o.active=0 AND c.id=? AND c.name LIKE concat('%',concat(?,'%'))");
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertFalse(manifest.queries().isEmpty(), report(result));
        assertTrue(manifest.queries().stream().anyMatch(query -> query.parameters().size() > 3), "至少一组真实多元素集合");
        for (var query : manifest.queries()) {
            assertEquals(JDBCType.BIGINT, query.parameters().get(0).jdbcType());
            try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.prepareStatement(query.sql())) {
                JdbcSamples.bind(statement, query.parameters());
                try (var rows = statement.executeQuery()) {
                    assertTrue(rows.next(), query.id());
                    do { assertNotEquals(12L, rows.getLong(1), "必须保留 active=0 的固定业务过滤"); } while (rows.next());
                }
            }
        }
        assertTrue(report(result).contains("AUTOMATIC_SAMPLE")); assertTrue(report(result).contains("RELATIONAL_SAMPLE"));
        assertFalse(report(result).contains("__SQL_SAMPLE_PROTOTYPE__"));
        var repeated = generate(); assertEquals(Files.readString(result.directory().resolve("querys.json")), Files.readString(repeated.directory().resolve("querys.json")));
    }

    @Test void multipleCollectionCanUseLaterContextWhenFirstRepresentativeHasOnlyOneMember() throws Exception {
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.createStatement()) {
            statement.execute("DELETE FROM purchase WHERE id=11");
            statement.execute("INSERT INTO purchase(id,tenant_id,sku,active) VALUES(14,2,'D',0)");
        }
        var result = run("other.PurchaseMapper.multiple", "<select>SELECT id FROM purchase WHERE active=0 AND tenant_id=#{tenant}"
                + " AND id IN <foreach collection=\"ids\" item=\"id\" open=\"(\" close=\")\" separator=\",\">#{id}</foreach></select>", null);
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertTrue(queries.stream().anyMatch(query -> query.parameters().size() == 3 && Long.valueOf(2).equals(query.parameters().get(0).value())),
                "首个上下文不能形成集合时，继续寻找后续上下文中的真实不同值对");
    }

    @Test void samplesFixedJdbcPositionsWithoutXmlOrBindings() throws Exception {
        var result = run("different.InvoiceMapper.fixed", null, "SELECT id FROM purchase WHERE active=0 AND tenant_id=? AND id=?");
        assertEquals(1, result.queries(), report(result)); assertEquals(0, result.exitCode(), report(result));
        for (var query : new QueryManifestReader().read(result.directory().resolve("querys.json")).queries()) {
            assertEquals(JDBCType.BIGINT, query.parameters().get(0).jdbcType()); assertEquals(JDBCType.BIGINT, query.parameters().get(1).jdbcType());
            assertTrue(List.of(10L,11L,13L).contains(query.parameters().get(1).value()));
        }
    }

    @Test void preservesDecimalAndTimestampBoundariesAndRecomputesBindValue() throws Exception {
        var result = run("different.AccountMapper.window", """
                <select><bind name="term" value="'%' + keyword + '%'"/>
                SELECT p.id FROM purchase p INNER JOIN tenant c ON c.id=p.tenant_id
                WHERE p.active=0 AND p.amount BETWEEN #{low} AND #{high}
                AND p.created &gt;= #{from} AND c.name LIKE #{term}</select>
                """, "SELECT p.id FROM purchase p INNER JOIN tenant c ON c.id=p.tenant_id WHERE p.active=0 AND p.amount BETWEEN ? AND ? AND p.created >= ? AND c.name LIKE ?");
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertFalse(queries.isEmpty(), report(result));
        for (var query : queries) {
            assertEquals(JDBCType.DECIMAL, query.parameters().get(0).jdbcType());
            assertEquals(query.parameters().get(0), query.parameters().get(1));
            assertEquals(JDBCType.TIMESTAMP, query.parameters().get(2).jdbcType());
            assertTrue(query.parameters().get(3).value().toString().startsWith("%"));
        }
    }

    @Test void resolvesRepeatedParameterAcrossUnionAndSubqueryLeafScopes() throws Exception {
        var result = run("other.RelationMapper.members", """
                <select>SELECT a.id FROM (SELECT id FROM purchase WHERE active=0 AND tenant_id IN
                (SELECT id FROM tenant WHERE id=#{key}) UNION ALL SELECT id FROM tenant WHERE id=#{key}) a</select>
                """, "SELECT a.id FROM (SELECT id FROM purchase WHERE active=0 AND tenant_id IN (SELECT id FROM tenant WHERE id=?) UNION ALL SELECT id FROM tenant WHERE id=?) a");
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertEquals(1, queries.size(), report(result));
        for (var query : queries) { assertEquals(2, query.parameters().size()); assertEquals(query.parameters().get(0), query.parameters().get(1)); }
    }

    @Test void rejectsAmbiguousColumnsAndDoesNotExecuteUnknownSamplingFunction() throws Exception {
        var ambiguous = run("other.Mapper.ambiguous", "<select>SELECT p.id FROM purchase p JOIN tenant t ON t.id=p.tenant_id WHERE id=#{key}</select>", "SELECT p.id FROM purchase p JOIN tenant t ON t.id=p.tenant_id WHERE id=?");
        assertFallback(ambiguous); assertTrue(report(ambiguous).contains("歧义"));
        var function = run("other.Mapper.function", "<select>SELECT id FROM purchase WHERE id=#{key} AND SLEEP(1)=0</select>", "SELECT id FROM purchase WHERE id=? AND SLEEP(1)=0");
        assertFallback(function); assertTrue(report(function).contains("尚未支持的表达式"));
    }

    @Test void rejectsHiddenTablesCrossJoinAndPaginationWithoutStableOrderRatherThanGuessingValues() throws Exception {

        var hidden = run("other.Mapper.hidden", "<select>SELECT p.id FROM purchase p WHERE p.tenant_id IN (SELECT id FROM tenant WHERE id=#{key})</select>", "SELECT p.id FROM purchase p WHERE p.tenant_id IN (SELECT id FROM tenant WHERE id=?)");
        assertEquals(1, hidden.queries()); assertFalse(report(hidden).contains("excludedTables"));

        var cross = run("other.Mapper.cross", "<select>SELECT p.id FROM purchase p CROSS JOIN tenant t WHERE p.id=#{key}</select>", "SELECT p.id FROM purchase p CROSS JOIN tenant t WHERE p.id=?");
        assertFallback(cross);
        var page = run("other.Mapper.page", "<select>SELECT id FROM purchase WHERE active=0 LIMIT #{size}</select>", "SELECT id FROM purchase LIMIT ?");
        assertEquals(0, page.queries()); assertTrue(report(page).contains("稳定排序"));
    }

    @Test void distinguishesMissingSampleParametersFromUnlimitedCompatibilitySampling() throws Exception {
        var empty = run("other.Mapper.empty", "<select>SELECT id FROM purchase WHERE active=99 AND id=#{key}</select>", "SELECT id FROM purchase WHERE active=99 AND id=?");
        assertFallback(empty); assertEquals(0, empty.exitCode());
        var emptyManifest = new QueryManifestReader().read(empty.directory().resolve("querys.json"));
        assertTrue(emptyManifest.issues().isEmpty());
        assertTrue(emptyManifest.queries().get(0).parameterFallback().reason().contains("SOURCE_EMPTY"));
        assertTrue(emptyManifest.queries().get(0).parameterFallback().reason().contains("无法恢复完整参数"));


        String sql = "SELECT id FROM purchase WHERE id=?";
        var budget = run("other.Mapper.budget", "<select>SELECT id FROM purchase WHERE id=#{key}</select>", sql);
        assertEquals(1, budget.queries()); assertEquals(0, budget.exitCode(), report(budget));
        var budgetManifest = new QueryManifestReader().read(budget.directory().resolve("querys.json"));
        assertTrue(budgetManifest.issues().isEmpty());
        assertTrue(budgetManifest.queries().stream().allMatch(query -> query.sql().equals(sql)));
        assertEquals(Set.of(10L), budgetManifest.queries().stream()
                .map(query -> query.parameters().get(0).value()).collect(Collectors.toSet()));
        assertFalse(report(budget).contains("READ_QUERY_LIMIT"));
        assertFalse(report(budget).contains("SAMPLE_BYTES_LIMIT"));
    }

    @Test void preservesRealDataEqualToPrototypeTextWithoutTruncation() throws Exception {
        try (var connection = DriverManager.getConnection(url,"sa","fixture"); var statement = connection.createStatement()) {
            statement.execute("UPDATE tenant SET name='__SQL_SAMPLE_PROTOTYPE__' WHERE id=1");
        }

        var result = run("other.Mapper.literal", "<select>SELECT id FROM tenant WHERE name=#{term}</select>", "SELECT id FROM tenant WHERE name=?");
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertEquals(1,queries.size(),report(result)); assertTrue(queries.stream().anyMatch(q -> "__SQL_SAMPLE_PROTOTYPE__".equals(q.parameters().get(0).value())));
        JSONObject coverage = JsonSupport.object(JSONObject.parseObject(new JSONObject(result.evidence()).toJSONString()),"覆盖");
        assertFalse(coverage.getJSONObject("autoSampling").getJSONObject("other.Mapper.literal").getJSONArray("reads").getJSONObject(0).getBooleanValue("truncated"));
    }

    @Test void rejectsUninvertibleLikeBindAndRepeatedCalculatedPredicate() throws Exception {
        var like = run("other.Mapper.prefix", "<select>SELECT id FROM tenant WHERE name LIKE concat('prefix',#{term})</select>", "SELECT id FROM tenant WHERE name LIKE concat('prefix',?)");
        assertFallback(like); assertTrue(report(like).contains("非通配符拼接"));
        var bind = run("other.Mapper.convert", "<select><bind name=\"term\" value=\"keyword.toLowerCase()\"/>SELECT id FROM tenant WHERE name=#{term}</select>", "SELECT id FROM tenant WHERE name=?");
        assertEquals(1, bind.queries()); assertEquals(2, bind.exitCode());
        assertTrue(report(bind).contains("复杂 bind"));
        assertTrue(new QueryManifestReader().read(bind.directory().resolve("querys.json")).queries().stream()
                .allMatch(query -> List.of("甲租户", "乙租户").contains(query.parameters().get(0).value())), "提取结构补齐只能使用真实列值，不能假装完成复杂 bind");
        var calculation = run("other.Mapper.calculate", "<select>SELECT id FROM purchase WHERE id=#{key} AND id+1=#{key}</select>", "SELECT id FROM purchase WHERE id=? AND id+1=?");
        assertFallback(calculation); assertTrue(report(calculation).contains("无法反推"));
    }

    @Test void typedTemporalSeedActivatesBranchButOnlyRealTimestampsReachManifest() throws Exception {
        inputFixture.generation(Map.of("other.Mapper.temporal",Map.of("parameterTypes",Map.of("since","TIMESTAMP"))));
        var result = run("other.Mapper.temporal", "<select>SELECT id FROM purchase WHERE active=0 <if test=\"since != null\">AND created &gt;= #{since}</if></select>", "SELECT id FROM purchase WHERE active=0");
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertTrue(queries.stream().anyMatch(query -> !query.parameters().isEmpty()),report(result));
        for (var query : queries) if (!query.parameters().isEmpty()) {
            assertEquals(JDBCType.TIMESTAMP,query.parameters().get(0).jdbcType());
            assertTrue(query.parameters().get(0).value().toString().startsWith("2025-"));
        }
    }

    @Test void textualReversedComparisonsAndBooleanConstantsActivateGenericBranches() throws Exception {
        var result = run("other.Mapper.control", "<select>SELECT id FROM purchase WHERE active=0 <if test=\"'open' eq state and enabled == true\">AND sku=#{code}</if></select>", "SELECT id FROM purchase WHERE active=0");
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertTrue(queries.stream().anyMatch(query -> !query.parameters().isEmpty()),report(result));
        assertTrue(queries.stream().anyMatch(query -> query.parameters().isEmpty()));
        for (var query : queries) if (!query.parameters().isEmpty()) assertTrue(List.of("A","B","C").contains(query.parameters().get(0).value()));
    }

    /** 查询忽略人工数量预算，真实映射失败仍保留缺口。 */
    @Test void tinyStructureBudgetDoesNotDiscardAvailableQueryBranches() throws Exception {

        String id = "other.Mapper.limited";
        var result = run(id, "<select>SELECT id FROM purchase WHERE 1=1 <if test=\"enabled == true\">AND active=0</if></select>",
                "SELECT id FROM purchase WHERE 1=1");
        JSONObject coverage = JsonSupport.object(JSONObject.parseObject(new JSONObject(result.evidence()).toJSONString()), "覆盖");
        JSONObject seeds = coverage.getJSONObject("autoSampling").getJSONObject(id).getJSONObject("seedCoverage");
        assertTrue(seeds.getIntValue("candidateAttempts") > 1);
        assertFalse(seeds.getBooleanValue("truncated"));
        assertTrue(seeds.getJSONArray("unobserved").isEmpty());
        assertEquals(2, result.queries());
        assertEquals(0, result.exitCode(), report(result));
        assertEquals("COMPLETE", coverage.getString("status"));
        assertFalse(report(result).contains("STRUCTURE_LIMIT"));
        var sqls = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries().stream()
                .map(query -> query.sql().replaceAll("\\s+", " ").trim()).collect(Collectors.toSet());
        assertEquals(Set.of("SELECT id FROM purchase WHERE 1=1", "SELECT id FROM purchase WHERE 1=1 AND active=0"), sqls);

        // 映射失败的提取条件使用置假兜底，仍保留原失败原因。
        var invalid = run("other.Mapper.invalid", "<select>SELECT id FROM purchase WHERE id+1=#{key} <if test=\"enabled == true\">AND active=0</if></select>",
                "SELECT id FROM purchase WHERE id+1=?");
        assertEquals(0, invalid.exitCode());
        assertFallback(invalid);
        assertTrue(report(invalid).contains("AUTO_SAMPLING_GAP"));
        assertFalse(report(invalid).contains("STRUCTURE_LIMIT"));
    }

    @Test void preservesSampledNullEqualitiesAndAllBindingsInCompatibilityQuery() throws Exception {
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.createStatement()) {
            statement.execute("UPDATE purchase SET sku=NULL,amount=NULL");
        }

        var result = run("other.Mapper.nullFields", null, "SELECT id FROM purchase WHERE sku=? AND id=? AND ?=amount");
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertEquals(1, queries.size(), report(result));
        var query = queries.stream().filter(q -> Long.valueOf(10).equals(q.parameters().get(1).value())).findFirst().orElseThrow();
        assertEquals("SELECT id FROM purchase WHERE sku=? AND id=? AND ?=amount", query.sql());
        assertEquals(3, query.parameters().size());
        assertNull(query.parameters().get(0).value());
        assertEquals(10L, query.parameters().get(1).value());
        assertNull(query.parameters().get(2).value());
        assertTrue(JsonSupport.object(JSONObject.parseObject(new JSONObject(result.evidence()).toJSONString()), "覆盖")
                .getJSONArray("skippedQueries").isEmpty());
        assertFalse(report(result).contains("nullPredicateAdaptation"));
        assertEquals(0, result.exitCode());
    }

    @Test void leavesExplicitNullParametersAndOriginalSqlUntouched() throws Exception {
        String id = "other.Mapper.explicitNull";
        inputFixture.generation(Map.of(id, Map.of("scenarios", List.of(Map.of("parameters",
                List.of(Map.of("jdbcType", "VARCHAR", "value", "A"), JSONObject.parseObject("{\"jdbcType\":\"BIGINT\",\"value\":null}")))))));
        var result = run(id, null, "SELECT id FROM purchase WHERE sku=? AND id=?");
        assertEquals(1, result.queries());
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertTrue(manifest.issues().isEmpty());
        var query = manifest.queries().get(0);
        assertEquals("SELECT id FROM purchase WHERE sku=? AND id=?", query.sql());
        assertEquals(2, query.parameters().size());
        assertEquals("A", query.parameters().get(0).value());
        assertNull(query.parameters().get(1).value());
        assertEquals(0, result.exitCode());
        assertFalse(report(result).contains("nullPredicateAdaptation"));
    }

    private ManifestGeneration.Result run(String id, String template, String sql) throws Exception {
        JSONObject definition = new JSONObject(); definition.put("id",id); definition.put("sourceType",template == null ? "ANNOTATION" : "XML");
        definition.put("parameterMode","SAMPLE"); definition.put("parameterizedSql",sql); if (template != null) definition.put("template",template);
        JsonSupport.write(Path.of(config.getString("input")).resolve("sql.json"),List.of(definition)); return generate();
    }
    private ManifestGeneration.Result generate() throws Exception {
        Path file = temporary.resolve("generator.json"); JsonSupport.write(file, config); return new ManifestGeneration().run(inputFixture.apply(GeneratorConfig.read(file)));
    }
    private String report(ManifestGeneration.Result result) throws Exception { return JSONObject.parseObject(new JSONObject(result.evidence()).toJSONString()).toJSONString(); }
}
