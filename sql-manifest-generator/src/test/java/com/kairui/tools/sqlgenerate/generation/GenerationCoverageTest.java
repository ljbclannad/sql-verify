package com.kairui.tools.sqlgenerate.generation;

import com.kairui.tools.sqlgenerate.InputFixture;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlquery.QueryManifestReader;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** 查询与 DML 全量生成、完整采样和失败隔离的回归。 */
class GenerationCoverageTest {
    private final InputFixture inputFixture = new InputFixture();
    @TempDir Path temporary;
    private JSONObject config;

    @BeforeEach void setup() throws Exception {
        Path input = temporary.resolve("input"); Files.createDirectories(input);
        config = new JSONObject(); config.put("input", input.toString()); config.put("output", temporary.resolve("output").toString());
    }

    @Test void explicitScenesAndFiniteDomainsAreFullyGenerated() throws Exception {
        definitions(List.of(definition("sample.find", "XML", "<select>SELECT #{id} AS id</select>", "SELECT ? AS id")));

        inputFixture.generation(Map.of("sample.find", Map.of("scenarios", IntStream.range(1, 6).mapToObj(id ->
                Map.of("expand", false, "values", Map.of("id", value(id)))).toList())));
        var attempts = run(); assertEquals(5, attempts.queries()); assertEquals(0, attempts.exitCode());
        assertFalse(report(attempts).toString().contains("ATTEMPT_LIMIT"));
        var inputs = new QueryManifestReader().read(attempts.directory().resolve("querys.json")).queries();
        for (int id = 1; id <= 5; id++) {
            final int expected = id;
            assertTrue(inputs.stream().anyMatch(query -> Integer.valueOf(expected).equals(query.parameters().get(0).value())));
        }

        definitions(List.of(definition("sample.find", "XML", "<select>SELECT 1 <if test=\"id != null\">WHERE #{id} IS NOT NULL</if></select>", "SELECT 1 WHERE ? IS NOT NULL")));

        inputFixture.generation(Map.of("sample.find", Map.of("scenarios", List.of(Map.of("values", Map.of("id", value(1)))))));
        var expanded = run(); assertEquals(2, expanded.queries()); assertEquals(0, expanded.exitCode());
        assertFalse(report(expanded).toString().contains("DOMAIN_LIMIT"));
        var expandedInputs = new QueryManifestReader().read(expanded.directory().resolve("querys.json")).queries();
        assertTrue(expandedInputs.stream().anyMatch(query -> query.parameters().isEmpty()));
        assertTrue(expandedInputs.stream().anyMatch(query -> query.parameters().size() == 1));
    }

    @Test void singleQueryAndDmlInputsDoNotRequireCountTargets() throws Exception {
        definitions(List.of(definition("sample.one", "XML", "SELECT 1", "SELECT 1"), definition("sample.two", "XML", "SELECT 2", "SELECT 2")));

        var global = run(); assertEquals(2, global.queries()); assertEquals(0, global.exitCode());

        database();
        definitions(List.of(definition("sample.one", "GENERATED", "SELECT id FROM demo", "SELECT id FROM demo")));
        var query = run(); assertEquals(1, query.queries()); assertEquals(0, query.exitCode());
        assertFalse(report(query).containsKey("quotas"));
        definitions(List.of(definition("sample.delete", "GENERATED", "DELETE FROM demo WHERE id=#{key}", "DELETE FROM demo WHERE id=?")));
        inputFixture.generation(Map.of("sample.delete", Map.of("scenarios", List.of(Map.of("parameters", List.of(value(1)))))));
        var quota = run(); assertEquals(1, quota.dmlCases()); assertEquals(0, quota.exitCode());
        assertFalse(report(quota).containsKey("quotas"));
    }

    @Test void automaticQueriesAndDmlRetainRepresentativeSamples() throws Exception {
        database();
        definitions(List.of(definition("sample.find", "XML", "<select>SELECT id FROM demo WHERE id &gt;= #{key}</select>", "SELECT id FROM demo WHERE id >= ?")));
        var query = run(); assertTrue(query.queries() > 0); assertEquals(0, query.exitCode());
        assertFalse(report(query).toString().contains("QUERY_CANDIDATE_LIMIT"));

        var uncapped = run();
        assertEquals(Files.readString(uncapped.directory().resolve("querys.json")), Files.readString(query.directory().resolve("querys.json")));

        definitions(List.of(definition("sample.delete", "XML", "<delete>DELETE FROM demo WHERE id=#{key}</delete>", "DELETE FROM demo WHERE id=?")));
        var dml = run(); assertEquals(1, dml.dmlCases()); assertEquals(0, dml.exitCode());
        assertFalse(report(dml).toString().contains("DML_CANDIDATE_LIMIT"));
    }

    @Test void queryAndDmlSamplingPreservesCompleteValues() throws Exception {
        database();
        definitions(List.of(definition("sample.find", "XML", "<select>SELECT id FROM demo WHERE id=#{key}</select>", "SELECT id FROM demo WHERE id=?")));
        var reads = run(); assertEquals(1, reads.queries()); assertEquals(0, reads.exitCode());
        assertFalse(report(reads).toString().contains("READ_QUERY_LIMIT"));
        assertFalse(report(reads).toString().contains("EMPTY_SAMPLE"));
        assertFalse(report(reads).toString().contains("AUTO_SAMPLING_GAP"));

        definitions(List.of(definition("sample.find", "XML", "<select>SELECT id FROM demo WHERE name=#{term}</select>", "SELECT id FROM demo WHERE name=?")));
        var bytes = run(); assertEquals(1, bytes.queries()); assertEquals(0, bytes.exitCode());
        assertEquals(0, report(bytes).getIntValue("generationIssueCount"));
        assertFalse(report(bytes).toString().contains("SAMPLE_BYTES_LIMIT"));
        var queries = new QueryManifestReader().read(bytes.directory().resolve("querys.json")).queries();
        assertEquals("初始1", queries.get(0).parameters().get(0).value(), "代表样本仍使用完整真实值");

        definitions(List.of(definition("sample.delete", "XML", "<delete>DELETE FROM demo WHERE id=#{key}</delete>", "DELETE FROM demo WHERE id=?")));
        var dmlBytes = run(); assertEquals(1, dmlBytes.dmlCases()); assertEquals(0, dmlBytes.exitCode());
        assertFalse(report(dmlBytes).toString().contains("SAMPLE_BYTES_LIMIT"));

        var dmlReads = run(); assertEquals(1, dmlReads.dmlCases()); assertEquals(0, dmlReads.exitCode());
    }

    @Test void observedParameterFailureRemainsPartialWhileAllOtherScenariosAreRetained() throws Exception {
        definitions(List.of(definition("sample.find", "XML", "<select>SELECT #{id} AS id</select>", "SELECT ? AS id")));

        inputFixture.generation(Map.of("sample.find", Map.of("scenarios", List.of(
                Map.of("parameters", List.of(value(1), value(2))),
                Map.of("expand", false, "values", Map.of("id", value(3))),
                Map.of("expand", false, "values", Map.of("id", value(4)))))));
        var result = run(); assertEquals(2, result.queries()); assertEquals(2, result.exitCode());
        assertTrue(report(result).toString().contains("CANDIDATE_REJECTED"));
        assertFalse(report(result).toString().contains("ATTEMPT_LIMIT"));
        var inputs = new QueryManifestReader().read(result.directory().resolve("querys.json")).queries();
        assertTrue(inputs.stream().anyMatch(query -> Integer.valueOf(3).equals(query.parameters().get(0).value())));
        assertTrue(inputs.stream().anyMatch(query -> Integer.valueOf(4).equals(query.parameters().get(0).value())));
    }

    @Test void driverReportedQueryTimeoutAndSqlFailureRetainExecutableCases() throws Exception {
        Path password = temporary.resolve("password.txt"); Files.writeString(password, "fixture");

        definitions(List.of(definition("sample.constant", "XML", "SELECT 1", "SELECT 1")));
        for (boolean timeout : List.of(true, false)) {
            config.put("datasource", Map.of("driverClassName", FailureDriver.class.getName(),
                    "jdbcUrl", "jdbc:failure-fixture:" + timeout, "username", "sa", "passwordFile", password.toString()));
            var result = run();
            if (timeout) {
                complete(result, "QUERY_TIMEOUT_LIMIT");
                assertFalse(report(result).toString().contains("QUERY_OBSERVATION_GAP"));
            } else {
                assertEquals(0, result.exitCode());
                assertEquals(1, result.queries());
                assertTrue(report(result).toString().contains("QUERY_OBSERVATION_GAP"));
            }
        }
    }

    /** 只模拟驱动返回的异常类型，不以超时文字或 SQLState 猜测预算耗尽。 */
    public static class FailureDriver extends org.h2.Driver {
        static {
            try { DriverManager.registerDriver(new FailureDriver()); }
            catch (SQLException error) { throw new ExceptionInInitializerError(error); }
        }

        @Override public Connection connect(String url, Properties properties) {
            if (!url.startsWith("jdbc:failure-fixture:")) return null;
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, arguments) -> method.getName().equals("prepareStatement")
                            ? Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PreparedStatement.class},
                            (statement, operation, values) -> {
                                if (operation.getName().equals("executeQuery")) {
                                    if (url.endsWith("true")) throw new SQLTimeoutException("夹具超时");
                                    throw new SQLException("夹具 SQL 错误", "42000");
                                }
                                return null;
                            }) : method.getName().equals("isClosed") ? false : null);
        }
    }

    private void database() throws Exception {
        String url = "jdbc:h2:mem:" + temporary.getFileName() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE demo(id BIGINT PRIMARY KEY,name VARCHAR(40))");
            statement.execute("INSERT INTO demo VALUES(1,'初始1'),(2,'初始2'),(3,'初始3')");
        }
        Path password = temporary.resolve("password.txt"); Files.writeString(password, "fixture");
        config.put("datasource", Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", url, "username", "sa", "passwordFile", password.toString()));

    }

    private void definitions(List<Map<String, Object>> definitions) throws Exception {
        JsonSupport.write(Path.of(config.getString("input")).resolve("sql.json"), definitions);
    }
    private static Map<String, Object> definition(String id, String source, String template, String sql) {
        return Map.of("id", id, "sourceType", source, "template", template, "parameterizedSql", sql, "parameterMode", "SAMPLE");
    }
    private static Map<String, Object> value(int id) { return Map.of("jdbcType", "INTEGER", "value", id); }
    private ManifestGeneration.Result run() throws Exception {
        Path file = temporary.resolve("config.json"); JsonSupport.write(file, config);
        return new ManifestGeneration().run(inputFixture.apply(GeneratorConfig.read(file)));
    }
    private JSONObject report(ManifestGeneration.Result result) throws Exception {
        return JsonSupport.object(JSONObject.parseObject(new JSONObject(result.evidence()).toJSONString()), "覆盖");
    }
    private void complete(ManifestGeneration.Result result, String code) throws Exception {
        assertEquals(0, result.exitCode(), report(result).toString());
        assertEquals("COMPLETE", report(result).getString("status"));
        assertTrue(report(result).toString().contains(code));
    }
}
