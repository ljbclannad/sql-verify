package com.kairui.tools.sqlgenerate;

import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 为测试输入定义构造 generation 资料；配置始终由生产解析器严格读取，不过滤未知字段。 */
public final class InputFixture {
    private Map<String, ?> generation = Map.of();
    private List<?> resources;

    public void generation(Map<String, ?> entries) { generation = entries; }
    public void xmlResources(List<?> entries) { resources = entries; }

    public GeneratorConfig apply(GeneratorConfig config) throws Exception {
        if (generation.isEmpty() && resources == null) return config;
        Path input = config.input();
        Path sql = Files.isDirectory(input) ? input.resolve("sql.json") : input;
        var definitions = JsonSupport.array(JsonSupport.read(sql), "定义");
        for (Object raw : definitions) {
            JSONObject definition = (JSONObject) raw;
            JSONObject metadata = generation.containsKey(definition.getString("id"))
                    ? new JSONObject(JsonSupport.object(generation.get(definition.getString("id")), "生成资料")) : new JSONObject();
            if (resources != null) metadata.put("xmlResources", resources);
            definition.put("generation", metadata);
        }
        JsonSupport.write(sql, definitions);
        return config;
    }
}
