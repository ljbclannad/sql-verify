# 验证配置示例

验证器支持双库及单库查询，全量处理输入清单。双库查询配置只接受 `queries`、`output`、`datasources`；DML 配置只接受 `dmlCases`、`output`、`datasources`。单库查询使用 `mode: single`、`queries`、`output`、`datasource`。ID 筛选、行数、并发和比较等顶层配置均已移除，传入会报配置错误。

| 用途 | 配置 | 输入 |
| --- | --- | --- |
| 单库查询执行 | [verification.single.example.json](verification.single.example.json) | [queries.basic.json](../../examples/verifier/queries.basic.json) |
| 查询执行与比较 | [verification.example.json](verification.example.json) | [queries.basic.json](../../examples/verifier/queries.basic.json) |
| 受控写入验证 | [verification.dml.example.json](verification.dml.example.json) | [dml-cases.design.json](../../examples/verifier/dml-cases.design.json) |
| 统一流程查询配置 | `pipeline.verification.example.json`（仅完整源码提供） | 由入口替换为本轮 `querys.json` |

基本查询示例包含故意失败的 `smoke.error`，用于展示两侧错误，预期退出码 2。DML 示例需要自行准备表和数据；DELETE 不执行并影响整轮退出码，但不进入执行报告；其他有效 INSERT / UPDATE 继续处理。

将模板复制到 `config/local/` 后修改两侧数据源。相对路径以配置目录为基准；密码使用 `passwordEnv` 或 `passwordFile`，每侧二选一。源码运行：

```bash
./gradlew :sql-verifier:verify -PsqlVerifyConfig=config/local/verification.json
```

运行包中使用 `bin/sql-verifier --config config/verifier/verification.json`；Windows 使用对应 `.bat`。每轮仅输出 `verification.json` 和 `verification.csv`，后者可用 Excel 打开。仅至少一侧已执行的条目进入报告，失败优先；保留条目中任一侧失败或未执行，运行结果均为失败，查询比较结论独立保留。

可以复制[人工查询报告](../../examples/verifier/reports/query/verification.json)或[人工 DML 报告](../../examples/verifier/reports/dml/verification.json)到自己的目录，再运行 `bin/sql-verifier --report <复制后的verification.json>` 离线规范化 JSON 并重建 CSV。此操作不连接数据库，退出码 0 仅表示报告转换成功，不代表原数据库验证通过。

固定执行保护、参数类型、DML 恢复规则及退出码见[验证器说明](../../sql-verifier/README.md)。

单库模式仅核对一个数据库的查询执行，CSV 按该侧执行状态判断成功或失败，不进行双侧比较，不支持 DML。
