package com.kairui.tools.sqlverify.report;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONWriter;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

/** 两遍流式写出失败组、成功组，保持组内落盘顺序，不把整轮结果载入内存。 */
final class ExecutedReportProjection {
    interface Source { void read(ReportJsonStream.EntryConsumer consumer) throws IOException; }

    static void write(Path temporary, Map<String, Object> metadata, String arrayName, Source source) throws IOException {
        boolean dml = "cases".equals(arrayName);
        boolean single = "SINGLE_QUERY".equals(metadata.get("mode"));
        ReportEntries.Statistics statistics = new ReportEntries.Statistics(dml, single);
        Map<String, Object> fields = new LinkedHashMap<>(metadata);
        fields.remove(arrayName);
        fields.remove("summary");
        fields.remove("selectedCases");
        fields.put("reportScope", "EXECUTED_ONLY");
        Map<String, Object> execution = new LinkedHashMap<>();
        ReportEntries.map(fields.get("execution")).forEach((key, value) -> execution.put(String.valueOf(key), value));
        execution.put("resultOrder", "FAILURES_FIRST");
        fields.put("execution", execution);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
             BufferedWriter writer = new BufferedWriter(Channels.newWriter(channel, StandardCharsets.UTF_8))) {
            writer.write("{\n");
            for (var field : fields.entrySet()) {
                writer.write(json(field.getKey())); writer.write(':'); writer.write(json(field.getValue())); writer.write(",\n");
            }
            writer.write("\"" + arrayName + "\":[\n");
            boolean[] first = {true};
            for (boolean successGroup : new boolean[] {false, true}) {
                source.read(entry -> {
                    if (!ReportEntries.included(entry, dml, single) || ReportEntries.successful(entry, dml, single) != successGroup) return;
                    if (!first[0]) writer.write(",\n");
                    writer.write(json(entry)); first[0] = false;
                    statistics.add(entry);
                });
            }
            writer.write("\n],\n\"summary\":"); writer.write(json(statistics.values())); writer.write("\n}\n");
            writer.flush(); channel.force(true);
        }
    }

    private static String json(Object value) {
        return JSON.toJSONString(value, JSONWriter.Feature.WriteMapNullValue, JSONWriter.Feature.WriteBigDecimalAsPlain);
    }

    private ExecutedReportProjection() { }
}
