package com.kairui.tools.sqlquery;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ParameterFallbackTest {
    @TempDir Path directory;

    private Map<String, Object> fallback() {
        return new LinkedHashMap<>(Map.of("mode", "PREDICATE_FALSE", "originalSql", "SELECT 1 WHERE id=?",
                "reason", "无法恢复条件参数", "replacements", List.of(Map.of("originalExpression", "id=?",
                        "replacement", "1=0", "parameterIndexes", List.of(1)))));
    }

    private QueryManifest read(Object fallback) throws Exception {
        Map<String, Object> query = new LinkedHashMap<>(Map.of("id", "fallback", "sql", "SELECT 1 WHERE 1=0"));
        query.put("parameterFallback", fallback);
        Path file = directory.resolve("queries.json");
        Files.writeString(file, JSON.toJSONString(Map.of("queries", List.of(query, Map.of("id", "normal", "sql", "SELECT 1"))), JSONWriter.Feature.WriteMapNullValue));
        return new QueryManifestReader().read(file);
    }

    @Test void preservesTypedMetadataAndSupportsExistingQueries() throws Exception {
        QueryManifest manifest = read(fallback());
        assertTrue(manifest.issues().isEmpty());
        assertEquals(fallback(), manifest.queries().get(0).parameterFallback().toReport());
        assertNull(manifest.queries().get(1).parameterFallback());
        assertNull(new QueryCase("old", "SELECT 1", List.of()).parameterFallback());
    }

    @Test void invalidMetadataIsIsolatedAndNeverSilentlyLosesItsScope() throws Exception {
        List<Object> invalids = new ArrayList<>();
        invalids.add(null);
        invalids.add(Map.of());
        for (var entry : Map.of("mode", "UNKNOWN", "originalSql", " ", "reason", " ",
                "replacements", List.of(), "unknown", true).entrySet()) {
            Map<String, Object> invalid = fallback();
            invalid.put(entry.getKey(), entry.getValue());
            invalids.add(invalid);
        }
        for (Object indexes : List.of(List.of(0), List.of(-1), List.of(1, 1), List.of(1.0), List.of("1"), List.of(), "1")) {
            Map<String, Object> invalid = fallback();
            invalid.put("replacements", List.of(Map.of("originalExpression", "id=?", "replacement", "1=0", "parameterIndexes", indexes)));
            invalids.add(invalid);
        }
        Map<String, Object> unsafe = fallback();
        unsafe.put("replacements", List.of(Map.of("originalExpression", "id=?", "replacement", "1=1", "parameterIndexes", List.of(1))));
        invalids.add(unsafe);
        for (Object invalid : invalids) {
            QueryManifest manifest = read(invalid);
            assertEquals(1, manifest.issues().size(), String.valueOf(invalid));
            assertEquals("normal", manifest.queries().get(0).id());
        }
    }
}
