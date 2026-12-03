package com.kairui.tools.sqlgenerate.generation;

import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.input.ExtractionCatalog;
import com.kairui.tools.sqlgenerate.parameter.ParameterCodec;
import com.kairui.tools.sqlgenerate.sampling.AutomaticDmlSamples;
import com.kairui.tools.sqlgenerate.sampling.AutomaticQuerySamples;
import com.kairui.tools.sqlgenerate.sampling.DmlGenerator;
import com.kairui.tools.sqlgenerate.sampling.ExpandedSqlSamples;
import com.kairui.tools.sqlgenerate.sampling.JdbcSamples;
import com.kairui.tools.sqlgenerate.sampling.RepresentativeSamples;
import com.kairui.tools.sqlgenerate.sampling.ProjectionParameters;
import com.kairui.tools.sqlgenerate.sql.SqlShape;
import com.kairui.tools.sqlgenerate.sql.InvalidQueryStructure;
import com.kairui.tools.sqlgenerate.sql.FalsePredicateFallback;
import com.kairui.tools.sqlgenerate.support.SamplingIssue;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlgenerate.template.TemplateEngine;
import com.kairui.tools.sqlgenerate.template.XmlCoverage;
import com.kairui.tools.sqlgenerate.template.XmlEvaluation;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import com.kairui.tools.sqlquery.DmlCase;
import com.kairui.tools.sqlquery.DmlManifestReader;
import com.kairui.tools.sqlquery.QueryManifestReader;
import com.kairui.tools.sqlquery.QueryParameter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.JDBCType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.TreeMap;
import java.util.Objects;

/** 按固定输入生成候选，统一去重，再写出并契约回读；不承担双库验证。 */
public final class ManifestGeneration {
    public record Result(Path directory, int queries, int dmlCases, int exitCode, Map<String, Object> evidence) { }
    private record Candidate(String key, String id, String operation, String table, String structure, String originalStructure,
                             boolean comprehensive,
                             Map<String, Object> entry, List<Map<String, Object>> sources) { }


    /** 单条定义向整轮汇总写入的候选与证据；集合由本轮运行持有，按原处理顺序更新。 */
    private record GenerationOutput(Map<String, Candidate> sharedCandidates,
                                    List<Map<String, Object>> diagnostics,
                                    Map<String, Integer> xmlCounts,
                                    Map<String, XmlCoverage> xmlCoverage,
                                    Map<String, Object> autoSampling,
                                    Map<String, Object> statementSelections,
                                    List<Map<String, Object>> skippedQueries,
                                    List<Map<String, Object>> invalidQueries) { }

    /** 按输入、生成、输出三个阶段执行；有缺口返回 2，运行或交付失败抛出异常。 */
    public Result run(GeneratorConfig config) throws Exception {
        GenerationRun input;
        GeneratedSelection generated;
        try {
            input = new GenerationRun(config);
            generated = input.generate();
        } catch (Exception failure) {
            // 输入读取、事务建立或关闭失败也形成独立失败轮次，不能只留控制台消息。
            Files.createDirectories(config.output());
            Path output = Files.createTempDirectory(config.output(), "run-");
            Map<String, Object> error = Map.of("status", "FAILED", "queryCount", 0, "dmlCaseCount", 0,
                    "errors", List.of(Map.of("code", "GENERATION_FAILED", "message", safeMessage(failure))));
            JsonSupport.write(output.resolve("querys.json"), Map.of("queries", List.of()));
            JsonSupport.write(output.resolve("dml-case.json"), Map.of("cases", List.of()));
            JsonSupport.write(output.resolve("error.json"), error);
            return new Result(output, 0, 0, 1, error);
        }
        return input.writeOutput(generated);
    }

    /** 第二阶段的结果：最终入选用例及本轮只读采样证据，不持有数据库连接。 */
    private record GeneratedSelection(List<Candidate> selected, Map<String, Object> sampling) { }

    /** 单轮输入和累积证据，仅在本次 run 内共享，不跨轮次保存状态。 */
    private static final class GenerationRun {
        private final GeneratorConfig config;
        private final ExtractionCatalog.Catalog catalog;
        private final List<Map<String, Object>> diagnostics;
        private final List<ExtractionCatalog.Definition> definitions;
        private final Map<String, Candidate> candidates;
        private final Map<String, Integer> xmlCounts;
        private final Map<String, XmlCoverage> xmlCoverage;
        private final Map<String, Object> autoSampling;
        private final Map<String, Object> statementSelections;
        private final List<Map<String, Object>> skippedQueries;
        private final List<Map<String, Object>> invalidQueries;
        private final GenerationOutput generationOutput;

        /** 输入阶段：校验输入、读取定义，并初始化后续生成和报告使用的集合。 */
        private GenerationRun(GeneratorConfig config) throws IOException {
            this.config = config;
            if (config.output().startsWith(config.input())) throw new IllegalArgumentException("输出目录不能位于提取输入目录中");
            // 全部输入定义及 sql.json 指纹：用于选择定义，并生成输入数量、指纹和每条定义去向的报告。
            this.catalog = ExtractionCatalog.read(config.input());
            this.diagnostics = new ArrayList<>();
            // 完整输入定义；后续逐条交给 DefinitionGeneration 生成候选。
            this.definitions = ExtractionCatalog.allDefinitions(catalog, diagnostics);
            // 全局候选池，键为包含 SQL 结构、参数及回查信息的摘要；合并重复来源，再由 select 挑选最终用例。
            this.candidates = new LinkedHashMap<>();
            // XML 定义 ID → 定义内选中的场景数；初始为 0，选择后更新，保留于本轮内存证据。
            this.xmlCounts = new LinkedHashMap<>();
            // XML 定义 ID → 条件覆盖跟踪器；求值时记录标签事件，最终结合入选来源生成本轮条件证据。
            this.xmlCoverage = new LinkedHashMap<>();
            // 定义 ID → 自动采样证据，如取样范围、样本数及参数来源；保留于本轮内存证据 解释取值依据。
            this.autoSampling = new LinkedHashMap<>();
            // 定义 ID → XML/复杂定义的场景选择报告，含入选原因、尝试次数和缺口；保留于本轮内存证据。
            this.statementSelections = new LinkedHashMap<>();
            // 源侧取样为空且参数未恢复的定义；保留证据，同时通过 generationIssues 交付未生成原因。
            this.skippedQueries = new ArrayList<>();
            // 明确无效的 SQL 结构及来源，如空 IN、悬空 AND；汇总至 error.json，不交给数据库执行。
            this.invalidQueries = new ArrayList<>();
            this.generationOutput = new GenerationOutput(candidates, diagnostics, xmlCounts, xmlCoverage,
                    autoSampling, statementSelections, skippedQueries, invalidQueries);
        }

        /** 操作阶段：在同一只读事务中生成候选并选择用例，关闭失败时不进入输出阶段。 */
        private GeneratedSelection generate() throws Exception {
            List<Candidate> selected;
            Map<String, Object> sampling;
            // 本轮共用只读连接和完整样本缓存；查询与 DML 均不设累计读取或体积预算。
            // 采样只准备参数和证据，不执行生成的 DML；关闭时回滚，关闭成功后才交付清单。
            try (JdbcSamples samples = new JdbcSamples(config)) {
                // 按需连接：采样源不可用时仍交付已有固定参数，缺参数定义单独记录原因。
                int processed = 0;
                for (var definition : definitions) {
                    if (definition.sourceType().equals("XML")) xmlCounts.put(definition.id(), 0);
                    // 单条定义依次完成：准备显式/采样场景 → 绑定候选 → 源侧探测 → 保留查询或选择 DML。
                    if (!definition.original().containsKey("inputError")) {
                        GeneratorConfig effective = config;
                        boolean variantsOnly = StrUtil.isBlank(definition.parameterizedSql()) && StrUtil.isBlank(definition.template())
                                && definition.original().get("variants") instanceof List<?> variants && !variants.isEmpty();
                        if (!variantsOnly) {
                            try {
                                new DefinitionGeneration(definition, config.profile(definition), effective, samples, generationOutput).generate();
                            } catch (IllegalArgumentException invalidProfile) {
                                ExtractionCatalog.diagnostic(diagnostics, definition, "INPUT_GAP", safeMessage(invalidProfile));
                                Map<String, Object> diagnostic = diagnostics.get(diagnostics.size() - 1);
                                diagnostic.put("location", "TOP_LEVEL");
                                diagnostic.put("querySql", definition.parameterizedSql());
                            }
                        }
                        generateExplicitVariants(definition, samples);
                        // 原模板或显式场景未生成的提取结构逐个补齐，不能因同定义已有首例而漏掉变体。
                        generateMissingStructures(definition, effective, samples);
                        generateFalsePredicates(definition, samples);
                    }
                    if (++processed % 100 == 0 || processed == definitions.size()) {
                        System.out.println("生成进度：已处理 " + processed + "/" + definitions.size()
                                + " 个定义，累计候选 " + candidates.size() + " 条，诊断 " + diagnostics.size() + " 条");
                    }
                }
                // 查询与 DML 候选全部保留；采样行数不等于交付用例数。
                selected = candidates.values().stream().sorted(Comparator.comparingInt((Candidate candidate) -> candidate.operation.equals("SELECT") ? ScenarioSelection.sourceRank(candidate.sources) : 1).reversed().thenComparing(Candidate::id)).toList();
                // 结构补齐后重新汇总查询定义，避免最后一个变体覆盖整条定义的统计。
                for (var definition : definitions) {
                    if (!queryDefinition(definition)) continue;
                    List<Candidate> exported = selected.stream().filter(candidate -> candidate.operation.equals("SELECT")
                            && candidate.sources.stream().anyMatch(source -> diagnosticApplies(definition.reference(), source))).toList();
                    if (definition.sourceType().equals("XML")) xmlCounts.put(definition.id(), exported.size());
                    Map<String, Object> selection = new LinkedHashMap<>();
                    if (statementSelections.get(definition.id()) instanceof Map<?, ?> previous) {
                        previous.forEach((key, value) -> selection.put(String.valueOf(key), value));
                    }
                    selection.putAll(ScenarioSelection.selectAll(exported.stream()
                            .map(candidate -> new ScenarioSelection.Option(candidate.id, candidate.structure, candidate.sources)).toList()).report());
                    statementSelections.put(definition.id(), selection);
                }
                // 最终源侧探测也可能产生缺口；定义报告应包含选择之后新增的诊断。
                for (var statement : statementSelections.entrySet()) {
                    @SuppressWarnings("unchecked") Map<String, Object> selection = (Map<String, Object>) statement.getValue();
                    selection.put("gaps", diagnostics.stream().filter(d -> diagnosticApplies(Map.of("id", statement.getKey()), d)
                            && !normalExclusion(String.valueOf(d.get("code")))).map(LinkedHashMap::new).toList());
                }
                sampling = samples.evidence();
            }
            return new GeneratedSelection(selected, sampling);
        }

        /** 变体自带参数时逐项生成，即使其 SQL 结构与顶层或其他变体相同也不省略。 */
        private void generateExplicitVariants(ExtractionCatalog.Definition definition, JdbcSamples samples) {
            if (!(definition.original().get("variants") instanceof List<?> variants)) return;
            for (int i = 0; i < variants.size(); i++) {
                if (!(variants.get(i) instanceof Map<?, ?> variant) || !(variant.get("parameterizedSql") instanceof String sql)
                        || StrUtil.isBlank(sql) || !variant.containsKey("parameters") && !variant.containsKey("generation")) continue;
                JSONObject original = new JSONObject(definition.original());
                original.remove("variants"); original.remove("parameters"); original.remove("generation");
                original.remove("parameterPaths");
                if (variant.containsKey("parameterPaths")) original.put("parameterPaths", variant.get("parameterPaths"));
                for (String field : List.of("parameters", "generation")) if (variant.containsKey(field)) original.put(field, variant.get(field));
                original.put("coverageSql", sql);
                original.put("variantLocation", "VARIANT_" + (i + 1));
                var fixed = new ExtractionCatalog.Definition(definition.id(), definition.sourceType(), definition.source(),
                        definition.databaseId(), null, sql, definition.status(), original);
                int before = diagnostics.size();
                try {
                    if (queryDefinition(definition) && !SqlShape.analyze(sql).operation().equals("SELECT")) {
                        throw new IllegalArgumentException("查询定义中的提取变体不是 SELECT，未执行写入");
                    }
                    new DefinitionGeneration(fixed, config.profile(fixed), config, samples, generationOutput).generate();
                } catch (IllegalArgumentException failure) {
                    ExtractionCatalog.diagnostic(diagnostics, fixed, "INPUT_GAP", safeMessage(failure));
                }
                for (int j = before; j < diagnostics.size(); j++) {
                    Map<String, Object> diagnostic = new LinkedHashMap<>(diagnostics.get(j));
                    diagnostic.put("querySql", sql);
                    diagnostic.put("location", "VARIANT_" + (i + 1));
                    diagnostics.set(j, diagnostic);
                }
            }
        }

        /** 对照有限的提取清单逐 SQL 补齐；固定参数只绑定原顶层 SQL，不跨变体猜测复用。 */
        private void generateMissingStructures(ExtractionCatalog.Definition definition, GeneratorConfig effective,
                                               JdbcSamples samples) {
            for (String sql : extractedQueries(definition).keySet()) {
                // DML 顶层已按显式场景或自动策略尝试，不用另一组自动参数覆盖失败的显式输入。
                if (!queryDefinition(definition) && Objects.equals(sql, definition.parameterizedSql())) continue;
                if (hasQuery(candidates.values(), definition, sql)) continue;
                try {
                    if (queryDefinition(definition) && !SqlShape.analyze(sql).operation().equals("SELECT")) {
                        ExtractionCatalog.diagnostic(diagnostics, definition, "QUERY_OPERATION_MISMATCH", "查询定义中的提取变体不是 SELECT，未执行写入");
                        continue;
                    }
                } catch (IllegalArgumentException error) {
                    ExtractionCatalog.diagnostic(diagnostics, definition, "INVALID_SQL_STRUCTURE", safeMessage(error));
                    continue;
                }
                JSONObject original = new JSONObject(definition.original());
                original.remove("variants");
                original.remove("generation");
                original.remove("parameters");
                original.remove("parameterPaths");
                try {
                    original.put("parameterPaths", ProjectionParameters.paths(definition, sql));
                } catch (IllegalArgumentException invalidPaths) {
                    ExtractionCatalog.diagnostic(diagnostics, definition, "INPUT_GAP", safeMessage(invalidPaths));
                    diagnostics.get(diagnostics.size() - 1).put("querySql", sql);
                    continue;
                }
                if (definition.original().get("variants") instanceof List<?> variants) {
                    for (Object raw : variants) if (raw instanceof Map<?, ?> variant && Objects.equals(sql, variant.get("parameterizedSql"))) {
                        for (String field : List.of("parameters", "generation")) if (variant.containsKey(field)) original.put(field, variant.get(field));
                        break;
                    }
                }
                original.put("coverageSql", sql);
                var fixed = new ExtractionCatalog.Definition(definition.id(), definition.sourceType(), definition.source(),
                        definition.databaseId(), null, sql, definition.status(), original);
                int before = diagnostics.size();
                try {
                    new DefinitionGeneration(fixed, config.profile(fixed), effective, samples, generationOutput).generate();
                } catch (IllegalArgumentException invalidProfile) {
                    ExtractionCatalog.diagnostic(diagnostics, fixed, "INPUT_GAP", safeMessage(invalidProfile));
                }
                for (int i = before; i < diagnostics.size(); i++) {
                    Map<String, Object> diagnostic = new LinkedHashMap<>(diagnostics.get(i));
                    diagnostic.putIfAbsent("querySql", sql);
                    diagnostics.set(i, diagnostic);
                }
            }
        }

        /** 正常绑定未覆盖的查询结构，以条件置假继续验证；原 SQL 身份与替换证据随清单保留。 */
        private void generateFalsePredicates(ExtractionCatalog.Definition definition, JdbcSamples samples) {
            if (!queryDefinition(definition)) return;
            for (String sql : extractedQueries(definition).keySet()) {
                if (hasQuery(candidates.values(), definition, sql)) continue;
                try {
                    if (SqlShape.countParameters(sql) == 0) continue;
                    FalsePredicateFallback.Result fallback;
                    ProjectionParameters.Result binding = new ProjectionParameters.Result(Map.of(), "");
                    try {
                        fallback = FalsePredicateFallback.rewrite(sql);
                    } catch (IllegalArgumentException unbound) {
                        // 普通条件置假仍有问号时，再恢复 SELECT 参数；解析错误保持原有失败边界。
                        if (!unbound.getMessage().contains("非条件位置")) throw unbound;
                        try {
                            binding = ProjectionParameters.resolve(sql, ProjectionParameters.paths(definition, sql), samples);
                            fallback = FalsePredicateFallback.rewrite(sql, binding.parameters().keySet());
                        } catch (Exception unresolved) {
                            throw new IllegalArgumentException(unbound.getMessage() + "；" + safeMessage(unresolved));
                        }
                    }
                    SqlShape.Shape shape = SqlShape.analyze(fallback.sql());
                    String key = JsonSupport.hash("PREDICATE_FALSE\n" + JSON.toJSONString(definition.reference()) + "\n" + sql);
                    String id = "select.fallback." + key;
                    Map<String, Object> entry = new LinkedHashMap<>();
                    List<QueryParameter> parameters = new ArrayList<>();
                    for (int index : fallback.parameterIndexes()) parameters.add(binding.parameters().get(index));
                    entry.put("id", id); entry.put("sql", fallback.sql());
                    entry.put("parameters", parameters.stream().map(ParameterCodec::encode).toList());
                    Map<String, Object> evidence = new LinkedHashMap<>(fallback.evidence());
                    List<String> reasons = diagnostics.stream().filter(diagnostic -> diagnosticApplies(definition.reference(), diagnostic))
                            .filter(diagnostic -> !diagnostic.containsKey("querySql") || Objects.equals(sql, diagnostic.get("querySql")))
                            .map(diagnostic -> diagnostic.get("code") + "：" + diagnostic.get("message")).distinct().toList();
                    evidence.put("reason", fallback.evidence().get("reason")
                            + (binding.evidence().isEmpty() ? "" : "；保留参数依据：" + binding.evidence())
                            + (reasons.isEmpty() ? "" : "；原生成原因：" + String.join("；", reasons)));
                    entry.put("parameterFallback", evidence);
                    candidates.put(key, new Candidate(key, id, "SELECT", "UNRESOLVED:" + shape.table(), shape.fingerprint(), queryStructure(sql),
                            true, entry, new ArrayList<>(List.of(new LinkedHashMap<>(definition.reference())))));
                } catch (IllegalArgumentException error) {
                    ExtractionCatalog.diagnostic(diagnostics, definition, "PARAMETER_FALLBACK_UNAVAILABLE", safeMessage(error));
                    diagnostics.get(diagnostics.size() - 1).put("querySql", sql);
                }
            }
        }

        /** 输出阶段：写出并回读校验清单，汇总生成失败原因；失败保留诊断且不交付成功标记。 */
        private Result writeOutput(GeneratedSelection generated) throws Exception {
            List<Candidate> selected = generated.selected();
            Map<String, Object> sampling = generated.sampling();
            List<Map<String, Object>> queries = selected.stream().filter(c -> c.operation.equals("SELECT")).map(Candidate::entry).toList();
            List<Map<String, Object>> generationIssues = queryGenerationIssues(catalog.definitions(), selected, diagnostics);
            List<Map<String, Object>> cases = selected.stream().filter(c -> !c.operation.equals("SELECT")).map(Candidate::entry).toList();
            Files.createDirectories(config.output());
            Path output = Files.createTempDirectory(config.output(), "run-");
            try {
                Path queryFile = output.resolve("querys.json");
                Path caseFile = output.resolve("dml-case.json");
                JsonSupport.write(queryFile, Map.of("queries", queries, "generationIssues", generationIssues));
                JsonSupport.write(caseFile, Map.of("cases", cases));
                var queryRead = new QueryManifestReader().read(queryFile);
                var dmlRead = new DmlManifestReader().read(caseFile);
                if (queryRead.issues().size() != generationIssues.size() || !dmlRead.issues().isEmpty()
                        || queryRead.queries().size() != queries.size() || dmlRead.cases().size() != cases.size()) {
                    throw new IllegalStateException("产物契约回读未通过，本轮不交付");
                }
                List<Map<String, Object>> errors = new ArrayList<>(generationIssues);
                for (var definition : definitions) {
                    if (queryDefinition(definition)) continue;
                    if (definition.original().containsKey("variants")) {
                        Object variants = definition.original().get("variants");
                        if (variants instanceof List<?> list) {
                            for (int i = 0; i < list.size(); i++) {
                                if (list.get(i) instanceof Map<?, ?> variant && variant.get("parameterizedSql") instanceof String sql && StrUtil.isNotBlank(sql)) continue;
                                Map<String, Object> error = new LinkedHashMap<>(definition.reference());
                                error.put("code", "INVALID_EXTRACTED_SQL");
                                error.put("location", "VARIANT_" + (i + 1));
                                error.put("message", "提取变体缺少有效 parameterizedSql，无法生成执行输入");
                                errors.add(error);
                            }
                        } else {
                            Map<String, Object> error = new LinkedHashMap<>(definition.reference());
                            error.put("code", "INVALID_EXTRACTED_SQL");
                            error.put("message", "variants 必须是数组");
                            errors.add(error);
                        }
                    }
                    boolean exported = selected.stream().anyMatch(candidate -> candidate.sources.stream()
                            .anyMatch(source -> diagnosticApplies(definition.reference(), source)));
                    List<String> missing = extractedQueries(definition).keySet().stream().filter(sql -> !hasQuery(selected, definition, sql)).toList();
                    if (!exported || !missing.isEmpty()) {
                        Map<String, Object> error = new LinkedHashMap<>(definition.reference());
                        error.put("code", "GENERATION_FAILED");
                        error.put("sql", definition.parameterizedSql());
                        error.put("missingSql", missing);
                        error.put("message", "输入定义未生成可验证用例");
                        error.put("diagnostics", diagnostics.stream().filter(d -> diagnosticApplies(definition.reference(), d)).toList());
                        errors.add(error);
                    }
                }
                // 同一 SQL 会产生多条采样诊断，复用候选已有指纹；缓存仅属于本轮输出。
                Map<String, String> diagnosticStructures = new LinkedHashMap<>();
                for (Candidate candidate : selected) {
                    if (candidate.entry.get("parameterFallback") instanceof Map<?, ?> fallback)
                        diagnosticStructures.put((String) fallback.get("originalSql"), candidate.originalStructure);
                }
                diagnostics.stream().filter(d -> !normalExclusion(String.valueOf(d.get("code")))
                        && !resolvedByFallback(d, selected, diagnosticStructures)).forEach(errors::add);
                boolean incomplete = !errors.isEmpty();
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("status", incomplete ? "PARTIAL" : "COMPLETE");
                report.put("generatedAt", Instant.now().toString());
                report.put("contractVersion", "0.1.0");
                report.put("inputFingerprint", catalog.fingerprint());
                report.put("sampling", sampling);
                report.put("discoveredDefinitions", catalog.definitions().size());
                report.put("queryCount", queries.size()); report.put("dmlCaseCount", cases.size());
                report.put("generationIssues", generationIssues);
                report.put("generationIssueCount", generationIssues.size());
                report.put("xmlScenarios", xmlCounts);
                report.put("queryCoverage", "ALL_EXTRACTED_SQL");
                Map<String, Object> xmlReports = new LinkedHashMap<>();
                for (var coverage : xmlCoverage.entrySet()) {
                    List<Map<String, Object>> sources = selected.stream().flatMap(candidate -> candidate.sources.stream())
                            .filter(source -> coverage.getKey().equals(source.get("id"))).toList();
                    xmlReports.put(coverage.getKey(), coverage.getValue().report(sources));
                }
                report.put("xmlCoverage", xmlReports);
                report.put("autoSampling", autoSampling);
                report.put("statementSelections", statementSelections);
                report.put("definitionOutcomes", definitionOutcomes(catalog.definitions(), selected, diagnostics));
                report.put("skippedQueries", skippedQueries);
                report.put("skippedQueryCount", skippedQueries.size());
                report.put("invalidQueries", invalidQueries);
                report.put("invalidQueryCount", invalidQueries.size());
                report.put("entries", selected.stream().map(c -> Map.of("id", c.id, "tableIdentity", c.table,
                        "operation", c.operation, "sources", c.sources)).toList());
                report.put("diagnostics", diagnostics);
                report.put("verification", "NOT_EXECUTED");
                if (incomplete) JsonSupport.write(output.resolve("error.json"), Map.of("status", "PARTIAL",
                        "queryCount", queries.size(), "dmlCaseCount", cases.size(), "errors", errors));
                return new Result(output, queries.size(), cases.size(), incomplete ? 2 : 0, report);
            } catch (Exception e) {
                JsonSupport.write(output.resolve("error.json"), Map.of("status", "FAILED", "queryCount", queries.size(),
                        "dmlCaseCount", cases.size(), "errors", List.of(Map.of("code", "OUTPUT_FAILED", "message", safeMessage(e)))));
                throw e;
            }
        }
    }

    /** 独立记录明确无效的原 SQL；按来源和结构去重，不归入空源跳过。 */
    private static void recordInvalidQueries(ExtractionCatalog.Definition definition, Map<String, Object> evidence,
                                             List<Map<String, Object>> invalidQueries, List<Map<String, Object>> diagnostics) {
        if (!(evidence.get("invalidQueries") instanceof List<?> records)) return;
        for (Object raw : records) {
            Map<?, ?> record = (Map<?, ?>) raw;
            Map<String, Object> item = new LinkedHashMap<>();
            record.forEach((key, value) -> item.put(String.valueOf(key), value));
            item.put("source", definition.reference());
            if (invalidQueries.stream().anyMatch(prior -> Objects.equals(prior.get("sql"), item.get("sql"))
                    && Objects.equals(prior.get("source"), item.get("source")))) continue;
            invalidQueries.add(item);
            ExtractionCatalog.diagnostic(diagnostics, definition, "INVALID_SQL_STRUCTURE", String.valueOf(item.get("reason")));
        }
    }

    /** 单条定义的生成过程；状态仅在本定义内累计，选择完成后再合入整轮候选。 */
    private static final class DefinitionGeneration {
        /** 被拒绝场景保留原因，其余场景继续独立生成。 */
        private record ScenarioVariants(boolean skipped, List<Map<String, Object>> values) { }

        private final ExtractionCatalog.Definition definition;
        private final GeneratorConfig.Profile profile;
        private final GeneratorConfig config;
        private final JdbcSamples samples;
        private final GenerationOutput output;
        private final boolean xml;
        private final Map<String, Candidate> candidates = new LinkedHashMap<>();
        private final Set<String> localKeys = new LinkedHashSet<>();
        private int attempts;
        private int valid;
        private int rejected;

        // 场景准备完成后供后续求值使用。
        private List<JSONObject> scenarios;
        private boolean explicitFixed;
        private TemplateEngine.Plan plan;
        private XmlCoverage trace;

        private DefinitionGeneration(ExtractionCatalog.Definition definition, GeneratorConfig.Profile profile,
                                     GeneratorConfig config, JdbcSamples samples, GenerationOutput output) {
            this.definition = definition;
            this.profile = profile;
            this.config = config;
            this.samples = samples;
            this.output = output;
            this.xml = definition.sourceType().equals("XML");
        }

        /** 按场景准备、候选生成、源侧观察和选择依次处理；定义级失败保留已生成候选。 */
        private void generate() {
            try {
                prepareScenarios();
                generateCandidates();
                reportCandidateDiagnostics();
            } catch (SQLTimeoutException timeout) {
                ExtractionCatalog.diagnostic(output.diagnostics, definition, "QUERY_TIMEOUT_LIMIT", "只读数据库操作超时");
            } catch (Exception e) {
                ExtractionCatalog.diagnostic(output.diagnostics, definition, "INPUT_GAP", safeMessage(e));
            }
            // 源侧观察只增加证据，不按空结果或执行失败删除参数完整的查询。
            if (config.datasource() != null) observeCandidates(candidates.values(), samples, output.diagnostics);
            selectAndPublishCandidates();
        }

        /** 准备显式场景与模板；没有显式场景时才进入自动采样。 */
        private void prepareScenarios() throws Exception {
            scenarios = new ArrayList<>(profile.scenarios());
            explicitFixed = !profile.scenarios().isEmpty()
                    && profile.scenarios().stream().allMatch(s -> s.containsKey("parameters"));
            // 当前定义是否应该直接使用提取器已经展开的 SQL，而不重新求值原模板
            boolean extractedFixed = ExpandedSqlSamples.applies(definition);
            plan = null;
            if (!explicitFixed && !extractedFixed) {
                try {
                    plan = TemplateEngine.plan(definition, config.xmlResources(definition));
                } catch (Exception e) {
                    if (scenarios.isEmpty()) throw e;
                    ExtractionCatalog.diagnostic(output.diagnostics, definition, "INPUT_GAP", safeMessage(e));
                }
            }
            trace = plan == null || !xml ? null : new XmlCoverage(plan);
            if (trace != null) output.xmlCoverage.put(definition.id(), trace);
            // 只有没有显式场景时才自动采样，不用采样值补齐或覆盖用户已提供的场景。
            if (scenarios.isEmpty()) scenarios = sampleScenarios(extractedFixed);
        }

        /**
         * 真实数据采样的分流入口：按输入形态选择采样器，返回可供候选求值的场景列表。
         * 场景使用 values 表达参数路径及类型化值，或使用 parameters 表达按问号顺序排列的参数。
         * 各采样器通过 JdbcSamples 只读访问源库；无法恢复的参数来源逐项记录，不伪造值补齐。
         */
        private List<JSONObject> sampleScenarios(boolean extractedFixed) throws Exception {
            if (extractedFixed) {
                return sampleExpandedScenarios();
            }
            if (plan.paths().isEmpty() && SqlShape.countParameters(plan.script()) == 0 && !plan.dynamic()) {
                // 静态无参数 SQL 无需读库取值；仍可在后续源侧探测阶段检查结果是否为空。
                return List.of(new JSONObject());
            }
            if (config.datasource() != null && profile.bindings().isEmpty()) {
                String sqlWithoutTags = plan.script().replaceAll("<[^>]*>", " ").stripLeading();
                if (sqlWithoutTags.matches("(?is)^(SELECT|WITH)\\b.*")) {
                    return sampleQueryScenarios();
                }
                if (sqlWithoutTags.matches("(?is)^(INSERT|UPDATE|DELETE)\\b.*")) {
                    return sampleDmlScenarios();
                }
            }
            // 未命中上述策略时使用单表映射；不是其他采样器失败后的重试路径。
            return sampleTableScenarios();
        }

        /** 按已展开 SQL 采样，记录结构缺口及各结构的源侧空结果。 */
        private List<JSONObject> sampleExpandedScenarios() throws Exception {
            if (!profile.bindings().isEmpty()) throw new IllegalArgumentException("已展开 SQL 不重放原参数路径，请使用自动列采样或显式固定 JDBC 参数");
            // MP/Wrapper 等已展开结构直接按最终 SQL 及变体恢复占位符参数，不重建业务 Wrapper 对象。
            var expanded = ExpandedSqlSamples.generate(definition, profile, config, samples);
            output.autoSampling.put(definition.id(), expanded.evidence());
            recordInvalidQueries(definition, expanded.evidence(), output.invalidQueries, output.diagnostics);
            for (SamplingIssue limit : expanded.issues()) ExtractionCatalog.diagnostic(output.diagnostics, definition, limit.code(), limit.message());
            for (String gap : expanded.gaps()) ExtractionCatalog.diagnostic(output.diagnostics, definition, "EXTRACTED_SQL_GAP", gap);
            if (expanded.evidence().get("sourceEmptyStructures") instanceof List<?> emptyStructures) {
                for (Object raw : emptyStructures) {
                    Map<?, ?> empty = (Map<?, ?>) raw;
                    skipEmptySampling(definition, (String) empty.get("sql"), empty.get("sampling"), output.diagnostics, output.skippedQueries);
                }
            }
            return expanded.scenarios();
        }

        /** 按查询模板采样，汇总无效结构、探索限制、参数缺口和源侧空结果。 */
        private List<JSONObject> sampleQueryScenarios() throws Exception {
            // 查询采样器识别参数对应的列与关联关系，构造辅助只读查询，再把真实列值映射回参数路径。
            // 辅助查询取得样本不等于原业务 SQL 有结果，后续还需用最终 SQL 和参数做源侧探测。
            var automatic = AutomaticQuerySamples.generate(definition, plan, profile, config, samples);
            output.autoSampling.put(definition.id(), automatic.evidence());
            recordInvalidQueries(definition, automatic.evidence(), output.invalidQueries, output.diagnostics);
            for (SamplingIssue limit : automatic.issues()) ExtractionCatalog.diagnostic(output.diagnostics, definition, limit.code(), limit.message());
            for (String gap : automatic.gaps()) ExtractionCatalog.diagnostic(output.diagnostics, definition, "AUTO_SAMPLING_GAP", gap);
            if ("EMPTY".equals(automatic.evidence().get("sourceDataStatus"))) {
                skipEmptySampling(definition, definition.parameterizedSql(), automatic.evidence(), output.diagnostics, output.skippedQueries);
            }
            return automatic.scenarios();
        }

        /** 只读准备 DML 参数场景，汇总结构限制和写入参数缺口。 */
        private List<JSONObject> sampleDmlScenarios() throws Exception {
            // 写入场景也只读取已有数据，推导定位键和写入参数；生成阶段不试执行 INSERT/UPDATE/DELETE。
            var automatic = AutomaticDmlSamples.generate(plan, profile, config, samples);
            output.autoSampling.put(definition.id(), automatic.evidence());
            for (SamplingIssue limit : automatic.issues()) ExtractionCatalog.diagnostic(output.diagnostics, definition, limit.code(), limit.message());
            for (String gap : automatic.gaps()) ExtractionCatalog.diagnostic(output.diagnostics, definition, "AUTO_DML_GAP", gap);
            return automatic.scenarios();
        }

        /** 从同一批源表记录映射参数，并按原顺序应用显式写入值；空采样仍记录证据后失败。 */
        private List<JSONObject> sampleTableScenarios() throws Exception {
            String tableReference = plan.table();
            if (StrUtil.isBlank(tableReference) && definition.parameterizedSql() != null) tableReference = SqlShape.analyze(definition.parameterizedSql()).table();
            if (StrUtil.isBlank(tableReference)) throw new IllegalArgumentException("自动采样缺少确定的单表引用或显式场景");
            JdbcSamples.Table table = samples.table(tableReference);
            Map<String, String> bindings = new LinkedHashMap<>(plan.inferredBindings());
            // 显式 bindings 覆盖推导映射，例如 query.userId → user_id。
            bindings.putAll(profile.bindings());
            List<JSONObject> sampled = new ArrayList<>();
            // 真正读取单表样本：每行保存“列名 → JDBC 类型和值”，保留 null 和精确数值。
            List<Map<String, QueryParameter>> fixedRows = samples.rows(table);
            if (fixedRows.isEmpty() && plan.script().replaceAll("<[^>]*>", " ").stripLeading().matches("(?is)^(SELECT|WITH)\\b.*")) {
                skipEmptySampling(definition, definition.parameterizedSql(), Map.of("scope", "SOURCE_TABLE_SAMPLE",
                        "tableIdentity", table.identity(), "sampleRows", 0, "sourceDataStatus", "EMPTY"), output.diagnostics, output.skippedQueries);
            }
            Set<Object> represented = new LinkedHashSet<>();
            TemplateEngine.Binder binder = new TemplateEngine.Binder(plan);
            for (Map<String, QueryParameter> row : fixedRows) {
                JSONObject scenario = new JSONObject();
                JSONObject values = new JSONObject();
                // 每种实际结构与参数语义保留代表行；集合先提供单元素语义。
                for (var binding : bindings.entrySet()) {
                    QueryParameter value = row.get(DmlGenerator.column(table, binding.getValue()));
                    values.put(binding.getKey(), plan.collections().contains(binding.getKey())
                            ? List.of(ParameterCodec.encode(value)) : ParameterCodec.encode(value));
                }
                for (var write : ParameterCodec.values(profile.writeValues()).entrySet()) {
                    // 用户指定的写入值覆盖对应参数路径上的采样值。
                    for (var binding : bindings.entrySet()) {
                        if (binding.getValue().equalsIgnoreCase(write.getKey())) values.put(binding.getKey(), ParameterCodec.encode((QueryParameter) write.getValue()));
                    }
                }
                // 无原参数路径时按 ? 的位置输出 parameters；有路径时输出 values，稍后由模板引擎绑定。
                TemplateEngine.Bound actual;
                if (plan.paths().isEmpty()) {
                    List<QueryParameter> parameters = fixedSqlParameters(table, row);
                    actual = new TemplateEngine.Bound(definition.parameterizedSql(), parameters);
                    scenario.put("parameters", parameters.stream().map(ParameterCodec::encode).toList());
                } else {
                    actual = binder.bind(ParameterCodec.values(values));
                    scenario.put("values", values);
                }
                if (!represented.add(List.of(actual.sql(), RepresentativeSamples.signature(actual.parameters())))) continue;
                sampled.add(scenario);
                // MULTIPLE 用两个不同真实值表达，其他绑定列必须来自相同关联条件。
                for (var binding : bindings.entrySet()) {
                    if (!plan.collections().contains(binding.getKey())) continue;
                    String column = DmlGenerator.column(table, binding.getValue());
                    for (Map<String, QueryParameter> other : fixedRows) {
                        if (Objects.equals(row.get(column), other.get(column))) continue;
                        boolean compatible = bindings.entrySet().stream().filter(entry -> !entry.getKey().equals(binding.getKey()))
                                .allMatch(entry -> Objects.equals(row.get(DmlGenerator.column(table, entry.getValue())),
                                        other.get(DmlGenerator.column(table, entry.getValue()))));
                        if (!compatible) continue;
                        JSONObject multiple = new JSONObject(values);
                        multiple.put(binding.getKey(), List.of(ParameterCodec.encode(row.get(column)), ParameterCodec.encode(other.get(column))));
                        sampled.add(new JSONObject(Map.of("values", multiple)));
                        break;
                    }
                }
            }
            if (sampled.isEmpty()) throw new IllegalArgumentException("采样未取得有效记录");
            return sampled;
        }

        /** 按固定 SQL 的占位符位置恢复列参数，写入列使用显式覆盖值。 */
        private List<QueryParameter> fixedSqlParameters(JdbcSamples.Table table, Map<String, QueryParameter> row) throws Exception {
            SqlShape.Shape shape = SqlShape.analyze(definition.parameterizedSql());
            Map<String, Integer> positions = new LinkedHashMap<>(shape.conditions());
            positions.putAll(shape.writes());
            List<QueryParameter> parameters = new ArrayList<>();
            for (int i = 0; i < shape.parameterCount(); i++) parameters.add(null);
            for (var position : positions.entrySet()) {
                QueryParameter parameter = row.get(DmlGenerator.column(table, position.getKey()));
                if (shape.writes().containsKey(position.getKey())) {
                    for (String write : profile.writeValues().keySet()) {
                        if (DmlGenerator.column(table, write).equals(DmlGenerator.column(table, position.getKey()))) {
                            parameter = ParameterCodec.parameter(profile.writeValues().get(write));
                        }
                    }
                }
                // 顺序以 SQL 占位符位置为准，不能使用数据库返回列的顺序或 Map 的遍历顺序。
                parameters.set(position.getValue(), parameter);
            }
            if (parameters.stream().anyMatch(p -> p == null)) throw new IllegalArgumentException("固定 SQL 缺少明确参数列映射");
            return parameters;
        }

        /** 逐场景处理并定位失败；显式输入的失败不能被同 SQL 的其他成功场景掩盖。 */
        private void generateCandidates() {
            int processedScenarios = 0;
            for (JSONObject scenario : scenarios) {
                processedScenarios++;
                String scenarioName = "scenario-" + processedScenarios;
                int before = output.diagnostics.size();
                try {
                    scenarioName = JsonSupport.optional(scenario, "name", scenarioName);
                    Map<String, Object> originalValues = scenario.containsKey("values")
                            ? ParameterCodec.values(JsonSupport.object(scenario.get("values"), "values")) : Map.of();
                    ScenarioVariants variants = expandScenario(scenario);
                    if (!variants.skipped()) evaluateScenarioVariants(scenario, scenarioName, originalValues, variants.values());
                } catch (Exception error) {
                    ExtractionCatalog.diagnostic(output.diagnostics, definition, "INPUT_GAP", safeMessage(error));
                }
                if (!profile.scenarios().isEmpty()) {
                    for (int index = before; index < output.diagnostics.size(); index++) {
                        Map<String, Object> diagnostic = output.diagnostics.get(index);
                        diagnostic.put("explicitScenario", true);
                        diagnostic.put("scenarioName", scenarioName);
                        diagnostic.put("scenarioLocation", "SCENARIO_" + processedScenarios);
                        diagnostic.putIfAbsent("querySql", scenario.getOrDefault("extractedSql", definition.parameterizedSql()));
                    }
                }
            }
        }

        /** 按原顺序求值当前场景的全部参数变体，累计实际尝试次数。 */
        private void evaluateScenarioVariants(JSONObject scenario, String scenarioName,
                                              Map<String, Object> originalValues,
                                              List<Map<String, Object>> variants) {
            for (Map<String, Object> values : variants) {
                attempts++;
                evaluateCandidate(scenario, scenarioName, originalValues, values);
            }
        }

        /** 展开单个场景，区分资料不足导致的跳过与正常展开为空；展开异常交给定义级处理。 */
        private ScenarioVariants expandScenario(JSONObject scenario) throws Exception {
            List<Map<String, Object>> variants;
            if (scenario.containsKey("parameters")) variants = List.of(Map.of());
            else {
                if (plan == null) {
                    ExtractionCatalog.diagnostic(output.diagnostics, definition, "VALUE_CONTEXT_MISSING",
                            "此 values 场景无法恢复模板；不影响显式固定参数场景");
                    return new ScenarioVariants(true, List.of());
                }
                Map<String, Object> baseline = scenario.containsKey("values")
                        ? ParameterCodec.values(JsonSupport.object(scenario.get("values"), "values")) : Map.of();
                if (plan.dynamic() && xml) {
                    Set<String> aliases = plan.foreachAliases().keySet();
                    List<String> missing = plan.conditionPaths().stream().filter(path -> !TemplateEngine.hasValue(baseline, path)
                            && aliases.stream().noneMatch(alias -> path.equals(alias) || path.startsWith(alias + "."))).toList();
                    if (!missing.isEmpty()) {
                        ExtractionCatalog.diagnostic(output.diagnostics, definition, "MISSING_CONDITION_VALUES",
                                "条件参数缺少明确取值域：" + String.join(", ", missing));
                    }
                    if (!JsonSupport.bool(scenario, "expand", true)) variants = List.of(baseline);
                    else {
                        TemplateEngine.Expansion expansion = TemplateEngine.expand(plan, baseline);
                        variants = expansion.scenarios();
                    }
                } else variants = List.of(baseline);
            }
            return new ScenarioVariants(false, variants);
        }

        /**
         * 绑定、检查并接纳一个候选，集中处理覆盖事件和失败诊断。
         * 当前候选失败记录原因，后续变体继续独立处理。
         */
        private void evaluateCandidate(JSONObject scenario, String scenarioName,
                                          Map<String, Object> originalValues, Map<String, Object> values) {
            List<XmlEvaluation.Event> events = List.of();
            boolean coverageRecorded = false;
            try {
                TemplateEngine.Bound bound = bindScenario(scenario, values);
                events = bound.events();
                // 提前拦截动态 SQL 展开后明显残缺的结构
                String invalid = InvalidQueryStructure.reason(bound.sql());
                if (invalid != null) {
                    recordInvalidCandidate(bound, invalid);
                    if (trace != null) trace.observe(events, "rejected");
                    return;
                }

                // 构造候选
                Candidate candidate = buildCandidate(bound, scenario, scenarioName, originalValues, values);
                // 判断是否是全新的候选
                Candidate prior = candidates.get(candidate.key);
                // 保留原顺序：先统计本定义有效候选并记录覆盖，再合并到本定义候选池。
                if (localKeys.add(candidate.key)) valid++;
                if (trace != null) trace.observe(events, "generated");
                coverageRecorded = true;
                mergeCandidate(candidate, prior);
            } catch (SQLTimeoutException timeout) {
                if (trace != null && !coverageRecorded) trace.observe(events, "excluded");
                ExtractionCatalog.diagnostic(output.diagnostics, definition, "QUERY_TIMEOUT_LIMIT", "只读数据库操作超时");
            } catch (Exception e) {
                if (e instanceof TemplateEngine.EvaluationFailure failure) events = failure.events();
                if (trace != null && !coverageRecorded) trace.observe(events, "rejected");
                {
                    rejected++;
                    ExtractionCatalog.diagnostic(output.diagnostics, definition,
                            "CANDIDATE_REJECTED", safeMessage(e));
                    Map<String, Object> rejection = output.diagnostics.get(output.diagnostics.size() - 1);
                    rejection.put("scenarioName", scenarioName);
                    rejection.put("scenarioFingerprint", parameterFingerprint(values));
                    rejection.put("xmlEvents", XmlCoverage.encode(events));
                }
            }
        }

        /** 固定参数直接配对 SQL；路径参数交给模板引擎求值，结果保留问号和有序参数。 */
        private TemplateEngine.Bound bindScenario(JSONObject scenario, Map<String, Object> values) throws Exception {
            if (!scenario.containsKey("parameters")) return TemplateEngine.bind(plan, values);
            String sql = scenario.containsKey("extractedSql")
                    ? scenario.getString("extractedSql") : definition.parameterizedSql();
            return new TemplateEngine.Bound(sql, ParameterCodec.parameters(scenario.get("parameters")));
        }

        /** 保存明确无效的 SQL 及参数；覆盖事件由调用方统一记录，不执行数据库查询。 */
        private void recordInvalidCandidate(TemplateEngine.Bound bound, String reason) {
            Map<String, Object> rejection = new LinkedHashMap<>(InvalidQueryStructure.evidence(bound.sql(), reason));
            rejection.put("parameters", bound.parameters().stream().map(ParameterCodec::encode).toList());
            recordInvalidQueries(definition, Map.of("invalidQueries", List.of(rejection)), output.invalidQueries, output.diagnostics);
        }

        /** 校验参数数量并构造候选、来源及去重键；可能读取表元数据或只读推导 DML 预期。 */
        private Candidate buildCandidate(TemplateEngine.Bound bound, JSONObject scenario, String scenarioName,
                                         Map<String, Object> originalValues, Map<String, Object> values) throws Exception {
            SqlShape.Shape shape = SqlShape.analyze(bound.sql());
            if (queryDefinition(definition) && !shape.operation().equals("SELECT")) {
                throw new IllegalArgumentException("QUERY_OPERATION_MISMATCH：查询定义不能生成写入用例");
            }
            if (bound.parameters().size() != shape.parameterCount()) throw new IllegalArgumentException("占位符数量不匹配");
            String table = shape.table();
            if (StrUtil.isNotBlank(table) && config.datasource() != null) {
                try { table = samples.table(table).identity(); }
                catch (Exception error) {
                    // 查询输入已完整时，源库缺表或元数据失败不阻止交付；由验证器执行并报告。
                    if (!shape.operation().equals("SELECT")) throw error;
                    table = "UNRESOLVED:" + table;
                    ExtractionCatalog.diagnostic(output.diagnostics, definition, "QUERY_METADATA_UNAVAILABLE", safeMessage(error));
                }
            } else table = "UNRESOLVED:" + table;
            boolean comprehensive = xml || !shape.simple();
            Map<String, Object> entry = candidateEntry(bound, shape, scenario);
            String key = JsonSupport.hash(shape.operation() + "\n" + table + "\n" + shape.fingerprint()
                    + "\n" + JSON.toJSONString(entry.get("parameters")) + "\n" + JSON.toJSONString(entry.get("probe")));
            String id = shape.operation().toLowerCase(Locale.ROOT) + "." + key;
            entry.put("id", id);
            Map<String, Object> reference = candidateReference(scenario, scenarioName, originalValues, values, bound.events());
            return new Candidate(key, id, shape.operation(), table, shape.fingerprint(), null, comprehensive,
                    entry, new ArrayList<>(List.of(reference)));
        }

        /** 新增候选时维护全局新增数量；重复候选保留原条目，合并来源和分类标记。 */
        private void mergeCandidate(Candidate candidate, Candidate prior) {
            if (prior == null) {
                candidates.put(candidate.key, candidate);
                return;
            }
            for (Map<String, Object> reference : candidate.sources) {
                if (!prior.sources.contains(reference)) prior.sources.add(reference);
            }
            candidates.put(candidate.key, new Candidate(prior.key, prior.id, prior.operation, prior.table, prior.structure, prior.originalStructure,
                    prior.comprehensive || candidate.comprehensive,
                    prior.entry, prior.sources));
        }

        /** 构造固定 SQL 与参数；DML 继续通过只读准备生成影响行数及回查预期。 */
        private Map<String, Object> candidateEntry(TemplateEngine.Bound bound, SqlShape.Shape shape,
                                                    JSONObject scenario) throws Exception {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("sql", bound.sql());
            entry.put("parameters", bound.parameters().stream().map(ParameterCodec::encode).toList());
            if (!shape.operation().equals("SELECT")) {
                // 只读回查源数据并推导前后预期；真正写入、回滚和双库比较由后续验证器执行。
                DmlGenerator.Prepared prepared = DmlGenerator.prepare(shape, bound.parameters(), samples,
                        JsonSupport.integer(scenario, "expectedAffectedRows", 1, 0, Integer.MAX_VALUE));
                entry.put("expectedAffectedRows", prepared.affectedRows());
                entry.put("probe", encodeProbe(prepared.probe()));
            }
            return entry;
        }

        /** 保留参数来源、场景指纹、调整路径及 XML 证据，不改变来源字段或写入顺序。 */
        private Map<String, Object> candidateReference(JSONObject scenario, String scenarioName,
                                                        Map<String, Object> originalValues, Map<String, Object> values,
                                                        List<XmlEvaluation.Event> events) {
            Map<String, Object> reference = new LinkedHashMap<>(definition.reference());
            if (definition.original().containsKey("coverageSql")) reference.put("extractedSql", Map.of(
                    "sqlFingerprint", JsonSupport.hash(definition.original().getString("coverageSql")), "templateReplayed", false));
            if (scenario.containsKey("extractedSqlEvidence")) reference.put("extractedSql", scenario.get("extractedSqlEvidence"));
            reference.put("parameterOrigin", "GENERATED_OR_EXPLICIT");
            if (scenario.containsKey("samplingEvidence")) {
                reference.put("parameterOrigin", "AUTOMATIC_SAMPLE");
                reference.put("samplingEvidence", scenario.get("samplingEvidence"));
            }
            reference.put("scenarioName", scenarioName);
            reference.put("scenarioFingerprint", parameterFingerprint(values));
            reference.put("adjustedPaths", values.keySet().stream().filter(path -> !Objects.equals(values.get(path), originalValues.get(path))).sorted().toList());
            reference.put("adjustmentReason", JsonSupport.bool(scenario, "expand", true)
                    ? "保留基准并选择有限参数域候选" : "按具名显式参数求值，不自动调整");
            if (trace != null) reference.put("xmlEvents", XmlCoverage.encode(events));
            if (plan != null && !plan.xmlEvidence().isEmpty()) reference.put("xmlContext", plan.xmlEvidence());
            return reference;
        }

        /** 候选循环正常结束后补充失败汇总及覆盖缺口；准备阶段异常不进入此步骤。 */
        private void reportCandidateDiagnostics() {
            if (valid == 0 && output.diagnostics.stream().noneMatch(d -> definition.id().equals(d.get("id"))
                    && ("QUERY_TIMEOUT_LIMIT".equals(d.get("code")) || "SOURCE_EMPTY".equals(d.get("code"))))) {
                ExtractionCatalog.diagnostic(output.diagnostics, definition, "NO_VALID_SCENARIOS", "没有可导出的有效场景");
            }
            if (explicitFixed && xml) ExtractionCatalog.diagnostic(output.diagnostics, definition, "XML_FIXED_ONLY", "仅重放顶层固定 SQL，不代表 XML 条件已覆盖");
        }

        /** 在定义内选择代表场景，再按原去重规则合入共享候选；诊断与计数顺序保持不变。 */
        private void selectAndPublishCandidates() {
            // 全部有效候选进入清单，相同执行输入合并来源。
            boolean definitionComprehensive = xml || candidates.values().stream().anyMatch(Candidate::comprehensive);
            List<Candidate> comprehensive = definitionComprehensive ? List.copyOf(candidates.values()) : List.of();
            List<ScenarioSelection.Option> options = comprehensive.stream().map(candidate -> new ScenarioSelection.Option(
                    candidate.id, candidate.structure, candidate.sources)).toList();
            ScenarioSelection.Result selection = ScenarioSelection.selectAll(options);
            if (xml || !comprehensive.isEmpty()) {
                Map<String, Object> selectionReport = new LinkedHashMap<>(selection.report());
                selectionReport.put("candidateAttempts", attempts);
                selectionReport.put("rejectedCandidateCount", rejected);
                selectionReport.put("gaps", output.diagnostics.stream().filter(d -> definition.id().equals(d.get("id"))
                        && !normalExclusion(String.valueOf(d.get("code")))).map(LinkedHashMap::new).toList());
                output.statementSelections.put(definition.id(), selectionReport);
            }
            if (xml) output.xmlCounts.put(definition.id(), selection.ids().size());
            for (Candidate candidate : candidates.values()) {
                if (definitionComprehensive) {
                    for (var source : candidate.sources) source.put("selectionReason", "ALL_CANDIDATES");
                    candidate = new Candidate(candidate.key, candidate.id, candidate.operation, candidate.table, candidate.structure, candidate.originalStructure,
                            true, candidate.entry, candidate.sources);
                }
                Candidate prior = output.sharedCandidates.get(candidate.key);
                if (prior == null) output.sharedCandidates.put(candidate.key, candidate);
                else {
                    for (var source : candidate.sources) if (!prior.sources.contains(source)) prior.sources.add(source);
                    output.sharedCandidates.put(candidate.key, new Candidate(prior.key, prior.id, prior.operation, prior.table, prior.structure, prior.originalStructure,
                            prior.comprehensive || candidate.comprehensive,
                            prior.entry, prior.sources));
                }
            }
        }

    }

    /** 原表或辅助查询为空且参数缺失时保存未生成证据，不虚构参数或宣称无需验证。 */
    private static void skipEmptySampling(ExtractionCatalog.Definition definition, String sql, Object sampling,
                                           List<Map<String, Object>> diagnostics, List<Map<String, Object>> skippedQueries) {
        Map<String, Object> skipped = new LinkedHashMap<>(definition.reference());
        skipped.put("sql", sql); skipped.put("parameterState", "NOT_SAMPLED");
        skipped.put("disposition", "NOT_GENERATED");
        skipped.put("reason", "源侧取样为空，无法恢复完整参数；需要提供显式参数后验证");
        skipped.put("sources", List.of(definition.reference())); skipped.put("sourceSampling", sampling);
        skippedQueries.add(skipped);
        ExtractionCatalog.diagnostic(diagnostics, definition, "SOURCE_EMPTY", (String) skipped.get("reason"));
    }

    /** 探测所有候选；源侧失败独立报告，不将其视为空或双库验证通过。 */
    private static void observeCandidates(Iterable<Candidate> candidates, JdbcSamples samples, List<Map<String, Object>> diagnostics) {
        for (Candidate candidate : candidates) if (candidate.operation.equals("SELECT")) {
            List<QueryParameter> parameters = ((List<?>) candidate.entry.get("parameters")).stream().map(ParameterCodec::parameter).toList();
            // 使用最终业务 SQL 及固定参数探测源侧结果；不是再次用辅助采样 SQL 判断命中。
            Map<String, Object> observation = samples.observe(new TemplateEngine.Bound((String) candidate.entry.get("sql"), parameters));
            for (var source : candidate.sources) source.put("sourceObservation", observation);
            if ("LIMITED".equals(observation.get("status"))) diagnostics.add(Map.of("code", observation.get("limitCode"),
                    "queryId", candidate.id, "sources", candidate.sources, "message", observation.get("reason")));
            if (Set.of("FAILED", "NOT_CHECKED").contains(observation.get("status"))) diagnostics.add(Map.of("code", "QUERY_OBSERVATION_GAP",
                    "queryId", candidate.id, "sources", candidate.sources, "message", String.valueOf(observation.get("reason"))));
        }
    }

    /** 识别提取到的查询定义；即使 SQL 无法解析，也必须把生成缺口带入报告。 */
    private static boolean queryDefinition(ExtractionCatalog.Definition definition) {
        List<String> texts = new ArrayList<>();
        texts.add(definition.parameterizedSql());
        texts.add(definition.template());
        if (definition.original().get("variants") instanceof List<?> variants) {
            for (Object raw : variants) if (raw instanceof Map<?, ?> variant && variant.get("parameterizedSql") instanceof String sql) {
                texts.add(sql);
            }
        }
        for (String text : texts) {
            if (text == null) continue;
            if (text.stripLeading().matches("(?is)^<select(?:\\s|>).*")) return true;
            String sql = text.replaceAll("(?s)/\\*.*?\\*/", " ")
                    .replaceAll("(?m)^\\s*(?:--|#)[^\\r\\n]*", " ")
                    .replaceAll("<[^>]*>", " ").stripLeading();
            if (sql.matches("(?is)^(SELECT|WITH)\\b.*")) return true;
        }
        return false;
    }

    /** 枚举提取阶段已有的顶层查询和变体；只做去重，不重新假设业务条件可达性。 */
    private static Map<String, List<String>> extractedQueries(ExtractionCatalog.Definition definition) {
        Map<String, List<String>> inputs = new LinkedHashMap<>();
        if (StrUtil.isNotBlank(definition.parameterizedSql())) {
            inputs.computeIfAbsent(definition.parameterizedSql(), ignored -> new ArrayList<>()).add("TOP_LEVEL");
        }
        if (definition.original().get("variants") instanceof List<?> variants) {
            for (int i = 0; i < variants.size(); i++) {
                if (variants.get(i) instanceof Map<?, ?> variant && variant.get("parameterizedSql") instanceof String sql
                        && StrUtil.isNotBlank(sql)) inputs.computeIfAbsent(sql, ignored -> new ArrayList<>()).add("VARIANT_" + (i + 1));
            }
        }
        return inputs;
    }

    /** 参数化 SQL 按解析后的结构比较，格式差异不产生重复缺口；无法解析的 SQL 只按原文核对。 */
    private static String queryStructure(String sql) {
        try { return SqlShape.analyze(sql).fingerprint(); }
        catch (IllegalArgumentException error) { return sql; }
    }

    private static boolean hasQuery(Iterable<Candidate> candidates, ExtractionCatalog.Definition definition, String sql) {
        String structure = sql == null ? null : queryStructure(sql);
        for (Candidate candidate : candidates) {
            if ((structure == null || structure.equals(candidate.structure)
                    || structure.equals(candidate.originalStructure))
                    && candidate.sources.stream().anyMatch(source -> diagnosticApplies(definition.reference(), source))) return true;
        }
        return false;
    }

    /** 已由条件置假恢复的自动采样失败保留在替换说明中，不再作为未生成错误重复上报。 */
    private static boolean resolvedByFallback(Map<String, Object> diagnostic, List<Candidate> selected,
                                              Map<String, String> structures) {
        if (Boolean.TRUE.equals(diagnostic.get("explicitScenario")) || diagnostic.containsKey("location")
                || "INVALID_INPUT".equals(diagnostic.get("code"))) return false;
        String structure = diagnostic.get("querySql") instanceof String sql
                ? structures.computeIfAbsent(sql, ManifestGeneration::queryStructure) : null;
        for (Candidate candidate : selected) {
            if (candidate.originalStructure == null) continue;
            if (candidate.sources.stream().noneMatch(source -> diagnosticApplies(source, diagnostic))) continue;
            if (structure != null && !structure.equals(candidate.originalStructure)) continue;
            return true;
        }
        return false;
    }

    /** 每个未生成的提取查询结构均随清单交付问题；部分变体成功不能掩盖其他变体的缺口。 */
    private static List<Map<String, Object>> queryGenerationIssues(List<ExtractionCatalog.Definition> definitions,
                                                                  List<Candidate> selected,
                                                                  List<Map<String, Object>> diagnostics) {
        Map<String, Map<String, Object>> issues = new LinkedHashMap<>();
        for (var definition : definitions) {
            if (!queryDefinition(definition)) continue;
            Map<String, List<String>> inputs = extractedQueries(definition);
            Set<String> explicitFailures = appendExplicitQueryFailures(definition, diagnostics, issues);
            if (definition.original().get("variants") instanceof List<?> variants) {
                for (int i = 0; i < variants.size(); i++) {
                    if (variants.get(i) instanceof Map<?, ?> variant && variant.get("parameterizedSql") instanceof String sql
                            && StrUtil.isNotBlank(sql)) continue;
                    String location = "VARIANT_" + (i + 1);
                    String id = definition.id() + ".generation-gap." + JsonSupport.hash(
                            JSON.toJSONString(new TreeMap<>(definition.reference())) + "\n" + location);
                    Map<String, Object> issue = new LinkedHashMap<>();
                    issue.put("id", id);
                    issue.put("sql", null);
                    issue.put("message", definition.id() + "（来源：" + definition.source() + "，提取位置：" + location
                            + "）：INVALID_EXTRACTED_SQL：提取变体缺少有效 parameterizedSql，无法生成执行输入");
                    issues.putIfAbsent(id, issue);
                }
            } else if (definition.original().containsKey("variants")) {
                String id = definition.id() + ".generation-gap." + JsonSupport.hash(
                        JSON.toJSONString(new TreeMap<>(definition.reference())) + "\nvariants");
                issues.put(id, Map.of("id", id, "message", definition.id() + "：INVALID_EXTRACTED_SQL：variants 必须是数组"));
            }
            if (inputs.isEmpty()) inputs.put(null, List.of("DEFINITION"));
            for (var input : inputs.entrySet()) {
                String sql = input.getKey();
                if (hasQuery(selected, definition, sql) || explicitFailures.contains(queryStructure(sql))) continue;
                List<String> reasons = diagnostics.stream().filter(d -> diagnosticApplies(definition.reference(), d))
                        .filter(d -> !d.containsKey("querySql") || Objects.equals(sql, d.get("querySql")))
                        .map(d -> d.get("code") + "：" + d.get("message")).distinct().toList();
                Map<String, Object> issue = new LinkedHashMap<>();
                String id = definition.id() + ".generation-gap." + JsonSupport.hash(
                        JSON.toJSONString(new TreeMap<>(definition.reference())) + "\n" + queryStructure(sql));
                issue.put("id", id);
                issue.put("sql", sql != null ? sql : definition.template());
                issue.put("message", definition.id() + "（来源：" + definition.source() + "，databaseId：" + definition.databaseId()
                        + "，提取位置：" + String.join(",", input.getValue()) + "）："
                        + (reasons.isEmpty() ? "没有可执行用例，请补充固定参数或可恢复的 SQL" : String.join("；", reasons)));
                issues.putIfAbsent(id, issue);
            }
        }
        return List.copyOf(issues.values());
    }

    /** 显式变体及场景按输入位置保留失败，独立于其他参数是否已生成同一 SQL。 */
    private static Set<String> appendExplicitQueryFailures(ExtractionCatalog.Definition definition,
                                                           List<Map<String, Object>> diagnostics,
                                                           Map<String, Map<String, Object>> issues) {
        Set<String> structures = new LinkedHashSet<>();
        Set<String> failureCodes = Set.of("INPUT_GAP", "CANDIDATE_REJECTED", "VALUE_CONTEXT_MISSING",
                "MISSING_CONDITION_VALUES", "INVALID_SQL_STRUCTURE", "QUERY_TIMEOUT_LIMIT");
        for (Map<String, Object> diagnostic : diagnostics) {
            if (!diagnosticApplies(definition.reference(), diagnostic) || !failureCodes.contains(diagnostic.get("code"))) continue;
            if (!Boolean.TRUE.equals(diagnostic.get("explicitScenario")) && !diagnostic.containsKey("location")) continue;
            String sql = diagnostic.get("querySql") instanceof String text ? text
                    : definition.parameterizedSql() != null ? definition.parameterizedSql() : definition.template();
            String location = String.valueOf(diagnostic.getOrDefault("location", "TOP_LEVEL"));
            String scenario = String.valueOf(diagnostic.getOrDefault("scenarioLocation", ""));
            String id = definition.id() + ".generation-gap." + JsonSupport.hash(JSON.toJSONString(new TreeMap<>(definition.reference()))
                    + "\n" + location + "\n" + scenario + "\n" + diagnostic.getOrDefault("scenarioFingerprint", "")
                    + "\n" + diagnostic.get("code") + "\n" + diagnostic.get("message"));
            Map<String, Object> issue = new LinkedHashMap<>();
            issue.put("id", id); issue.put("sql", sql);
            issue.put("message", definition.id() + "（来源：" + definition.source() + "，提取位置：" + location
                    + (scenario.isEmpty() ? "" : "，场景：" + scenario + "/" + diagnostic.get("scenarioName")) + "）："
                    + diagnostic.get("code") + "：" + diagnostic.get("message"));
            issues.putIfAbsent(id, issue);
            structures.add(queryStructure(sql));
        }
        return structures;
    }

    /** 所有输入定义均有去向；按完整来源身份关联，避免同名 XML/databaseId 的排除记录冒充导出。 */
    private static List<Map<String, Object>> definitionOutcomes(List<ExtractionCatalog.Definition> definitions, List<Candidate> selected,
                                                                List<Map<String, Object>> diagnostics) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (var definition : definitions) {
            Map<String, Object> identity = definition.reference();
            List<Candidate> exported = selected.stream().filter(candidate -> candidate.sources.stream()
                    .anyMatch(source -> identity.entrySet().stream().allMatch(entry -> Objects.equals(entry.getValue(), source.get(entry.getKey()))))).toList();
            List<String> reasons = diagnostics.stream().filter(record -> diagnosticApplies(identity, record))
                    .map(record -> String.valueOf(record.get("code"))).distinct().toList();
            Map<String, Object> row = new LinkedHashMap<>(identity);
            row.put("disposition", !exported.isEmpty() ? "EXPORTED" : reasons.stream().anyMatch(code -> Set.of("NOT_SELECTED", "AUXILIARY_STATEMENT", "DISABLED").contains(code))
                    ? "EXCLUDED" : queryDefinition(definition) ? "NOT_GENERATED" : reasons.stream().allMatch(ManifestGeneration::normalExclusion)
                    && reasons.contains("QUERY_TIMEOUT_LIMIT") ? "READ_TIMEOUT" : "NO_VALID_CASES");
            row.put("queryCount", exported.stream().filter(candidate -> candidate.operation.equals("SELECT")).count());
            row.put("dmlCaseCount", exported.stream().filter(candidate -> !candidate.operation.equals("SELECT")).count());
            row.put("exportedIds", exported.stream().map(Candidate::id).sorted().toList()); row.put("diagnosticCodes", reasons); result.add(row);
        }
        return result;
    }

    private static boolean diagnosticApplies(Map<String, Object> identity, Map<String, Object> record) {
        if (identity.entrySet().stream().allMatch(entry -> Objects.equals(entry.getValue(), record.get(entry.getKey())))) return true;
        if (!(record.get("sources") instanceof List<?> sources)) return false;
        return sources.stream().map(source -> (Map<?, ?>) source).anyMatch(source -> identity.entrySet().stream()
                .allMatch(entry -> Objects.equals(entry.getValue(), source.get(entry.getKey()))));
    }

    /** 参数摘要保留路径/类型/null/集合顺序；报告只保存摘要和调整路径，不复制原参数值。 */
    private static String parameterFingerprint(Map<String, Object> values) {
        Map<String, Object> encoded = new TreeMap<>();
        for (var entry : values.entrySet()) {
            encoded.put(entry.getKey(), entry.getValue() instanceof QueryParameter parameter ? ParameterCodec.encode(parameter)
                    : entry.getValue() instanceof List<?> list ? list.stream().map(item -> ParameterCodec.encode((QueryParameter) item)).toList() : null);
        }
        return JsonSupport.hash(JSON.toJSONString(encoded, JSONWriter.Feature.WriteMapNullValue));
    }

    private static Map<String, Object> encodeProbe(DmlCase.Probe probe) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sql", probe.sql()); result.put("parameters", probe.parameters().stream().map(ParameterCodec::encode).toList());
        result.put("columnTypes", probe.columnTypes().stream().map(Enum::name).toList());
        result.put("expectedBefore", encodeRows(probe.expectedBefore(), probe.columnTypes()));
        result.put("expectedAfter", encodeRows(probe.expectedAfter(), probe.columnTypes()));
        return result;
    }
    private static List<List<Object>> encodeRows(List<List<Object>> rows, List<JDBCType> types) {
        return rows.stream().map(row -> {
            List<Object> encoded = new ArrayList<>();
            for (int i = 0; i < row.size(); i++) encoded.add(ParameterCodec.encodedValue(new QueryParameter(types.get(i), row.get(i))));
            return encoded;
        }).toList();
    }
    private static boolean normalExclusion(String code) {
        return "QUERY_TIMEOUT_LIMIT".equals(code) || List.of("SOURCE_EMPTY", "QUERY_OBSERVATION_GAP", "QUERY_METADATA_UNAVAILABLE").contains(code);
    }
    private static String safeMessage(Exception e) {
        if (e instanceof SQLException sql) return "只读数据库操作失败；SQLState=" + sql.getSQLState();
        if (e instanceof IllegalArgumentException) return e.getMessage();
        if (e instanceof ArithmeticException) return "数值转换或字段精度超出范围";
        return "模板求值、类型绑定或资料读取失败（" + e.getClass().getSimpleName() + "）";
    }
}
