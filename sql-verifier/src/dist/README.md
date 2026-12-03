# SQL 验证器运行包

需要 Java 17。运行包自带验证器依赖和 MySQL JDBC 驱动，无需 Gradle 或业务工程。脚本优先使用 `JAVA_HOME`，否则使用 `PATH` 中的 Java。额外驱动及依赖放入 `drivers/`，不递归加载。

## 准备配置

复制[双库查询配置](../../../config/verifier/verification.example.json)、[单库查询配置](../../../config/verifier/verification.single.example.json)或[DML 配置](../../../config/verifier/verification.dml.example.json)，替换 JDBC 地址、用户名及密码环境变量。双库查询仅接受 `queries/output/datasources`，DML 仅接受 `dmlCases/output/datasources`。单库查询使用 `mode: "single"` 加 `queries/output/datasource`。旧筛选、预算、并发和比较配置不再接受。

```json
{
  "queries": "../../examples/verifier/queries.basic.json",
  "output": "../../reports/queries",
  "datasources": {
    "source": {"driverClassName": "com.mysql.cj.jdbc.Driver", "jdbcUrl": "jdbc:mysql://localhost:3306/source_test", "username": "readonly", "passwordEnv": "SQL_SOURCE_PASSWORD"},
    "target": {"driverClassName": "com.mysql.cj.jdbc.Driver", "jdbcUrl": "jdbc:mysql://localhost:3307/target_test", "username": "readonly", "passwordEnv": "SQL_TARGET_PASSWORD"}
  }
}
```

在启动环境设置两侧密码，或用 `passwordFile` 替换 `passwordEnv`，每侧二选一。禁止在 JSON 或 JDBC URL 写明文密码。JSON 内文件路径相对于配置目录；命令行路径相对于调用目录。

单库只需配置一个数据源，不能与 DML 或 `datasources` 混用：

```json
{
  "mode": "single",
  "queries": "../../examples/verifier/queries.basic.json",
  "output": "../../reports/queries",
  "datasource": {"driverClassName": "com.mysql.cj.jdbc.Driver", "jdbcUrl": "jdbc:mysql://localhost:3306/test_database", "username": "readonly", "passwordEnv": "SQL_VERIFY_PASSWORD"}
}
```

## 运行与查看

macOS / Linux：

```bash
./bin/sql-verifier --config config/verifier/verification.json
```

Windows：

```powershell
.\bin\sql-verifier.bat --config config\verifier\verification.json
```

每轮独立目录仅输出 `verification.json` 和 `verification.csv`。JSON 和 CSV 仅含至少一侧实际执行的条目，失败组优先、组内保持原顺序。CSV 将 SQL、两侧执行报错放在运行结果之后，并保留两侧状态与结果、参数、错误阶段、SQLState、错误码和比较结论，用 Excel 打开即可。CSV 使用 UTF-8 BOM，保留引号、逗号及多行字段；危险公式文本添加单引号前缀，原文保留在 JSON。Excel 自身可能限制长单元格展示，完整证据以 JSON 为准。

查询可携带 `parameterFallback` 描述无法恢复参数而替换为 `1=0` 的条件。验证器执行改写后的 SQL，JSON 保留原 SQL 和替换证据；CSV 增加“原始SQL”“条件替换说明(JSON)”“验证范围”。这种查询的双库比较为 `INCONCLUSIVE`，不把改写后的结果一致视为原条件和数据结果兼容，执行失败仍按实际错误记录。

查询运行期连接失效只影响对应工作线程；失败 SQL 不重试，下一条新查询前重建一次只读连接。重建失败保留该条连接错误，后续新查询可再次尝试，健康线程继续执行；环境中 `reconnections` 记录过程。初次建连失败仍停用整侧。该规则不适用于受控 DML 事务。

双库源、目标两侧均执行成功才算运行成功；任一失败或未执行均失败。单库仅依据实际执行侧判断，CSV 的“目标库”列显示该数据源结果，“源库”列为不适用；JSON 使用 `SINGLE_QUERY` 模式及条目 `execution` 字段，不进行比较。查询的结果比较独立展示，差异不等于 SQL 执行失败。DML 还要求前置条件、影响行数及数据断言、总体验证结论均通过。生成缺口和输入错误不进入执行报告，仍影响运行退出码；生成原因查看生成器 error.json。源库普通 SQL 错误或空结果不跳过目标库；连接已不可用时记为未执行。

| 退出码 | 含义 |
| --- | --- |
| `0` | 非空查询所需各侧均执行成功且 CSV 生成成功；DML 全部通过并完成清理 |
| `2` | 有失败、未执行、输入问题或空清单；DML 未全部通过且正常收尾 |
| `1` | 配置、调度、DML 清理、写盘或 CSV 生成失败 |

覆盖全部输入仍保留内部查询超时、结果读取和只读保护，不提供相关顶层参数。结果读取只保留受限行数，因此比较必须结合 JSON 中的完整性标志判断；不能用前缀相同证明全量一致。临时日志在正常或受控失败收尾清理，不属于交付产物。

## 受控 DML

输入用 `dmlCases` 替代 `queries`，使用[写入用例示例](../../../examples/verifier/dml-cases.design.json)中的结构。两库需自行准备所需表与基准数据，工具不建表或初始化数据。

仅受控 INSERT/UPDATE 可执行；DELETE 和其他未执行主 SQL 的条目不进入报告，仍影响运行退出码。每侧每例使用新连接，前置回查、执行写入、后置回查，然后回滚、恢复检查和关闭连接，不提交。SQL 解析及元数据检查限制写入范围。回滚、恢复或清理未确认时停止后续写入，连接关闭错误也不能记为成功。自增、序列及外部副作用不保证恢复。

## 离线 CSV 转换

```bash
./bin/sql-verifier --report reports/queries/<本轮目录>/verification.json
```

离线模式不连接数据库，先原位规范化 JSON 为仅执行、失败优先的报告，重算执行统计，再写入同目录 `verification.csv`。原执行时间和逐条 SQL 证据保持不变；JSON 规范化失败保留原文件，CSV 转换失败保留已有 CSV。没有 HTML、XLSX 或页面资源。可用[人工查询报告](../../../examples/verifier/reports/query/verification.json)或[人工 DML 报告](../../../examples/verifier/reports/dml/verification.json)练习，它们不是真实数据库验证记录。

报告隐藏配置密码，但仍含 SQL、参数与数据，应按业务要求保管。

报告以 `reportScope: EXECUTED_ONLY` 和 `execution.resultOrder: FAILURES_FIRST` 标记范围及排序。仅 PREPARE/BIND/CONNECT 失败而无任一侧实际执行的查询不展示；已有一侧执行的条目保留另一侧全部错误。DML 依据主 SQL 执行证据，不把前置回查当作写入执行。summary 只统计展示条目，空报告不代表运行成功。
