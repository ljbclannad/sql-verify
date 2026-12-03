package com.kairui.tools.sqlgenerate.generation;

import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlquery.QueryManifestReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;

/** 直接使用三字段配置验证全量交付，不通过历史夹具适配器。 */
class GeneratorCoreContractTest {
    @TempDir Path temporary;

    @Test void malformedParametersAndProfilesDoNotBlockLaterSql() throws Exception {
        JSONObject nullParameters = new JSONObject(Map.of("id", "badParameters", "sourceType", "PROVIDER", "parameterizedSql", "SELECT ?"));
        nullParameters.put("parameters", null);
        JSONObject nullProfile = new JSONObject(Map.of("id", "badProfile", "sourceType", "PROVIDER", "parameterizedSql", "SELECT ?"));
        nullProfile.put("generation", null);
        var result = generate(List.of(nullParameters, nullProfile, Map.of("id", "badStructure", "sourceType", 3), definition("ok", "SELECT 2")));
        assertEquals(2, result.exitCode());
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(List.of("SELECT 2"), manifest.queries().stream().map(q -> q.sql()).toList());
        assertEquals(2, manifest.issues().size());
        var error = (JSONObject) JsonSupport.read(result.directory().resolve("error.json"));
        assertEquals("PARTIAL", error.getString("status"));
        assertTrue(error.getJSONArray("errors").toString().contains("INVALID_INPUT"));
        assertEquals(Set.of("querys.json", "dml-case.json", "error.json"), outputNames(result));
    }

    @Test void variantOnlyQueriesIncludeFailuresAndExplicitParameters() throws Exception {
        var result = generate(List.of(Map.of("id", "onlyVariants", "sourceType", "PROVIDER", "variants", List.of(
                Map.of("parameterizedSql", "SELECT ?"),
                Map.of("parameterizedSql", "SELECT ? + 1", "parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 9))),
                Map.of("parameterizedSql", "SELECT 3"), Map.of("status", "FAILED")))));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(2, result.exitCode());
        assertEquals(2, manifest.queries().size());
        assertEquals(2, manifest.issues().size());
        assertTrue(manifest.issues().stream().anyMatch(i -> "SELECT ?".equals(i.sql())));
        assertTrue(manifest.queries().stream().anyMatch(q -> q.parameters().size() == 1 && q.parameters().get(0).value().equals(9)));
        assertTrue(manifest.issues().stream().anyMatch(i -> i.message().contains("VARIANT_4")));
    }

    @Test void validVariantOnlyInputDoesNotRequireAnArtificialTopLevelSql() throws Exception {
        var result = generate(List.of(Map.of("id", "variants", "sourceType", "GENERATED", "variants", List.of(
                Map.of("parameterizedSql", "SELECT 1"), Map.of("parameterizedSql", "SELECT 2")))));
        assertEquals(0, result.exitCode(), result.evidence().toString());
        assertEquals(2, result.queries());
        assertEquals(Set.of("querys.json", "dml-case.json"), outputNames(result));
    }

    @Test void identicalVariantSqlPreservesEveryExplicitParameterSet() throws Exception {
        List<Map<String, Object>> variants = IntStream.rangeClosed(1, 2).mapToObj(i -> Map.<String,Object>of(
                "parameterizedSql", "SELECT ?", "parameters", List.of(Map.of("jdbcType", "INTEGER", "value", i)))).toList();
        var result = generate(List.of(Map.of("id", "explicitVariants", "sourceType", "PROVIDER", "parameterizedSql", "SELECT ?",
                "parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 0)), "variants", variants)));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(0, result.exitCode(), result.evidence().toString());
        assertEquals(Set.of(0, 1, 2), manifest.queries().stream().map(q -> q.parameters().get(0).value()).collect(Collectors.toSet()));
        assertTrue(manifest.issues().isEmpty());
    }

    @Test void successfulSameSqlDoesNotHideFailedExplicitVariantsOrScenarios() throws Exception {
        JSONObject missing = new JSONObject(Map.of("parameterizedSql", "SELECT ?")); missing.put("parameters", null);
        var broken = Map.of("parameterizedSql", "SELECT ?", "parameters", List.of(Map.of("jdbcType", "VARCHAR", "value", 7)));
        JSONObject reverse = new JSONObject(Map.of("id", "topLevelFailure", "sourceType", "PROVIDER", "parameterizedSql", "SELECT ?",
                "variants", List.of(Map.of("parameterizedSql", "SELECT ?", "parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 3))))));
        reverse.put("parameters", null);
        var scenarios = List.of(Map.of("name", "valid", "parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 2))),
                Map.of("name", "invalid", "parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 9), Map.of("jdbcType", "INTEGER", "value", 10))));
        var result = generate(List.of(Map.of("id", "variantFailures", "sourceType", "PROVIDER", "parameterizedSql", "SELECT ?",
                "parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 1)), "variants", List.of(missing, broken)),
                Map.of("id", "scenarioFailure", "sourceType", "PROVIDER", "parameterizedSql", "SELECT ?", "generation", Map.of("scenarios", scenarios)), reverse));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(2, result.exitCode(), result.evidence().toString()); assertEquals(3, manifest.queries().size(), result.evidence().toString());
        assertEquals(4, manifest.issues().size(), "两条显式变体、一条显式场景及反向顶层失败都必须随清单交付");
        assertTrue(manifest.issues().stream().anyMatch(issue -> issue.message().contains("VARIANT_1")));
        assertTrue(manifest.issues().stream().anyMatch(issue -> issue.message().contains("VARIANT_2")));
        assertTrue(manifest.issues().stream().anyMatch(issue -> issue.message().contains("invalid")));
        assertTrue(manifest.issues().stream().anyMatch(issue -> issue.message().contains("topLevelFailure") && issue.message().contains("TOP_LEVEL")));
        assertTrue(manifest.issues().stream().allMatch(issue -> "SELECT ?".equals(issue.sql())));
    }

    @Test void malformedMetadataPreservesQuerySqlAndInputLocationInManifestIssue() throws Exception {
        var result = generate(List.of(Map.of("id", "metadataFailure", "parameterizedSql", "SELECT 42"), definition("ok", "SELECT 1")));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(2, result.exitCode()); assertEquals(1, manifest.queries().size());
        assertEquals(1, manifest.issues().size());
        assertEquals("SELECT 42", manifest.issues().get(0).sql());
        assertTrue(manifest.issues().get(0).message().contains("sql.json[1]"));
        assertTrue(manifest.issues().get(0).message().contains("INVALID_INPUT"));
    }

    @Test void inputsBeyondFormerGlobalCountAreAllGenerated() throws Exception {
        var definitions = IntStream.range(0, 10005).mapToObj(i -> definition("query-" + i, "SELECT " + i)).toList();
        var result = generate(definitions);
        assertEquals(0, result.exitCode());
        assertEquals(10005, result.queries());
        assertEquals(10005, new QueryManifestReader().read(result.directory().resolve("querys.json")).queries().size());
        assertEquals(Set.of("querys.json", "dml-case.json"), outputNames(result));
    }

    @Test void unreadableInputProducesFailureArtifact() throws Exception {
        Path config = temporary.resolve("config.json");
        JsonSupport.write(config, Map.of("input", "missing.json", "output", "out"));
        var result = new ManifestGeneration().run(GeneratorConfig.read(config));
        assertEquals(1, result.exitCode());
        var error = (JSONObject) JsonSupport.read(result.directory().resolve("error.json"));
        assertEquals("FAILED", error.getString("status"));
        assertFalse(error.getJSONArray("errors").isEmpty());
        assertEquals(Set.of("querys.json", "dml-case.json", "error.json"), outputNames(result));
    }

    private ManifestGeneration.Result generate(List<?> definitions) throws Exception {
        Path input = temporary.resolve("sql.json"); JsonSupport.write(input, definitions);
        Path config = temporary.resolve("config.json");
        JsonSupport.write(config, Map.of("input", input.getFileName().toString(), "output", "out"));
        return new ManifestGeneration().run(GeneratorConfig.read(config));
    }
    private Map<String, Object> definition(String id, String sql) {
        return Map.of("id", id, "sourceType", "PROVIDER", "parameterizedSql", sql);
    }
    private Set<String> outputNames(ManifestGeneration.Result result) throws Exception {
        try (var files = Files.list(result.directory())) {
            return files.map(p -> p.getFileName().toString()).collect(Collectors.toSet());
        }
    }
}
