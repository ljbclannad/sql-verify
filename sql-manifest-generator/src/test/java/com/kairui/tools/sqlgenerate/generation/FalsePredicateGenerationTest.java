package com.kairui.tools.sqlgenerate.generation;

import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlquery.QueryManifestReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FalsePredicateGenerationTest {
    @TempDir Path temporary;

    @Test void absentSamplesStillDeliverUnknownFunctionForDatabaseValidation() throws Exception {
        var result = run(List.of(definition("function", "SELECT JSON_SERIALIZE(id) FROM absent_table WHERE id=?")));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(1, manifest.queries().size());
        assertTrue(manifest.issues().isEmpty());
        assertEquals(0, result.exitCode());
        assertFalse(Files.exists(result.directory().resolve("error.json")));
        var query = manifest.queries().get(0);
        assertTrue(query.sql().contains("JSON_SERIALIZE"));
        assertTrue(query.parameters().isEmpty());
        assertTrue(Files.readString(result.directory().resolve("querys.json")).contains("PREDICATE_FALSE"));
    }

    @Test void retainsEachOriginalStructureEvenWhenRewrittenSqlIsEqual() throws Exception {
        var entry = new JSONObject(definition("variants", "SELECT id FROM a WHERE id=?"));
        entry.put("variants", List.of(Map.of("parameterizedSql", "SELECT id FROM a WHERE kind=?")));
        var result = run(List.of(entry));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(2, manifest.queries().size());
        assertEquals(1, manifest.queries().stream().map(query -> query.sql()).distinct().count());
        assertTrue(manifest.issues().isEmpty());
    }

    @Test void validExplicitParametersRemainUnchangedAndNonPredicateGapRemains() throws Exception {
        var fixed = new JSONObject(definition("fixed", "SELECT id FROM a WHERE id=?"));
        fixed.put("parameters", List.of(Map.of("jdbcType", "INTEGER", "value", 8)));
        var result = run(List.of(fixed, definition("projection", "SELECT ? FROM a WHERE id=?")));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertEquals(1, manifest.queries().size());
        assertEquals(8, manifest.queries().get(0).parameters().get(0).value());
        assertEquals(1, manifest.issues().size());
        assertTrue(manifest.issues().get(0).message().contains("非条件位置"));
        assertEquals(2, result.exitCode());
    }

    @Test void bindsRepeatedProjectionControlBeforeReplacingUnknownConditions() throws Exception {
        var entry = new JSONObject(definition("projectionControl", "SELECT CASE WHEN ?=1 THEN 'a' WHEN ?=2 THEN 'b' END label FROM absent_table WHERE kind=? AND id=?"));
        entry.put("parameterPaths", List.of("kind", "kind", "kind", "id"));
        var result = run(List.of(entry));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertTrue(manifest.issues().isEmpty(), manifest.issues().toString());
        assertEquals(1, manifest.queries().size());
        var query = manifest.queries().get(0);
        assertEquals(3, query.parameters().size());
        assertEquals(1, query.parameters().stream().map(parameter -> parameter.value()).distinct().count());
        assertTrue(query.sql().contains("CASE"));
        assertTrue(query.sql().contains("kind = ?"));
        assertTrue(query.sql().contains("1 = 0"));
        assertTrue(query.parameterFallback().reason().contains("SQL_CONTROL_CONSTANT"));
    }

    @Test void invalidParameterIdentityCannotBorrowTopLevelPathsForVariant() throws Exception {
        var entry = new JSONObject(definition("identity", "SELECT ? FROM a WHERE id=?"));
        entry.put("parameterPaths", List.of("same"));
        var result = run(List.of(entry));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertTrue(manifest.queries().isEmpty());
        assertFalse(manifest.issues().isEmpty());
    }

    private ManifestGeneration.Result run(List<?> definitions) throws Exception {
        Path input = temporary.resolve("input.json");
        JsonSupport.write(input, definitions);
        Path config = temporary.resolve("config.json");
        JsonSupport.write(config, Map.of("input", input.toString(), "output", temporary.resolve("output").toString()));
        return new ManifestGeneration().run(GeneratorConfig.read(config));
    }

    private Map<String, Object> definition(String id, String sql) {
        return Map.of("id", id, "sourceType", "PROVIDER", "parameterizedSql", sql);
    }
}
