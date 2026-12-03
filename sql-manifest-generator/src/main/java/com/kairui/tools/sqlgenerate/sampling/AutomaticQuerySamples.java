package com.kairui.tools.sqlgenerate.sampling;

import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.input.ExtractionCatalog;
import com.kairui.tools.sqlgenerate.parameter.ParameterCodec;
import com.kairui.tools.sqlgenerate.sql.InvalidQueryStructure;
import com.kairui.tools.sqlgenerate.support.SamplingIssue;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlgenerate.template.TemplateEngine;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlquery.QueryParameter;
import org.apache.ibatis.ognl.ASTAnd;
import org.apache.ibatis.ognl.ASTNot;
import org.apache.ibatis.ognl.ASTOr;
import org.apache.ibatis.ognl.Ognl;
import org.apache.ibatis.ognl.Node;

import java.sql.JDBCType;
import java.sql.SQLTimeoutException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** 通用查询采样：从模板条件形成结构种子，按实际 SQL 的参数/列关系取关联样本，再重绑原模板。 */
public final class AutomaticQuerySamples {
    public record Result(List<JSONObject> scenarios, Map<String, Object> evidence, List<String> gaps, List<SamplingIssue> issues) { }
    private static final String PROTOTYPE = "__SQL_SAMPLE_PROTOTYPE__";

    /** 依次准备结构种子、读取真实样本并汇总；各种子的失败独立记录，不终止其余种子。 */
    public static Result generate(ExtractionCatalog.Definition definition, TemplateEngine.Plan plan, GeneratorConfig.Profile profile,
                                  GeneratorConfig config, JdbcSamples samples) throws Exception {
        SamplingRun run = new SamplingRun(definition, plan, profile, config, samples);
        run.prepareSeeds();
        run.sampleSeeds();
        return run.result();
    }

    /** 单次查询采样状态：共享去重集合、读取证据和超时诊断，不跨运行缓存。 */
    private static final class SamplingRun {
        private final ExtractionCatalog.Definition definition;
        private final TemplateEngine.Plan plan;
        private final TemplateEngine.Binder binder;
        private final GeneratorConfig.Profile profile;
        private final GeneratorConfig config;
        private final JdbcSamples samples;
        private final boolean fixed;
        private final List<String> gaps = new ArrayList<>();
        private final List<SamplingIssue> issues = new ArrayList<>();
        private final List<JSONObject> scenarios = new ArrayList<>();
        private final Set<Map<String, Object>> seen = new LinkedHashSet<>();
        private final List<Map<String, Object>> reads = new ArrayList<>();
        private final Set<String> recorded = new LinkedHashSet<>();
        private final List<Map<String, Object>> invalidQueries = new ArrayList<>();
        private List<QuerySeeds.Seed> seeds;
        private Map<String, Object> seedCoverage;

        private SamplingRun(ExtractionCatalog.Definition definition, TemplateEngine.Plan plan, GeneratorConfig.Profile profile,
                            GeneratorConfig config, JdbcSamples samples) {
            this.definition = definition;
            this.plan = plan;
            this.binder = new TemplateEngine.Binder(plan);
            this.profile = profile;
            this.config = config;
            this.samples = samples;
            this.fixed = plan.paths().isEmpty() && !plan.dynamic();
        }

        /** 固定 SQL 使用匹配提取结构的参数路径；重复路径保留每个 JDBC 位置，旧输入按独立位置恢复。 */
        private void prepareSeeds() throws Exception {
            Map<String, Object> prototype = fixed ? Map.of() : prototype(plan, profile);
            if (fixed) {
                List<String> paths = ProjectionParameters.paths(definition, plan.script());
                List<QueryParameter> parameters = paths.stream().map(path -> new QueryParameter(JDBCType.VARCHAR, PROTOTYPE)).toList();
                seeds = List.of(new QuerySeeds.Seed(prototype, new TemplateEngine.Bound(plan.script(), parameters, List.of(), paths)));
                seedCoverage = Map.of("candidateAttempts", 1, "distinctSeeds", 1, "truncated", false, "unobserved", List.of());
            } else {
                var exploration = QuerySeeds.explore(plan, prototype);
                seeds = exploration.seeds(); seedCoverage = exploration.evidence(); gaps.addAll(exploration.gaps());
            }
            if (seedCoverage.get("invalidQueries") instanceof List<?> invalidSeeds) {
                for (Object raw : invalidSeeds) {
                    Map<?, ?> item = (Map<?, ?>) raw;
                    invalidQueries.add(InvalidQueryStructure.evidence((String) item.get("sql"), (String) item.get("reason")));
                    gaps.add("INVALID_SQL_STRUCTURE：" + item.get("reason"));
                }
            }
        }

        /** 保持逐种子的异常边界；失败与超时分别记录，继续处理后续种子。 */
        private void sampleSeeds() {
            for (var seed : seeds) {
                try {
                    sampleSeed(seed);
                } catch (SQLTimeoutException timeout) {
                    issues.add(new SamplingIssue("QUERY_TIMEOUT_LIMIT", "只读数据库操作超时"));
                } catch (Exception error) {
                    gaps.add(error instanceof IllegalArgumentException ? error.getMessage() : "自动只读采样失败（" + error.getClass().getSimpleName() + "），未视为空样本");
                }
            }
        }

        /** 检查种子并识别分页控制参数，只选择能覆盖全部业务参数路径的读取计划。 */
        private void sampleSeed(QuerySeeds.Seed seed) throws Exception {
            TemplateEngine.Bound bound = seed.bound();
            String invalid = InvalidQueryStructure.reason(bound.sql());
            if (invalid != null) {
                invalidQueries.add(InvalidQueryStructure.evidence(bound.sql(), invalid));
                gaps.add("INVALID_SQL_STRUCTURE：" + invalid);
                return;
            }
            if (bound.parameters().isEmpty()) {
                add(scenarios, seen, seed.values(), fixed, List.of(), Map.of("basis", "NO_BOUND_PARAMETERS")); return;
            }
            // 固定 SQL 的 foreach 附加参数已是确定的位置身份；只有重放模板时才需要反推原集合路径。
            if (bound.parameterPaths().stream().anyMatch(path -> path.isEmpty() || !fixed && path.startsWith("__frch_"))) {
                throw new IllegalArgumentException("自动采样无法反推复杂 bind、foreach 索引或歧义别名的原参数");
            }
            QueryPages.Plan pagePlan = QueryPages.plan(bound, samples);
            Set<String> required = new LinkedHashSet<>(bound.parameterPaths());
            if (pagePlan != null) required.removeAll(pagePlan.paths());
            List<QuerySamplingPlan.Read> plans = required.isEmpty()
                    ? List.of(new QuerySamplingPlan.Read("", List.of(), Map.of(), "CONTROL_ONLY")) : QuerySamplingPlan.build(bound, samples);
            boolean mapped = false;
            for (var read : plans) {
                if (!read.paths().keySet().containsAll(required)) continue;
                mapped = true;
                sampleRead(seed, bound, pagePlan, read);
            }
            if (!mapped) gaps.add("实际绑定参数无法在同一可支持的关联作用域中映射到列");
        }

        /** 执行一个关联读取计划，先生成单行及相邻阈值场景，再生成多元素集合场景。 */
        private void sampleRead(QuerySeeds.Seed seed, TemplateEngine.Bound bound, QueryPages.Plan pagePlan,
                                QuerySamplingPlan.Read read) throws Exception {
            var sampled = read.sql().isEmpty() ? new JdbcSamples.RelationalSample(List.of(List.of())) : samples.relationalRows(read);
            List<List<QueryParameter>> rows = sampled.rows(); String fingerprint = JsonSupport.hash(read.sql());
            recordReadEvidence(read, sampled, fingerprint);
            Set<Object> represented = new LinkedHashSet<>();
            Set<List<QueryParameter>> aggregateBoundaries = aggregateBoundaries(read, rows);
            for (List<QueryParameter> row : rows) {
                Map<String, Object> values = mapRowValues(seed, read, row);
                var actual = rebound(binder, values, fixed, bound);
                Set<String> supported = new LinkedHashSet<>(read.paths().keySet());
                if (pagePlan != null) supported.addAll(pagePlan.paths());
                if (!supported.containsAll(actual.parameterPaths())) throw new IllegalArgumentException("重绑后激活了尚未恢复的参数来源");
                // 实际绑定后的结构和参数语义均相同，增加业务记录不会增加兼容性用例。
                if (!represented.add(List.of(actual.sql(), RepresentativeSamples.signature(actual.parameters()))) && !aggregateBoundaries.contains(row)) continue;
                emitRowScenarios(bound, actual, values, read, fingerprint);
            }
            if (!fixed) for (var values : multi(plan, rows, row -> mapRowValues(seed, read, row), binder)) {
                emit(plan, values, false, binder.bind(values), samples, config, scenarios, seen,
                        Map.of("basis", "RELATIONAL_SAMPLE", "queryFingerprint", fingerprint, "scope", read.scope(), "collection", "MULTIPLE"));
            }
        }

        /** 相同辅助查询只记录一次完整读取证据；空样本单独保留。 */
        private void recordReadEvidence(QuerySamplingPlan.Read read, JdbcSamples.RelationalSample sampled, String fingerprint) {
            if (!read.sql().isEmpty() && recorded.add(fingerprint)) reads.add(Map.of("queryFingerprint", fingerprint, "scope", read.scope(),
                    "sampleRows", sampled.rows().size(), "parameterColumns", read.paths().entrySet().stream().map(entry -> Map.of("path", entry.getKey(),
                            "columns", entry.getValue().stream().map(i -> read.cells().get(i).sql()).toList())).toList(),
                    "status", sampled.rows().isEmpty() ? "EMPTY_SAMPLE" : "SAMPLED",
                    "parameterBasis", read.parameterBasis(), "orderBasis", read.orderBasis(),
                    "meaning", "辅助关系查询完整读取后按结构和参数语义选择代表样本；最终查询结果另见 sourceObservation"));
        }

        /** 把真实列值映射回参数路径；集合路径先使用单元素值，不改动原种子。 */
        private Map<String, Object> mapRowValues(QuerySeeds.Seed seed, QuerySamplingPlan.Read read, List<QueryParameter> row) {
            Map<String, Object> values = new LinkedHashMap<>(seed.values());
            for (var entry : read.paths().entrySet()) {
                QueryParameter value = entry.getValue().stream().map(row::get).filter(p -> p.value() != null).findFirst().orElse(row.get(entry.getValue().get(0)));
                values.put(entry.getKey(), isCollection(plan, entry.getKey()) ? List.of(value) : value);
            }
            return values;
        }

        /** 先保存真实样本场景，再补充数值和时间的相邻阈值；分页仍通过 emit 统一处理。 */
        private void emitRowScenarios(TemplateEngine.Bound bound, TemplateEngine.Bound actual, Map<String, Object> values,
                                      QuerySamplingPlan.Read read, String fingerprint) throws Exception {
            emit(plan, values, fixed, actual, samples, config, scenarios, seen,
                    Map.of("basis", read.sql().isEmpty() ? "PAGE_CONTROL" : read.parameterBasis(), "queryFingerprint", fingerprint,
                            "scope", read.scope(), "orderBasis", read.orderBasis(), "collection", "SINGLE_OR_NONE"));
            for (var neighbor : QueryNeighbors.values(actual, values)) {
                emit(plan, neighbor, fixed, rebound(binder, neighbor, fixed, bound), samples, config, scenarios, seen,
                        Map.of("basis", "RELATIONAL_BOUNDARY", "queryFingerprint", fingerprint, "scope", read.scope(),
                                "meaning", "实际数值/时间样本的相邻阈值，最终查询是否命中另行探测"));
            }
        }

        /** 仅在无缺口且所有完整读取均为空时确认源侧为空。 */
        private Result result() {
            boolean sourceEmpty = scenarios.isEmpty() && gaps.isEmpty() && issues.isEmpty() && !reads.isEmpty()
                    && reads.stream().allMatch(read -> "EMPTY_SAMPLE".equals(read.get("status")));
            if (scenarios.isEmpty() && issues.isEmpty() && !sourceEmpty) gaps.add("没有可生成的自动查询样本");
            return new Result(List.copyOf(scenarios), Map.of("seedAttempts", seedCoverage.get("candidateAttempts"), "seedCoverage", seedCoverage,
                    "scenarioCount", scenarios.size(), "reads", reads, "verification", "NOT_EXECUTED", "invalidQueries", invalidQueries,
                    "sourceDataStatus", sourceEmpty ? "EMPTY" : "NOT_CONFIRMED_EMPTY",
                    "sampling", "参数列、关联固定条件、分组与分页边界由 SQL 和源侧数据恢复；控制值来自模板有限域"), gaps.stream().distinct().toList(), List.copyOf(issues));
        }

    }

    /** 新增页面仍只改变原输入参数，不改业务 SQL、投影或排序。 */
    private static void emit(TemplateEngine.Plan plan, Map<String, Object> values, boolean fixed, TemplateEngine.Bound bound,
                             JdbcSamples samples, GeneratorConfig config, List<JSONObject> scenes, Set<Map<String, Object>> seen,
                             Map<String, Object> evidence) throws Exception {
        QueryPages.Plan pages = QueryPages.plan(bound, samples);
        if (pages == null) { add(scenes, seen, values, fixed, bound.parameterPaths(), evidence); return; }
        for (var page : QueryPages.pages(pages, bound, samples, 3)) {
            Map<String, Object> paged = new LinkedHashMap<>(values); paged.putAll(page.values());
            Map<String, Object> origin = new LinkedHashMap<>(evidence); origin.put("page", page.evidence());
            add(scenes, seen, paged, fixed, bound.parameterPaths(), origin);
        }
    }
    private static TemplateEngine.Bound rebound(TemplateEngine.Binder binder, Map<String, Object> values, boolean fixed,
                                                TemplateEngine.Bound original) throws Exception {
        if (!fixed) return binder.bind(values);
        return new TemplateEngine.Bound(original.sql(), original.parameterPaths().stream().map(path -> (QueryParameter) values.get(path)).toList(),
                original.events(), original.parameterPaths());
    }

    /** 种子只用于确定结构，绝不作为真实字段值输出；类型与条件常量来自模板和已有声明，不按参数名字猜业务。 */
    static Map<String, Object> prototype(TemplateEngine.Plan plan, GeneratorConfig.Profile profile) throws Exception {
        Set<String> paths = new LinkedHashSet<>(); paths.addAll(plan.paths()); paths.addAll(plan.conditionPaths()); paths.addAll(plan.collections());
        paths.removeAll(plan.foreachAliases().keySet()); paths.removeAll(plan.bindInputs().keySet());
        paths = paths.stream().map(TemplateEngine::rootPath).collect(LinkedHashSet::new, Set::add, Set::addAll);
        Set<String> all = new LinkedHashSet<>(paths); paths.removeIf(path -> all.stream().anyMatch(other -> other.startsWith(path + ".")));
        Set<String> booleanPaths = new LinkedHashSet<>();
        for (var control : plan.controls()) if (control.kind().equals("IF") || control.kind().equals("WHEN")) {
            booleans((Node) Ognl.parseExpression(control.expression()), booleanPaths, true);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (String path : paths) {
            List<QueryParameter> constants = plan.constants().entrySet().stream().filter(e -> TemplateEngine.rootPath(e.getKey()).equals(path))
                    .flatMap(e -> e.getValue().stream()).toList();
            JDBCType type = profile.parameterTypes().getOrDefault(path, booleanPaths.contains(path) ? JDBCType.BOOLEAN
                    : constants.isEmpty() ? JDBCType.VARCHAR : constants.get(0).jdbcType());
            Object value = switch (type) {
                case BOOLEAN -> false; case INTEGER -> 0; case BIGINT -> 0L; case DECIMAL -> BigDecimal.ZERO;
                case DATE -> LocalDate.of(2000,1,1); case TIME -> LocalTime.NOON;
                case TIMESTAMP -> LocalDateTime.of(2000,1,1,12,0);
                // 空串常量只能代表一个条件取值；非空结构原型必须存在，随后由真实列样本替换。
                default -> constants.stream().map(QueryParameter::value).filter(v -> v instanceof String text && StrUtil.isNotBlank(text))
                        .findFirst().orElse(PROTOTYPE);
            };
            QueryParameter parameter = new QueryParameter(type, value);
            result.put(path.equals("_parameter") ? "$value" : path, isCollection(plan, path) ? List.of(parameter) : parameter);
        }
        return result;
    }
    private static void booleans(Node node, Set<String> paths, boolean booleanContext) {
        if (booleanContext && node.toString().matches("[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*")) paths.add(TemplateEngine.rootPath(node.toString()));
        boolean childContext = node instanceof ASTNot || node instanceof ASTAnd || node instanceof ASTOr;
        for (int i = 0; i < node.jjtGetNumChildren(); i++) booleans(node.jjtGetChild(i), paths, childContext);
    }
    private static boolean isCollection(TemplateEngine.Plan plan, String path) {
        return plan.collections().stream().map(TemplateEngine::rootPath).anyMatch(path::equals);
    }

    /** 聚合阈值保留真实最小/最大值所在整行，维持相邻边界覆盖且不拆散关联参数。 */
    private static Set<List<QueryParameter>> aggregateBoundaries(QuerySamplingPlan.Read read, List<List<QueryParameter>> rows) {
        Set<List<QueryParameter>> result = new LinkedHashSet<>();
        for (int index = 0; index < read.cells().size(); index++) {
            if (!read.cells().get(index).sql().matches("(?is)(COUNT|SUM|AVG|MIN|MAX)\\(.*")) continue;
            List<QueryParameter> minimum = null, maximum = null;
            for (List<QueryParameter> row : rows) {
                if (row.get(index).value() == null) continue;
                if (minimum == null || compare(row.get(index).value(), minimum.get(index).value()) < 0) minimum = row;
                if (maximum == null || compare(row.get(index).value(), maximum.get(index).value()) > 0) maximum = row;
            }
            if (minimum != null) result.add(minimum);
            if (maximum != null) result.add(maximum);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static int compare(Object first, Object second) {
        if (first instanceof Number && second instanceof Number) return new BigDecimal(first.toString()).compareTo(new BigDecimal(second.toString()));
        return ((Comparable<Object>) first).compareTo(second);
    }

    /** 为每种实际结构与参数语义寻找真实不同值对；首个上下文只有一行时继续搜索后续上下文。 */
    private static List<Map<String, Object>> multi(TemplateEngine.Plan plan, List<List<QueryParameter>> rows,
                                                   Function<List<QueryParameter>, Map<String, Object>> mapper,
                                                   TemplateEngine.Binder binder) throws Exception {
        List<Map<String, Object>> result = new ArrayList<>();
        for (String raw : plan.collections()) {
            String path = TemplateEngine.rootPath(raw);
            Map<Object, Map<Map<String, Object>, Object>> firstMembers = new LinkedHashMap<>();
            Set<Object> completed = new LinkedHashSet<>();
            for (List<QueryParameter> row : rows) {
                Map<String, Object> values = mapper.apply(row);
                if (!(values.get(path) instanceof List<?> members) || members.isEmpty()) continue;
                var bound = binder.bind(values);
                Object semantic = List.of(bound.sql(), RepresentativeSamples.signature(bound.parameters()));
                if (completed.contains(semantic)) continue;
                Map<String, Object> context = new LinkedHashMap<>(values); context.remove(path);
                Object first = firstMembers.computeIfAbsent(semantic, ignored -> new LinkedHashMap<>()).putIfAbsent(context, members.get(0));
                if (first == null || first.equals(members.get(0))) continue;
                values.put(path, List.of(first, members.get(0)));
                result.add(values);
                completed.add(semantic);
                firstMembers.remove(semantic);
            }
        }
        return result;
    }
    private static void add(List<JSONObject> scenes, Set<Map<String, Object>> seen, Map<String, Object> values, boolean fixed,
                            Object rawPaths, Map<String, Object> evidence) {
        if (!seen.add(values)) return;
        JSONObject scene = new JSONObject(); scene.put("name", "auto-" + (scenes.size() + 1)); scene.put("samplingEvidence", evidence);
        if (fixed) {
            @SuppressWarnings("unchecked") List<String> paths = (List<String>) rawPaths;
            scene.put("parameters", paths.stream().map(path -> ParameterCodec.encode((QueryParameter) values.get(path))).toList());
        } else {
            JSONObject encoded = new JSONObject();
            for (var entry : values.entrySet()) encoded.put(entry.getKey(), entry.getValue() instanceof List<?> list
                    ? list.stream().map(p -> ParameterCodec.encode((QueryParameter) p)).toList() : ParameterCodec.encode((QueryParameter) entry.getValue()));
            scene.put("values", encoded); scene.put("expand", false);
        }
        scenes.add(scene);
    }
}
