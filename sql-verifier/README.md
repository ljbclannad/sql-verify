# SQL 验证器

验证器把清单中的每条 SQL 和固定参数交给指定数据库执行；默认双库模式分别执行源库与目标库，单库模式执行一个数据源，生成 `verification.json` 和 `verification.csv`。查询与受控 DML 共用入口，不依赖业务源码、Mapper、DTO、MyBatis 或 Spring。

## 安装与运行

运行需要 Java 17。独立 ZIP / TAR.GZ 自带运行依赖及 MySQL Connector/J；额外 JDBC 驱动及依赖放入 `drivers/`，不递归加载，也不应混放同一驱动的多个版本。

```bash
./gradlew :sql-verifier:distZip :sql-verifier:distTar
./gradlew :sql-verifier:installDist
```

归档在 `build/distributions/`，安装目录在 `build/install/sql-verifier/`。在解压包根目录执行：

```bash
./bin/sql-verifier --config config/verifier/verification.json
```

Windows 使用 `bin\sql-verifier.bat --config config\verifier\verification.json`。脚本优先使用 `JAVA_HOME`，否则使用 `PATH` 中的 Java。

源码用户从仓库根目录运行：

```bash
./gradlew :sql-verifier:verify -PsqlVerifyConfig=config/local/verification.json
```

也接受 `--args='--config ...'`，与 `-PsqlVerifyConfig` 二选一。根目录 `./gradlew run` 是提取器入口。

## 查询配置

双库查询配置只接受 `queries`、`output`、`datasources` 三个顶层参数。所有输入条目均进入验证，不再提供 ID 筛选、并发、行数、比较声明、预算等配置；旧参数会明确报错，不会被静默忽略。单库查询使用下文的独立配置。

```json
{
  "queries": "querys.json",
  "output": "../../build/sql-verification",
  "datasources": {
    "source": {
      "driverClassName": "com.mysql.cj.jdbc.Driver",
      "jdbcUrl": "jdbc:mysql://localhost:3306/source_test",
      "username": "readonly",
      "passwordEnv": "SQL_SOURCE_PASSWORD"
    },
    "target": {
      "driverClassName": "com.mysql.cj.jdbc.Driver",
      "jdbcUrl": "jdbc:mysql://localhost:3307/target_test",
      "username": "readonly",
      "passwordEnv": "SQL_TARGET_PASSWORD"
    }
  }
}
```

命令行路径相对于调用目录；JSON 内 `queries/dmlCases/output/passwordFile` 相对于配置文件目录。凭据使用环境变量或 `passwordFile`，每侧二选一；禁止明文 `password` 或 URL 内凭据。密码文件仅移除末尾一个换行，不能为空。

查询清单示例：

```json
{
  "queries": [
    {
      "id": "example.echo",
      "sql": "SELECT ? AS value",
      "parameters": [{"jdbcType": "VARCHAR", "value": "示例"}]
    }
  ]
}
```

参数数组按顺序绑定 `?`，无参数可省略。生成器输出的 `querys.json` 可直接使用。详见[清单契约](../sql-query-contract/README.md)及[公开配置](../config/verifier/README.md)。

生成器使用 `1=0` 替换无法恢复参数的条件时，查询携带可选 `parameterFallback`，包括原 SQL、原因、原条件与参数位置。验证器继续执行改写后的 SQL；单库和双库 JSON 均保留该字段及 `verificationScope`，CSV 增加“原始SQL”“条件替换说明(JSON)”“验证范围”。运行结果仍按实际执行是否成功判断；双库最终比较固定为 `INCONCLUSIVE`，即使改写后结果相同，也不表示原条件或原查询数据结果兼容。被保留的投影函数、表和字段若不兼容，数据库错误仍正常记录。

输入或生成问题通过清单内 `generationIssues` 保留原始 ID、SQL 和原因；这些条目不会执行，也不进入 JSON/CSV 执行报告；仍计入运行状态及退出码，生成原因查看生成器 `error.json`。参数完整的查询即使源库报错或返回空结果，也保留两侧验证路径。源库普通 SQL 错误不阻止目标库尝试；连接已经不可用时明确记录未执行原因。

## 单库查询

单库模式使用 `mode: "single"`、`queries`、`output`、`datasource`，不需要源库，也不进行结果比较。参考[单库配置](../config/verifier/verification.single.example.json)：

```json
{
  "mode": "single",
  "queries": "querys.json",
  "output": "../../build/sql-verification",
  "datasource": {
    "driverClassName": "com.mysql.cj.jdbc.Driver",
    "jdbcUrl": "jdbc:mysql://localhost:3306/test_database",
    "username": "readonly",
    "passwordEnv": "SQL_VERIFY_PASSWORD"
  }
}
```

全部输入条目都会处理，仍拒绝 `queryIds`、预算、行数、并发和比较声明等旧参数，也不能与 `datasources` 或 DML 混用。空结果或截断的成功查询按执行成功记录；参数缺失、驱动或连接失败以及 SQL 执行错误均为失败。

JSON 使用 `mode: "SINGLE_QUERY"`，每条查询的唯一执行证据放在 `execution`。CSV 类型为“单库查询”，实际数据源的状态、结果和错误放在“目标库”列；“源库”列显示不适用，不据此产生失败。单库和双库使用相同启动脚本及离线 CSV 转换入口。

## 报告与退出码

每轮在 `output` 下创建独立目录，正常收尾仅包含两份文件：

- `verification.json`：实际执行条目的结构化证据，包括 SQL、参数、两侧结果、错误阶段、SQLState、错误码及比较信息。
- `verification.csv`：已执行条目的中文明细，失败优先，可用 Excel 打开；SQL 和两侧执行报错紧跟运行结果列。

JSON 和 CSV 都只展示至少一侧真正进入 SQL 执行的条目：查询成功或错误阶段为 `EXECUTE/READ` 可进入报告；两侧均停在输入、连接、准备或绑定阶段时排除。单库按唯一执行侧判断。DML 以主写入 SQL 的 `dmlAttempted` 为准，仅回查、预检或被禁止的 DELETE 不计执行；旧报告仅在成功状态或明确执行耗时证据支持时纳入。某一侧已执行时，另一侧的错误和未执行原因仍完整保留。

两份报告均按失败组、成功组排序，组内保持原落盘顺序，`sequence` 身份不重编。`reportScope` 为 `EXECUTED_ONLY`，`execution.resultOrder` 为 `FAILURES_FIRST`。查询 `summary` 包含 `reportedQueries/successfulQueries/failedQueries`、侧结果次数及双库比较统计；DML 使用 `reportedCases/passed/failed`。统计只覆盖公开条目，输入或生成失败不加入执行统计；它们仍影响 CLI 状态与退出码，零条执行的空报告不能视为整轮成功。

CSV 使用 UTF-8 BOM、CRLF 和标准 CSV 双引号转义，保留逗号、引号、多行 SQL 及参数。以公式字符或危险控制字符开头的文本添加单引号前缀，避免 Excel 将其作为公式；JSON 保留脱敏后的原文。CSV 不截断长字段；Excel 自身的单元格长度限制可能影响展示，此时读取 JSON。

双库“运行结果”在源、目标两侧均为 `SUCCESS` 时为成功，已入报告的条目任一侧失败或未执行均为失败；单库仅依据实际执行侧判定。空结果 `[]`、显式 `null`、未记录结果分别展示；查询结果差异不会混入运行成功与否，而在“比较结论”独立展示。DML 前置条件、影响行数及数据断言、总体验证结论也必须通过；回滚、恢复或清理未确认，以及连接关闭错误，也会记为失败。

查询默认比较完整行、忽略顺序并保留重复次数。`MATCH/DIFFERENT/INCONCLUSIVE` 分别表示一致、差异和无法判定。前缀、分页或未确认范围的相同行不能证明全量一致；双侧为空也不自动证明业务正确。JSON 保留读取范围和比较原因；不提供按 ID 声明顺序、稳定范围或预期空结果的配置。

内部临时日志逐条同步落盘并流式汇总；正常或受控失败收尾时清理，不作为交付文件。强制终止进程不保证清理完成。CSV 按条目流式读取正式 JSON，转换失败保留 JSON 和已有 CSV。没有 HTML、XLSX 或页面资源。

| 退出码 | 含义 |
| --- | --- |
| `0` | 非空查询清单的所需各侧全部执行成功且报告生成成功；DML 全部验证通过并完成清理 |
| `2` | 查询存在失败、未执行、输入错误或空清单；DML 存在未通过用例且正常收尾 |
| `1` | 配置、清单级输入、调度、DML 清理、写盘或 CSV 生成失败 |

报告隐藏已配置密码，但仍含 SQL、参数及数据，应按业务数据要求保管。

## 执行保护

覆盖全部 SQL 不等于取消执行保护。内部保留查询超时、受限结果读取、只读预检与初次建连失败后的停用规则，不开放为顶层参数。查询默认每侧读取 30 行并探测下一行，执行超时 30 秒、结果字节保护 5 MiB；数据源默认连接超时 10 秒、读取超时 30 秒。具体驱动超时效果可能不同。

查询只接受检查通过的单条 SELECT 或查询型 WITH。写入、锁定、多语句、未展开模板等保留明确失败原因。工作线程分别持有两侧连接，结果比较后逐条落盘。运行期 SQLState `08` 连接失效只影响该线程的对应会话，当前查询失败不重试，下一条新查询前由所属线程按原只读及超时设置重建一次。重建失败时该查询记录连接错误，后续新查询仍可各尝试一次；其他健康线程继续执行。环境证据保留 `reconnections` 的触发查询、前次错误及重建状态。初次建连失败仍按整侧不可用处理；工具不提供跨库一致性快照。行数保护不保证减少数据库扫描成本。

## 受控 DML

配置只把 `queries` 替换为 `dmlCases`，其余仍为 `output/datasources`。参考 [DML 配置](../config/verifier/verification.dml.example.json)及[用例示例](../examples/verifier/dml-cases.design.json)。不再接受 `allowedTables/caseIds/concurrency` 等顶层配置；有效用例经严格 SQL 校验后推导作用表，JSON 的 `tables` 记录本轮解析出的表名；执行时仍按实际 catalog/schema/table 核对写入与回查是同一张表。

每侧每例使用新连接，按“前置回查 → 写入 → 后置回查 → 回滚 → 恢复检查 → 关闭”执行，成功和失败都回滚，不提交。回查需定义完整前后数据和列类型。仅支持受控 INSERT/UPDATE，DELETE 和不支持的写法影响运行退出码，但未执行主 SQL 的条目不进入执行报告。

支持显式列名单行 INSERT、主键/唯一键等值定位 UPDATE、受控单列唯一键 IN UPDATE。禁止任意函数、多语句和范围不明的写入；回查必须覆盖完整定位键及写入列，不带额外业务过滤。元数据需确认事务能力、唯一键、触发器与外键级联等条件。MySQL 协议下必须明确识别受支持事务引擎；YashanDB 另核验服务端会话状态。

普通 SQL 错误且清理确认后可继续；回滚、恢复或清理未确认时停止后续写入，并给出原因。仅事务恢复已确认后的关闭通信错误可允许后续用例继续，当前用例仍失败。自增、序列及外部副作用不保证回滚恢复。

## 离线转换

```bash
./bin/sql-verifier --report reports/queries/<本轮目录>/verification.json
```

`--report` 按当前规则原位规范化已有 JSON（过滤未执行条目、失败优先、重算执行统计），再重建同目录 `verification.csv`；保留原执行时间与逐条 SQL 证据，不读取配置或连接数据库。与 `--config` 二选一；返回 0 仅代表转换成功，不改变原数据库结论。可用[人工查询报告](../examples/verifier/reports/query/verification.json)或[人工 DML 报告](../examples/verifier/reports/dml/verification.json)练习转换，它们不是真实环境验证记录。
