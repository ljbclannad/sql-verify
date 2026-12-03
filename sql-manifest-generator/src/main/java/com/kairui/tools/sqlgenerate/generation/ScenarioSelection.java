package com.kairui.tools.sqlgenerate.generation;

import com.kairui.tools.sqlgenerate.support.JsonSupport;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按已有源侧探测证据选择代表输入；本类不读取数据库，不读取目标库或双库比较结果。 */
final class ScenarioSelection {
    record Option(String id, String structure, List<Map<String, Object>> sources) { }
    record Result(Set<String> ids, Map<String, Object> report) { }

    /** 保留所有已生成候选，仅按稳定 ID 排序一次；源侧空结果或失败不参与淘汰。 */
    static Result selectAll(List<Option> options) {
        List<Option> ordered = options.stream().sorted(Comparator.comparing(Option::id)).toList();
        Set<String> selected = new LinkedHashSet<>();
        List<Map<String, Object>> decisions = new ArrayList<>();
        for (Option option : ordered) {
            selected.add(option.id());
            decisions.add(Map.of("id", option.id(), "structureFingerprint", JsonSupport.hash(option.structure()),
                    "status", "SELECTED", "reason", "ALL_CANDIDATES",
                    "sourceDataPriority", sourceRank(option.sources()),
                    "branchEvents", eventKeys(option).stream().sorted().toList(),
                    "dataKinds", kindKeys(option).stream().sorted().toList()));
        }
        return new Result(Set.copyOf(selected), Map.of("limit", "UNLIMITED", "candidateCount", options.size(),
                "selectedCount", selected.size(), "excludedCount", 0, "selectedIds", List.copyOf(selected),
                "candidates", decisions, "strategy", "保留全部候选；源侧命中、空结果、失败和未检查均不淘汰",
                "meaning", "覆盖已生成的有限输入，不声明业务参数或动态路径穷尽；数据库兼容性由验证器检查"));
    }

    /** 2 为确认命中业务数据，1 为未确认，0 为确认空或 COUNT 零值；不把读取失败当作空结果。 */
    static int sourceRank(List<Map<String, Object>> sources) {
        int rank = 0;
        for (var source : sources) {
            if (!(source.get("sourceObservation") instanceof Map<?, ?> observation)) { rank = Math.max(rank, 1); continue; }
            String status = String.valueOf(observation.get("status"));
            if (status.equals("NON_EMPTY") && !"COUNT_ZERO".equals(observation.get("dataStatus"))) return 2;
            if (!status.equals("EMPTY") && !"COUNT_ZERO".equals(observation.get("dataStatus"))) rank = Math.max(rank, 1);
        }
        return sources.isEmpty() ? 1 : rank;
    }

    private static Set<String> eventKeys(Option option) {
        Set<String> result = new LinkedHashSet<>();
        for (var source : option.sources()) if (source.get("xmlEvents") instanceof List<?> events) {
            for (Object raw : events) {
                Map<?, ?> event = (Map<?, ?>) raw; result.add(event.get("path") + ":" + event.get("outcome"));
            }
        }
        return result;
    }

    private static Set<String> kindKeys(Option option) {
        Set<String> result = new LinkedHashSet<>();
        for (var source : option.sources()) if (source.get("samplingEvidence") instanceof Map<?, ?> sample) {
            if (sample.get("basis") != null) result.add("basis:" + sample.get("basis"));
            if (sample.get("collection") != null) result.add("collection:" + sample.get("collection"));
            if (sample.get("page") instanceof Map<?, ?> page && page.get("kind") != null) result.add("page:" + page.get("kind"));
        }
        return result;
    }
}
