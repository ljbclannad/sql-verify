package com.kairui.tools.sqlexport.adaptation;

import java.util.List;
import java.util.Map;

/** 由运行 classpath 自动发现的业务适配器；离线改写 SQL，不执行 SQL 或启动应用。 */
public interface SqlExtractionAdapter {
    boolean supports(String definitionId);

    /** 返回排除原因，null 表示继续提取；模板可能为空或尚未展开。 */
    String exclusionReason(String definitionId, String sql);

    /** 返回实际表名变化、方言规则及新问号对应的原问号序号；参数身份为空表示顺序不变。 */
    Rewrite rewrite(String sql);

    record Rewrite(String sql, Map<String, String> tableNames, List<String> dialectRules,
                   List<Integer> parameterOrder) {
        public Rewrite(String sql, Map<String, String> tableNames) {
            this(sql, tableNames, List.of(), null);
        }
    }
}
