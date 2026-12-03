package com.kairui.tools.sqlgenerate.sampling;

import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.generation.ManifestGeneration;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlgenerate.template.TemplateEngine;
import com.kairui.tools.sqlquery.QueryManifestReader;
import com.kairui.tools.sqlquery.QueryParameter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.JDBCType;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 投影参数必须来自同一关联行的列或同路径绑定，不能以结构样例或比较常量冒充真实值。 */
class ProjectionParameterSamplingTest {
    @TempDir Path temporary;
    private JSONObject config;

    @BeforeEach void fixture() throws Exception {
        String url = "jdbc:h2:mem:" + temporary.getFileName() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE shipment(id BIGINT PRIMARY KEY, category INTEGER, active INTEGER, arrived TIMESTAMP)");
            sql.execute("INSERT INTO shipment VALUES(1,7,1,TIMESTAMP '2025-02-01 09:00:00'),(2,8,0,TIMESTAMP '2025-02-02 10:00:00')");
        }
        Path input = temporary.resolve("input"); Files.createDirectory(input);
        Path password = temporary.resolve("password.txt"); Files.writeString(password, "fixture");
        config = new JSONObject();
        config.put("input", input.toString()); config.put("output", temporary.resolve("output").toString());
        config.put("datasource", Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", url, "username", "sa", "passwordFile", password.toString()));
    }

    @Test void samplesCaseTimeParameterAndWhereValueFromSameRowWithoutChangingSql() throws Exception {
        String sql = "SELECT CASE WHEN ? > arrived THEN 1 ELSE 0 END FROM shipment WHERE category=? AND active=1";
        var result = run(sql, null);
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertEquals(0, result.exitCode(), result.evidence().toString());
        assertFalse(queries.isEmpty());
        for (var query : queries) {
            assertNull(query.parameterFallback());
            assertEquals(sql, query.sql());
            assertEquals(JDBCType.TIMESTAMP, query.parameters().get(0).jdbcType());
            assertEquals(LocalDateTime.of(2025, 2, 1, 9, 0), query.parameters().get(0).value());
            assertEquals(7, query.parameters().get(1).value());
        }
    }

    @Test void samplesCaseInsideAggregateFromEligibleGroupRows() throws Exception {
        String sql = "SELECT category,SUM(CASE WHEN active=1 AND ? > arrived THEN 1 ELSE 0 END) "
                + "FROM shipment WHERE active=1 AND id=? GROUP BY category";
        var result = run(sql, null);
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertEquals(0, result.exitCode(), result.evidence().toString());
        assertFalse(queries.isEmpty());
        for (var query : queries) {
            assertNull(query.parameterFallback());
            assertEquals(sql, query.sql());
            assertEquals(LocalDateTime.of(2025, 2, 1, 9, 0), query.parameters().get(0).value());
            assertEquals(1L, query.parameters().get(1).value());
        }
        assertTrue(result.evidence().toString().contains("GROUP_SOURCE_ROWS"));
    }

    @Test void reusesSameTemplatePathForSelectConstantComparisonAndWhereColumn() throws Exception {
        String sql = "SELECT CASE WHEN ?=1 THEN id ELSE category END FROM shipment WHERE category=? AND active=1";
        String template = "<select>SELECT CASE WHEN #{kind}=1 THEN id ELSE category END FROM shipment WHERE category=#{kind} AND active=1</select>";
        var result = run(sql, template);
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertEquals(0, result.exitCode(), result.evidence().toString());
        assertFalse(queries.isEmpty());
        for (var query : queries) {
            assertNull(query.parameterFallback());
            assertEquals(query.parameters().get(0), query.parameters().get(1));
            assertEquals(7, query.parameters().get(0).value(), "必须取同路径真实列值，不得把 CASE 常量 1 当业务参数");
        }
    }

    @Test void doesNotInferIndependentProjectionParameterFromComparisonConstant() throws Exception {
        var bound = bound("SELECT CASE WHEN ?=1 THEN id ELSE category END FROM shipment WHERE category=?", List.of("choice", "category"));
        try (var samples = new JdbcSamples(generatorConfig())) {
            assertThrows(IllegalArgumentException.class, () -> QuerySamplingPlan.build(bound, samples));
            assertTrue(QuerySamplingPlan.buildProjection(bound, samples).stream().allMatch(read -> read.paths().isEmpty()),
                    "真实列采样不能把 CASE 常量冒充列来源；有证据的控制域属于独立兜底策略");
        }
    }

    @Test void projectionOnlySamplingKeepsFixedConditionsWithoutRequiringCalculatedPredicateBindings() throws Exception {
        var bound = bound("SELECT SUM(CASE WHEN ? > arrived THEN 1 ELSE 0 END) FROM shipment "
                + "WHERE active=1 AND category & ? = ? GROUP BY category", List.of("before", "mask", "expected"));
        try (var samples = new JdbcSamples(generatorConfig())) {
            assertThrows(IllegalArgumentException.class, () -> QuerySamplingPlan.build(bound, samples));
            var reads = QuerySamplingPlan.buildProjection(bound, samples);
            assertEquals(1, reads.size());
            var read = reads.get(0);
            assertEquals(List.of("before"), List.copyOf(read.paths().keySet()));
            assertFalse(read.sql().contains("?"));
            assertTrue(read.sql().contains("active = 1"), read.sql());
            var rows = samples.relationalRows(read).rows();
            assertEquals(1, rows.size(), "固定条件不能在投影参数恢复时被放宽");
            assertEquals(LocalDateTime.of(2025, 2, 1, 9, 0), rows.get(0).get(0).value());
        }
    }

    @Test void projectionOnlySamplingDoesNotMergeIndependentScopes() throws Exception {
        var bound = bound("SELECT CASE WHEN ? > a.arrived THEN 1 ELSE 0 END, "
                + "(SELECT CASE WHEN ? > b.arrived THEN 1 ELSE 0 END FROM shipment b WHERE b.id=2) "
                + "FROM shipment a WHERE a.id=1", List.of("outerTime", "innerTime"));
        try (var samples = new JdbcSamples(generatorConfig())) {
            var reads = QuerySamplingPlan.buildProjection(bound, samples);
            assertEquals(2, reads.size());
            assertTrue(reads.stream().allMatch(read -> read.paths().size() == 1));
            assertEquals(List.of("outerTime"), List.copyOf(reads.get(0).paths().keySet()));
            assertEquals(List.of("innerTime"), List.copyOf(reads.get(1).paths().keySet()));
        }
    }

    @Test void doesNotPretendCalculatedColumnIsAnInvertibleParameterSource() throws Exception {
        var result = run("SELECT CASE WHEN ? > category+1 THEN id ELSE category END FROM shipment WHERE id=?", null);
        assertEquals(0, result.queries());
        assertEquals(2, result.exitCode());
    }

    @Test void doesNotCombineIndependentOuterAndProjectionSubqueryRows() throws Exception {
        var result = run("SELECT (SELECT CASE WHEN ? > b.arrived THEN 1 ELSE 0 END FROM shipment b WHERE b.id=2) "
                + "FROM shipment a WHERE a.id=?", null);
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertTrue(queries.stream().allMatch(query -> query.parameterFallback() != null),
                "不能跨作用域拼装原查询参数；外层条件置假后仅恢复内层投影参数属于明确标记的降级检查");
    }

    private ManifestGeneration.Result run(String sql, String template) throws Exception {
        JSONObject definition = new JSONObject();
        definition.put("id", "example.ShipmentMapper.summary"); definition.put("sourceType", template == null ? "ANNOTATION" : "XML");
        definition.put("parameterMode", "SAMPLE"); definition.put("parameterizedSql", sql);
        if (template != null) definition.put("template", template);
        JsonSupport.write(Path.of(config.getString("input")).resolve("sql.json"), List.of(definition));
        return new ManifestGeneration().run(generatorConfig());
    }

    private GeneratorConfig generatorConfig() throws Exception {
        Path file = temporary.resolve("generator.json"); JsonSupport.write(file, config);
        return GeneratorConfig.read(file);
    }

    private static TemplateEngine.Bound bound(String sql, List<String> paths) {
        List<QueryParameter> parameters = paths.stream().map(path -> new QueryParameter(JDBCType.VARCHAR, "structure-only")).toList();
        return new TemplateEngine.Bound(sql, parameters, List.of(), paths);
    }
}
