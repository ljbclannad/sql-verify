package com.kairui.tools.sqlgenerate.config;

import com.kairui.tools.sqlgenerate.input.XmlResources;
import com.kairui.tools.sqlgenerate.input.ExtractionCatalog;
import java.nio.file.Files;
import com.kairui.tools.sqlgenerate.parameter.ParameterCodec;
import com.kairui.tools.sqlgenerate.sql.SqlShape;
import com.kairui.tools.sqlgenerate.support.JsonSupport;

import com.alibaba.fastjson2.JSONObject;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.JDBCType;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 生成器仅接收输入、输出和只读数据源；参数资料属于输入定义。 */
public record GeneratorConfig(Path input, Path output, DataSource datasource) {
    public record DataSource(String driver, String url, String username, String passwordEnv, Path passwordFile) { }
    public record Profile(Map<String, String> bindings,
                          List<JSONObject> scenarios, JSONObject writeValues, Map<String, JDBCType> parameterTypes) { }

    /** 在连接前严格校验三项公开配置，旧预算及场景配置不再接受。 */
    public static GeneratorConfig read(Path file) throws IOException {
        JSONObject root = JsonSupport.object(JsonSupport.read(file), "配置");
        JsonSupport.keys(root, Set.of("input", "output", "datasource"), "生成器配置（仅支持 input、output、datasource）");
        Path base = file.toAbsolutePath().getParent();
        DataSource datasource = null;
        if (root.containsKey("datasource")) {
            JSONObject ds = JsonSupport.object(root.get("datasource"), "datasource");
            JsonSupport.keys(ds, Set.of("driverClassName", "jdbcUrl", "username", "passwordEnv", "passwordFile"), "datasource");
            String url = JsonSupport.text(ds, "jdbcUrl");
            if (url.matches("(?is).*(?:password|user|username)\\s*=.*")) throw new IllegalArgumentException("JDBC URL 不允许携带凭据");
            if (ds.containsKey("passwordEnv") == ds.containsKey("passwordFile")) {
                throw new IllegalArgumentException("passwordEnv 和 passwordFile 必须且只能填写一个");
            }
            datasource = new DataSource(JsonSupport.text(ds, "driverClassName"), url,
                    JsonSupport.text(ds, "username"), ds.containsKey("passwordEnv") ? JsonSupport.text(ds, "passwordEnv") : null,
                    ds.containsKey("passwordFile") ? JsonSupport.path(base, ds, "passwordFile") : null);
        }
        return new GeneratorConfig(JsonSupport.path(base, root, "input"), JsonSupport.path(base, root, "output"), datasource);
    }

    /** 每条输入独立携带参数资料；固定参数按原 SQL 的占位顺序读取，不跨变体猜测。 */
    public Profile profile(ExtractionCatalog.Definition definition) {
        JSONObject entry = definition.original().containsKey("generation")
                ? JsonSupport.object(definition.original().get("generation"), "generation") : new JSONObject();
        if (definition.original().containsKey("parameters") && !entry.containsKey("scenarios")) {
            Object parameters = definition.original().get("parameters");
            JsonSupport.array(parameters, "parameters");
            entry = new JSONObject(entry);
            entry.put("scenarios", List.of(Map.of("parameters", parameters)));
        }
        return readProfile(entry);
    }

    public XmlResources xmlResources(ExtractionCatalog.Definition definition) throws IOException {
        JSONObject entry = definition.original().containsKey("generation")
                ? JsonSupport.object(definition.original().get("generation"), "generation") : new JSONObject();
        return XmlResources.read(entry, Files.isDirectory(input) ? input : input.getParent());
    }

    /** 解析单条语句的类型、列绑定、场景和写入值，在生成前完成校验。 */
    private static Profile readProfile(JSONObject entry) {
        JsonSupport.keys(entry, Set.of("bindings", "scenarios", "writeValues", "parameterTypes", "xmlResources"), "generation");
        Map<String, JDBCType> types = new LinkedHashMap<>();
        if (entry.containsKey("parameterTypes")) {
            JSONObject map = JsonSupport.object(entry.get("parameterTypes"), "parameterTypes");
            for (String path : map.keySet()) types.put(path, ParameterCodec.type(JsonSupport.text(map, path)));
        }
        Map<String, String> bindings = new LinkedHashMap<>();
        if (entry.containsKey("bindings")) {
            JSONObject map = JsonSupport.object(entry.get("bindings"), "bindings");
            for (String path : map.keySet()) bindings.put(path, JsonSupport.text(map, path));
        }
        List<JSONObject> scenarios = readScenarios(entry);
        JSONObject writes = entry.containsKey("writeValues")
                ? JsonSupport.object(entry.get("writeValues"), "writeValues") : new JSONObject();
        if (ParameterCodec.values(writes).values().stream().anyMatch(value -> value instanceof List<?>)) {
            throw new IllegalArgumentException("writeValues 只接受标量类型化值");
        }
        return new Profile(Map.copyOf(bindings), scenarios, writes, Map.copyOf(types));
    }

    /** 保留场景顺序，校验名称唯一、参数形式互斥及类型化值；不展开或执行场景。 */
    private static List<JSONObject> readScenarios(JSONObject entry) {
        List<JSONObject> scenarios = entry.containsKey("scenarios")
                ? JsonSupport.array(entry.get("scenarios"), "scenarios").stream()
                .map(item -> JsonSupport.object(item, "场景")).toList() : List.of();
        Set<String> scenarioNames = new HashSet<>();
        for (JSONObject scenario : scenarios) {
            JsonSupport.keys(scenario, Set.of("name", "expand", "values", "parameters", "expectedAffectedRows"), "场景");
            if (scenario.containsKey("name") && !scenarioNames.add(JsonSupport.text(scenario, "name"))) throw new IllegalArgumentException("同定义场景 name 重复");
            JsonSupport.bool(scenario, "expand", true);
            if (scenario.containsKey("expand") && scenario.containsKey("parameters")) throw new IllegalArgumentException("固定 parameters 场景不接受 expand");
            if (scenario.containsKey("values") == scenario.containsKey("parameters")) {
                throw new IllegalArgumentException("场景必须且只能填写 values 或 parameters");
            }
            if (scenario.containsKey("values")) ParameterCodec.values(JsonSupport.object(scenario.get("values"), "values"));
            if (scenario.containsKey("parameters")) ParameterCodec.parameters(scenario.get("parameters"));
            JsonSupport.integer(scenario, "expectedAffectedRows", 1, 0, Integer.MAX_VALUE);
        }
        return scenarios;
    }

    public static String tableKey(String catalog, String schema, String table) {
        return catalog + "\u001f" + schema + "\u001f" + table;
    }

}
