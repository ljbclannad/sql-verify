package com.kairui.tools.sqlgenerate.generation;

import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlquery.QueryManifestReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.JDBCType;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProjectionFallbackGenerationTest {
    @TempDir Path temporary;

    @Test void bindsProjectionTimestampFromRealRowBeforeReplacingUnsupportedBitwisePredicate() throws Exception {
        String url = "jdbc:h2:mem:" + temporary.getFileName() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE work_item(id BIGINT PRIMARY KEY, kind INTEGER, flags INTEGER, recorded TIMESTAMP, active INTEGER)");
            statement.execute("INSERT INTO work_item VALUES(1,2,3,TIMESTAMP '2025-01-01 12:00:00',1)");
        }
        String sql = "SELECT kind,SUM(CASE WHEN ? > recorded THEN 1 ELSE 0 END) total FROM work_item WHERE active=1 AND flags & ? > 0 GROUP BY kind";
        Path input = temporary.resolve("input.json");
        JsonSupport.write(input, List.of(Map.of("id", "example.WorkMapper.summary", "sourceType", "PROVIDER", "parameterizedSql", sql)));
        Path password = temporary.resolve("password.txt"); Files.writeString(password, "fixture");
        JSONObject config = new JSONObject();
        config.put("input", input.toString()); config.put("output", temporary.resolve("output").toString());
        config.put("datasource", Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", url, "username", "sa", "passwordFile", password.toString()));
        Path configuration = temporary.resolve("config.json"); JsonSupport.write(configuration, config);
        var result = new ManifestGeneration().run(GeneratorConfig.read(configuration));
        var manifest = new QueryManifestReader().read(result.directory().resolve("querys.json"));
        assertTrue(manifest.issues().isEmpty(), manifest.issues().toString());
        assertEquals(1, manifest.queries().size());
        var query = manifest.queries().get(0);
        assertEquals(JDBCType.TIMESTAMP, query.parameters().get(0).jdbcType());
        assertEquals("2025-01-01T12:00", query.parameters().get(0).value().toString());
        assertTrue(query.parameterFallback().reason().contains("PROJECTION_RELATIONAL_SAMPLE"));
        assertEquals(List.of(2), query.parameterFallback().replacements().get(0).parameterIndexes());
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var statement = connection.prepareStatement(query.sql())) {
            statement.setObject(1, query.parameters().get(0).value(), JDBCType.TIMESTAMP);
            try (var rows = statement.executeQuery()) { assertFalse(rows.next()); }
        }
    }
}
