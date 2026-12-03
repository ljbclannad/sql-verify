package com.kairui.tools.sqlgenerate.generation;

import com.kairui.tools.sqlgenerate.InputFixture;
import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlquery.QueryManifestReader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 兼容性覆盖关注 SQL 是否进入验证，不以源侧有数据作为生成前提。 */
class QueryCompatibilityCoverageTest {
    private final InputFixture inputFixture = new InputFixture();
    @TempDir Path temporary;
    private JSONObject config;

    @BeforeEach void setup() throws Exception {
        Path input = Files.createDirectory(temporary.resolve("input"));
        config = new JSONObject();
        config.put("input", input.toString());
        config.put("output", temporary.resolve("output").toString());
        String url = "jdbc:h2:mem:" + temporary.getFileName() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE demo(id INTEGER PRIMARY KEY)");
            statement.execute("INSERT INTO demo VALUES (1)");
        }
        Path password = temporary.resolve("password.txt");
        Files.writeString(password, "fixture");
        config.put("datasource", Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", url,
                "username", "sa", "passwordFile", password.toString()));
    }

    @Test void emptyAndSourceFailureRemainExecutableCases() throws Exception {
        var result = run(List.of(definition("empty", "XML", "SELECT id FROM demo WHERE id=99"),
                definition("error", "XML", "SELECT missing_column FROM demo")));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(2, manifest.queries().size());
        assertTrue(manifest.issues().isEmpty());
        String coverage = JSONObject.parseObject(new JSONObject(result.evidence()).toJSONString()).toJSONString();
        assertTrue(coverage.contains("EMPTY"));
        assertTrue(coverage.contains("FAILED"));
        assertFalse(coverage.contains("NO_EXECUTION_REQUIRED"));
    }

    @Test void jsonSerializeQueryIsRetainedForVerification() throws Exception {


        JSONObject definition = new JSONObject(definition("jsonSerialize", "XML", "SELECT JSON_SERIALIZE(id) FROM demo WHERE id=?"));
        definition.put("template", "<select>SELECT JSON_SERIALIZE(id) FROM demo WHERE id=#{id}</select>");
        var result = run(List.of(definition));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertFalse(manifest.queries().isEmpty());
        assertTrue(manifest.issues().isEmpty());
        assertTrue(manifest.queries().stream().allMatch(query -> query.sql().contains("JSON_SERIALIZE")
                && query.parameters().size() == 1));
    }

    @Test void fixedParametersSurviveMissingSourceTableMetadata() throws Exception {
        inputFixture.generation(Map.of("missing", Map.of("scenarios", List.of(
                Map.of("parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 1)))))));
        var result = run(List.of(definition("missing", "XML", "SELECT id FROM missing_table WHERE id=?")));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(1, manifest.queries().size(), "固定输入不能被源库元数据错误阻止");
        assertEquals(1, manifest.queries().get(0).parameters().get(0).value());
    }

    @Test void everyDefinitionProducesAnInitialCase() throws Exception {


        var result = run(List.of(definition("first", "GENERATED", "SELECT id FROM demo"),
                definition("second", "GENERATED", "SELECT id FROM demo WHERE id=1")));
        assertEquals(2, result.queries());
        var coverage = (JSONObject) JSONObject.parseObject(new JSONObject(result.evidence()).toJSONString());
        assertTrue(coverage.getJSONArray("definitionOutcomes").stream().allMatch(raw ->
                ((JSONObject) raw).getIntValue("queryCount") > 0));
    }

    @Test void parameterGapsBecomeClearlyMarkedFalsePredicates() throws Exception {
        config.remove("datasource");
        var result = run(List.of(definition("unbound", "XML", "SELECT id FROM demo WHERE id=?"),
                definition("constant", "XML", "SELECT 1")));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(2, manifest.queries().size());
        assertTrue(manifest.issues().isEmpty());
        assertEquals(2, manifest.total());
        assertEquals(1, manifest.queries().stream().filter(query -> query.parameterFallback() != null).count());
        assertEquals(0, result.exitCode());
    }

    @Test void invalidDefinitionDoesNotStopLaterValidInputs() throws Exception {

        inputFixture.generation(Map.of("later", Map.of("scenarios", List.of(
                Map.of("parameters", List.of()),
                Map.of("parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 1)))))));
        var result = run(List.of(definition("first", "XML", "SELECT 1"),
                definition("later", "XML", "SELECT id FROM demo WHERE id=?")));
        assertEquals(2, result.queries(), "无效首场景不能耗掉本定义的基础覆盖机会");
        var issues = new QueryManifestReader().read(result.directory().resolve("querys.json")).issues();
        assertEquals(1, issues.size(), "失败的显式首场景仍须交付，不能被后续同 SQL 成功掩盖");
        assertTrue(issues.get(0).message().contains("SCENARIO_1"));
    }

    @Test void unavailableSamplingConnectionDoesNotDiscardCompleteInputs() throws Exception {
        config.getJSONObject("datasource").put("jdbcUrl", "jdbc:h2:mem:absent_" + temporary.getFileName() + ";IFEXISTS=TRUE");
        var result = run(List.of(definition("fixed", "XML", "SELECT 1"),
                definition("needsSample", "XML", "SELECT id FROM demo WHERE id=?")));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(2, manifest.queries().size());
        assertTrue(manifest.issues().isEmpty());
        assertTrue(manifest.queries().stream().anyMatch(query -> query.parameterFallback() != null));
        assertEquals(0, result.exitCode());
    }

    @Test void ambiguousSourcesHaveSeparateVisibleGenerationIssues() throws Exception {
        config.remove("datasource");
        var result = run(List.of(definition("same", "XML", "SELECT 1"),
                definition("same", "GENERATED", "SELECT 2")));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(0, manifest.issues().size());
        assertEquals(2, manifest.queries().size());
        assertNotEquals(manifest.queries().get(0).id(), manifest.queries().get(1).id());
    }

    @Test void everyExtractedVariantParticipatesInGeneration() throws Exception {






        JSONObject definition = new JSONObject(definition("variants", "XML", "SELECT id FROM demo"));
        definition.put("variants", List.of(Map.of("parameterizedSql", "SELECT id FROM demo WHERE id=99"),
                Map.of("parameterizedSql", "SELECT id FROM demo WHERE id=?")));
        var result = run(List.of(definition));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertTrue(manifest.issues().isEmpty(), manifest.issues().toString());
        assertEquals(3, manifest.queries().stream().map(q -> q.sql()).distinct().count());
        assertTrue(manifest.queries().stream().anyMatch(q -> !q.parameters().isEmpty()));
    }

    @Test void missingVariantGetsFallbackEvenWhenOtherSqlOfDefinitionWasGenerated() throws Exception {
        config.remove("datasource");
        JSONObject definition = new JSONObject(definition("partlyGenerated", "XML", "SELECT 1"));
        definition.put("variants", List.of(Map.of("parameterizedSql", "SELECT id FROM demo WHERE id=?")));
        var result = run(List.of(definition));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(2, manifest.queries().size());
        assertTrue(manifest.issues().isEmpty());
        var fallback = manifest.queries().stream().filter(query -> query.parameterFallback() != null).findFirst().orElseThrow();
        assertEquals("SELECT id FROM demo WHERE id=?", fallback.parameterFallback().originalSql());
        assertEquals(0, result.exitCode());
    }

    @Test void queryVariantsCannotGenerateWritesAndMalformedVariantsRemainVisible() throws Exception {
        JSONObject definition = new JSONObject(definition("queryOnly", "GENERATED", "SELECT id FROM demo"));
        definition.put("variants", List.of(Map.of("parameterizedSql", "UPDATE demo SET id=? WHERE id=?"), Map.of()));
        var result = run(List.of(definition));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(1, manifest.queries().size());
        assertEquals(0, result.dmlCases());
        assertEquals(2, manifest.issues().size());
        assertTrue(manifest.issues().stream().anyMatch(issue -> issue.message().contains("QUERY_OPERATION_MISMATCH")));
        assertTrue(manifest.issues().stream().anyMatch(issue -> issue.message().contains("VARIANT_2")));
        assertEquals(2, result.exitCode());
    }

    private Map<String, Object> definition(String id, String source, String sql) {
        return Map.of("id", id, "sourceType", source, "status", "FILLED", "template", sql, "parameterizedSql", sql);
    }

    @Test void queryTemplateCannotTurnExplicitFixedInputIntoDml() throws Exception {
        JSONObject definition = new JSONObject(definition("mismatched", "XML", "UPDATE demo SET id=? WHERE id=?"));
        definition.put("template", "<select>SELECT id FROM demo</select>");
        inputFixture.generation(Map.of("mismatched", Map.of("scenarios", List.of(Map.of("parameters", List.of(
                Map.of("jdbcType", "INTEGER", "value", 2), Map.of("jdbcType", "INTEGER", "value", 1)))))));
        var result = run(List.of(definition));
        assertEquals(0, result.dmlCases());
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(1, manifest.issues().size());
        assertTrue(manifest.issues().get(0).message().contains("QUERY_OPERATION_MISMATCH"));
    }

    private ManifestGeneration.Result run(List<Map<String, Object>> definitions) throws Exception {
        JsonSupport.write(Path.of(config.getString("input")).resolve("sql.json"), definitions);
        Path file = temporary.resolve("config.json");
        JsonSupport.write(file, config);
        return new ManifestGeneration().run(inputFixture.apply(GeneratorConfig.read(file)));
    }
}
