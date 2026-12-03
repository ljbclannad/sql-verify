package com.kairui.tools.sqlverify.config;

import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerificationConfigTest {
    @TempDir Path directory;

    private Map<String, Object> source(String variable) {
        return new LinkedHashMap<>(Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", "jdbc:h2:mem:test",
                "username", "sa", "passwordEnv", variable));
    }

    private Map<String, Object> config() throws Exception {
        Files.writeString(directory.resolve("queries.json"), "{\"queries\":[]}");
        return new LinkedHashMap<>(Map.of("queries", "queries.json", "output", "output",
                "datasources", Map.of("source", source("SOURCE_SECRET"), "target", source("TARGET_SECRET"))));
    }

    private VerificationConfig read(Map<String, Object> json, Map<String, String> env) throws Exception {
        Path path = directory.resolve("verification.json");
        Files.writeString(path, JSON.toJSONString(json));
        return VerificationConfig.read(path, env);
    }

    @Test void defaultsAndRelativePathsAreIndependentOfWorkingDirectory() throws Exception {
        VerificationConfig config = read(config(), Map.of("SOURCE_SECRET", "source-secret", "TARGET_SECRET", "target-secret"));
        assertEquals(directory.resolve("queries.json"), config.queries());
        assertEquals(directory.resolve("output"), config.output());
        assertEquals(30, config.rows());
        assertEquals(30, config.queryTimeoutSeconds());
        assertEquals(16, config.concurrency());
        assertEquals(5L * 1024 * 1024, config.maxResultBytes());
        assertFalse(config.toString().contains("source-secret"));
    }

    @Test void rejectsAllRemovedOptionsInsteadOfSilentlyChangingCoverage() throws Exception {
        Map<String, String> environment = Map.of("SOURCE_SECRET", "source-secret", "TARGET_SECRET", "target-secret");
        Map<String, Object> removed = new LinkedHashMap<>();
        removed.put("rows", 30);
        removed.put("queryTimeoutSeconds", 30);
        removed.put("maxResultBytes", 1024);
        removed.put("queryIds", List.of());
        removed.put("concurrency", 2);
        removed.put("caseIds", List.of());
        removed.put("allowedTables", List.of("orders"));
        removed.put("comparison", Map.of());
        removed.put("datasource", source("SOURCE_SECRET"));
        for (Map.Entry<String, Object> field : removed.entrySet()) {
            Map<String, Object> json = config();
            json.put(field.getKey(), field.getValue());
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> read(json, environment), field.getKey());
            assertTrue(error.getMessage().contains("未知字段"), field.getKey());
        }
    }

    @Test void requiresBothDatasourcesAndNeverFallsBackToSingleDatabase() throws Exception {
        Map<String, String> environment = Map.of("SOURCE_SECRET", "source-secret", "TARGET_SECRET", "target-secret");
        for (String side : List.of("source", "target")) {
            Map<String, Object> json = config();
            json.put("datasources", Map.of(side, source("SOURCE_SECRET")));
            assertThrows(IllegalArgumentException.class, () -> read(json, environment));
        }
        VerificationConfig config = read(config(), environment);
        assertFalse(config.singleMode());
        assertEquals("source", config.source().name());
        assertEquals("target", config.target().name());
    }

    @Test void rejectsUnknownFieldsAndMissingCredentials() throws Exception {
        Map<String, Object> config = config();
        config.put("password", "secret-must-not-be-printed");
        assertThrows(IllegalArgumentException.class, () -> read(config, Map.of()));
        config.remove("password");
        assertThrows(IllegalArgumentException.class, () -> read(config, Map.of()));
    }

    @Test void readsLocalPasswordFilesAndRejectsMixedCredentialSources() throws Exception {
        Map<String, Object> config = config();
        Map<String, Object> source = source("SOURCE_SECRET");
        source.remove("passwordEnv");
        source.put("passwordFile", "source-password.txt");
        Files.writeString(directory.resolve("source-password.txt"), "source-secret  \t\r\n");
        config.put("datasources", Map.of("source", source, "target", source("TARGET_SECRET")));
        assertEquals("source-secret  \t", read(config, Map.of("TARGET_SECRET", "target-secret")).source().password());
        source.put("passwordEnv", "SOURCE_SECRET");
        assertThrows(IllegalArgumentException.class, () -> read(config, Map.of("TARGET_SECRET", "target-secret")));
    }

    @Test void rejectsUrlCredentialsAndInvalidQuerySelection() throws Exception {
        Map<String, Object> config = config();
        Map<String, Object> source = source("SOURCE_SECRET");
        source.put("jdbcUrl", "jdbc:mysql://localhost/test?password=secret");
        config.put("datasources", Map.of("source", source, "target", source("TARGET_SECRET")));
        assertThrows(IllegalArgumentException.class, () -> read(config, Map.of()));
        Map<String, Object> duplicate = config();
        duplicate.put("queryIds", List.of("one", "one"));
        assertThrows(IllegalArgumentException.class, () -> read(duplicate, Map.of()));
    }

    @Test void acceptsDmlModeAndRejectsMixedOrUncontrolledConfiguration() throws Exception {
        Map<String, String> environment = Map.of("SOURCE_SECRET", "source-secret", "TARGET_SECRET", "target-secret");
        Map<String, Object> json = config();
        json.remove("queries");
        json.put("dmlCases", "queries.json");
        VerificationConfig dml = read(json, environment);
        assertEquals(directory.resolve("queries.json"), dml.dmlCases());
        assertEquals(null, dml.queries());
        assertTrue(dml.dmlMode());
        assertEquals(1, dml.concurrency());
        for (Map.Entry<String, Object> invalid : Map.<String, Object>of("queries", "queries.json",
                "concurrency", 2, "allowedTables", List.of(), "queryIds", List.of(),
                "comparison", Map.of()).entrySet()) {
            Map<String, Object> copy = new LinkedHashMap<>(json);
            copy.put(invalid.getKey(), invalid.getValue());
            assertThrows(IllegalArgumentException.class, () -> read(copy, environment));
        }
    }

}
