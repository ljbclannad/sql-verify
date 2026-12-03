package com.kairui.tools.sqlgenerate.config;

import com.kairui.tools.sqlgenerate.support.JsonSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

/** 三字段公开接口及旧配置拒绝策略的回归。 */
class QueryCoverageConfigTest {
    @TempDir Path temporary;
    @Test void onlyCoreFieldsArePublic() throws Exception {
        Path file = temporary.resolve("config.json");
        JsonSupport.write(file, Map.of("input", "sql.json", "output", "out"));
        var config = GeneratorConfig.read(file);
        assertEquals(temporary.resolve("sql.json"), config.input());
        assertNull(config.datasource());
        assertEquals(List.of("input", "output", "datasource"), Arrays.stream(GeneratorConfig.class.getRecordComponents()).map(c -> c.getName()).toList());
    }
    @Test void everyRemovedOptionIsRejectedClearly() throws Exception {
        for (String key : List.of("simpleCaseCounts", "maxCandidateAttempts", "maxGeneratedCases", "sampleRows",
                "maxSampleBytes", "maxReadQueries", "queryTimeoutSeconds", "maxXmlScenariosPerStatement",
                "pageSampleSize", "statements", "xmlResources", "excludedTables", "allowedTables")) {
            Map<String,Object> source = new LinkedHashMap<>(Map.of("input", "sql.json", "output", "out"));
            source.put(key, 1);
            Path file = temporary.resolve("config.json"); JsonSupport.write(file, source);
            var error = assertThrows(IllegalArgumentException.class, () -> GeneratorConfig.read(file));
            assertTrue(error.getMessage().contains(key), error.getMessage());
        }
    }
}
