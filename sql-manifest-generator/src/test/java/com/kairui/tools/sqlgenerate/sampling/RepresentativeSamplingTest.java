package com.kairui.tools.sqlgenerate.sampling;

import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.generation.ManifestGeneration;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlquery.DmlManifestReader;
import com.kairui.tools.sqlquery.QueryManifestReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** 用接近真实大表的本地 H2 数据量验证结构覆盖不随业务记录数膨胀。 */
class RepresentativeSamplingTest {
    @TempDir Path temporary;
    private String url;

    @Test void largeTableKeepsSqlVariantsAndConstantCandidateAndReadCounts() throws Exception {
        database("CREATE TABLE item(id BIGINT PRIMARY KEY, label VARCHAR(20))",
                "INSERT INTO item SELECT X,'same' FROM SYSTEM_RANGE(1,3)");
        var definitions = List.of(
                Map.<String,Object>of("id", "remove", "sourceType", "PROVIDER", "parameterizedSql", "DELETE FROM item WHERE id=?"),
                Map.<String,Object>of("id", "find", "sourceType", "PROVIDER", "parameterizedSql", "SELECT id FROM item WHERE id=?",
                        "variants", List.of(Map.of("parameterizedSql", "SELECT label FROM item WHERE id=?"))),
                Map.<String,Object>of("id", "bound", "sourceType", "XML", "template", "<select>SELECT label FROM item WHERE id=#{key}</select>",
                        "generation", Map.of("bindings", Map.of("key", "id"))));
        var small = generate(definitions);
        execute("INSERT INTO item SELECT X,'same' FROM SYSTEM_RANGE(4,170000)");
        var large = generate(definitions);
        assertEquals(0, large.exitCode(), large.evidence().toString());
        assertEquals(1, large.dmlCases());
        assertEquals(small.queries(), large.queries());
        assertEquals(JSONObject.from(small.evidence()).getJSONObject("sampling").getIntValue("readQueries"),
                JSONObject.from(large.evidence()).getJSONObject("sampling").getIntValue("readQueries"), "读库次数不随表行数线性增长");
        var queries = new QueryManifestReader().read(large.directory().resolve("querys.json"));
        assertTrue(queries.queries().stream().anyMatch(q -> q.sql().equals("SELECT id FROM item WHERE id=?")));
        assertTrue(queries.queries().stream().anyMatch(q -> q.sql().equals("SELECT label FROM item WHERE id=?")));
        assertTrue(queries.issues().isEmpty());
        assertEquals(1, JSONObject.from(large.evidence()).getJSONObject("autoSampling").getJSONObject("remove").getIntValue("candidateAttempts"));
        var constantUpdate = generate(List.of(Map.of("id", "constantUpdate", "sourceType", "PROVIDER",
                "parameterizedSql", "UPDATE item SET label=? WHERE id=?")));
        assertEquals(2, constantUpdate.exitCode());
        var sampling = JSONObject.from(constantUpdate.evidence()).getJSONObject("autoSampling").getJSONObject("constantUpdate");
        assertEquals(0, sampling.getIntValue("candidateAttempts"), "整列恒定直接报告，不逐行再次扫描整表");
        assertTrue(constantUpdate.evidence().toString().contains("没有可确定的不同真实值"));
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT COUNT(*) FROM item")) {
            assertTrue(result.next()); assertEquals(170000, result.getInt(1));
        }
    }

    @Test void invalidFirstDmlRowDoesNotHideLaterValidRepresentative() throws Exception {
        database("CREATE TABLE item(id BIGINT PRIMARY KEY, amount INTEGER)", "INSERT INTO item VALUES(1,2147483647),(2,1)");
        var result = generate(List.of(Map.of("id", "increment", "sourceType", "PROVIDER", "parameterizedSql", "UPDATE item SET amount=amount+1 WHERE id=?")));
        assertEquals(0, result.exitCode(), result.evidence().toString());
        var cases = new DmlManifestReader().read(result.directory().resolve("dml-case.json")).cases();
        assertEquals(1, cases.size()); assertEquals(2L, cases.get(0).parameters().get(0).value());
    }

    @Test void representativeSelectionPreservesNullEmptyAndDynamicBranchesAndAllExplicitScenarios() throws Exception {
        database("CREATE TABLE item(id BIGINT PRIMARY KEY, label VARCHAR(20))", "INSERT INTO item VALUES(1,NULL),(2,''),(3,'ordinary'),(4,'special')");
        var explicit = IntStream.rangeClosed(1, 120).mapToObj(id -> Map.of("parameters", List.of(Map.of("jdbcType", "INTEGER", "value", id)))).toList();
        List<Map<String,Object>> definitions = new ArrayList<>();
        definitions.add(Map.of("id", "semantic", "sourceType", "XML", "template",
                "<select>SELECT id FROM item WHERE label=#{label}<if test=\"label == 'special'\"> AND id&gt;0</if></select>"));
        definitions.add(Map.of("id", "explicit", "sourceType", "PROVIDER", "parameterizedSql", "SELECT ?", "generation", Map.of("scenarios", explicit)));
        var result = generate(definitions);
        assertEquals(0, result.exitCode(), result.evidence().toString());
        var queries = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertEquals(120, queries.stream().filter(query -> query.sql().equals("SELECT ?")).count());
        assertTrue(queries.stream().anyMatch(query -> query.parameters().stream().anyMatch(parameter -> parameter.value() == null)));
        assertTrue(queries.stream().anyMatch(query -> query.parameters().stream().anyMatch(parameter -> "".equals(parameter.value()))));
        assertTrue(queries.stream().anyMatch(query -> query.sql().contains("AND id>0")));
        assertTrue(queries.stream().anyMatch(query -> query.sql().contains("label=?") && !query.sql().contains("AND id>0")));
    }

    private void database(String... statements) throws Exception {
        url = "jdbc:h2:mem:" + temporary.getFileName() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        execute(statements);
    }

    private void execute(String... statements) throws Exception {
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.createStatement()) {
            for (String sql : statements) statement.execute(sql);
        }
    }

    private ManifestGeneration.Result generate(List<Map<String,Object>> definitions) throws Exception {
        Path input = temporary.resolve("sql.json"), config = temporary.resolve("generator.json"), password = temporary.resolve("password.txt");
        JsonSupport.write(input, definitions); Files.writeString(password, "fixture");
        JsonSupport.write(config, Map.of("input", input.toString(), "output", temporary.resolve("output").toString(), "datasource",
                Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", url, "username", "sa", "passwordFile", password.toString())));
        return new ManifestGeneration().run(GeneratorConfig.read(config));
    }
}
