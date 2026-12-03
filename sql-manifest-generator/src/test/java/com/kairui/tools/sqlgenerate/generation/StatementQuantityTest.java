package com.kairui.tools.sqlgenerate.generation;

import com.kairui.tools.sqlgenerate.InputFixture;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.support.JsonSupport;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 查询保留全部有效输入，跨定义合并相同用例；旧数量配置不再排除查询。 */
class StatementQuantityTest {
    private final InputFixture inputFixture = new InputFixture();
    @TempDir Path temporary;

    @Test void retainsAllUniqueCasesForEachDefinitionAndMergesDuplicateSources() throws Exception {
        JSONObject config = config(List.of(definition("sample.first", "XML"), definition("sample.second", "XML")));
        List<Map<String, Object>> scenarios = scenes(20);
        Map<String, Object> duplicate = new LinkedHashMap<>(scenarios.get(0)); duplicate.put("name", "重复输入");
        scenarios.add(0, duplicate);
        inputFixture.generation(Map.of("sample.first", Map.of("scenarios", scenarios), "sample.second", Map.of("scenarios", scenes(20))));
        var result = run(config);
        assertEquals(20, result.queries()); assertEquals(0, result.exitCode());
        JSONObject report = report(result);
        assertEquals("ALL_EXTRACTED_SQL", report.getString("queryCoverage"));
        for (String id : List.of("sample.first", "sample.second")) {
            JSONObject selection = report.getJSONObject("statementSelections").getJSONObject(id);
            assertEquals("UNLIMITED", selection.getString("limit"));
            assertEquals(20, selection.getIntValue("selectedCount"));
            assertEquals(0, selection.getIntValue("excludedCount"));
        }
        assertEquals(20, report.getJSONObject("xmlScenarios").getIntValue("sample.first"));
        assertEquals(20, report.getJSONObject("xmlScenarios").getIntValue("sample.second"));
        assertEquals("COMPLETE", report.getString("status"));
        assertTrue(report.getJSONArray("diagnostics").isEmpty());
        for (Object item : report.getJSONArray("entries")) {
            Set<String> ids = ((JSONObject) item).getJSONArray("sources").stream()
                    .map(source -> ((JSONObject) source).getString("id")).collect(Collectors.toSet());
            assertEquals(Set.of("sample.first", "sample.second"), ids);
        }
        assertEquals(Files.readString(result.directory().resolve("querys.json")), Files.readString(run(config).directory().resolve("querys.json")));
    }

    @Test void differentSqlDefinitionsRetainAllInputs() throws Exception {
        Map<String, Object> second = new LinkedHashMap<>(definition("sample.second", "XML"));
        second.put("template", "<select>SELECT #{id} AS otherId</select>");
        second.put("parameterizedSql", "SELECT ? AS otherId");
        JSONObject config = config(List.of(definition("sample.first", "XML"), second));
        inputFixture.generation(Map.of("sample.first", Map.of("scenarios", scenes(15)), "sample.second", Map.of("scenarios", scenes(15))));
        var result = run(config);
        assertEquals(30, result.queries()); assertEquals(0, result.exitCode());
    }

    @Test void allDistinctScenariosBecomeQueryInputs() throws Exception {
        JSONObject config = config(List.of(definition("sample.first", "XML")));
        inputFixture.generation(Map.of("sample.first", Map.of("scenarios", scenes(20))));
        for (int limit : List.of(2, 15)) {

            var result = run(config);
            assertEquals(20, result.queries()); assertEquals(0, result.exitCode());
        }
    }

    @Test void duplicateInputsDoNotCreateAdditionalCases() throws Exception {
        JSONObject config = config(List.of(definition("sample.first", "XML")));
        List<Map<String, Object>> scenarios = scenes(2);
        for (var scene : scenes(2)) {
            Map<String, Object> duplicate = new LinkedHashMap<>(scene); duplicate.put("name", "重复-" + scene.get("name"));
            scenarios.add(duplicate);
        }
        inputFixture.generation(Map.of("sample.first", Map.of("scenarios", scenarios)));
        var result = run(config);
        assertEquals(2, result.queries()); assertEquals(0, result.exitCode());
        assertTrue(report(result).getJSONArray("diagnostics").isEmpty());
    }

    @Test void complexNonXmlQueriesAlsoRetainAllInputs() throws Exception {
        JSONObject config = config(List.of(definition("sample.first", "PROVIDER")));
        inputFixture.generation(Map.of("sample.first", Map.of("scenarios", scenes(20))));
        var result = run(config);
        assertEquals(20, result.queries()); assertEquals(0, result.exitCode());
        assertFalse(report(result).toString().contains("SCENARIO_LIMIT"));
    }

    @Test void allExplicitParameterInputsAreEvaluated() throws Exception {
        JSONObject config = config(List.of(definition("sample.first", "XML")));

        inputFixture.generation(Map.of("sample.first", Map.of("scenarios", scenes(20))));
        var result = run(config);
        assertEquals(20, result.queries()); assertEquals(0, result.exitCode());
        assertFalse(report(result).toString().contains("ATTEMPT_LIMIT"));
    }

    @Test void rejectedInputsDoNotConsumeQuantityAndTheirErrorsRemainVisible() throws Exception {
        JSONObject config = config(List.of(definition("sample.first", "XML")));
        List<Map<String, Object>> scenarios = scenes(20);
        scenarios.add(0, Map.of("name", "占位符数量错误", "parameters", List.of(
                Map.of("jdbcType", "INTEGER", "value", 1), Map.of("jdbcType", "INTEGER", "value", 2))));
        inputFixture.generation(Map.of("sample.first", Map.of("scenarios", scenarios)));
        var result = run(config);
        assertEquals(20, result.queries()); assertEquals(2, result.exitCode());
        assertTrue(report(result).toString().contains("CANDIDATE_REJECTED"));
        assertFalse(report(result).toString().contains("SCENARIO_LIMIT"));
    }

    private JSONObject config(List<Map<String, Object>> definitions) throws Exception {
        Path input = temporary.resolve("export"); Files.createDirectories(input);
        JsonSupport.write(input.resolve("sql.json"), definitions); JsonSupport.write(input.resolve("errors.json"), List.of());
        JSONObject config = new JSONObject(); config.put("input", input.toString()); config.put("output", temporary.resolve("output").toString());
        return config;
    }

    private static Map<String, Object> definition(String id, String sourceType) {
        return Map.of("id", id, "sourceType", sourceType, "status", "FILLED", "source", "fixture", "databaseId", "",
                "parameterMode", "SAMPLE", "template", sourceType.equals("XML") ? "<select>SELECT #{id} AS id</select>" : "SELECT #{id} AS id",
                "parameterizedSql", "SELECT ? AS id");
    }

    private static List<Map<String, Object>> scenes(int count) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int id = 1; id <= count; id++) result.add(Map.of("name", "id-" + id, "expand", false,
                "values", Map.of("id", Map.of("jdbcType", "INTEGER", "value", id))));
        return result;
    }

    private ManifestGeneration.Result run(JSONObject config) throws Exception {
        Path file = temporary.resolve("generator.json"); JsonSupport.write(file, config);
        return new ManifestGeneration().run(inputFixture.apply(GeneratorConfig.read(file)));
    }

    private JSONObject report(ManifestGeneration.Result result) throws Exception {
        return JsonSupport.object(JSONObject.parseObject(new JSONObject(result.evidence()).toJSONString()), "覆盖报告");
    }
}
