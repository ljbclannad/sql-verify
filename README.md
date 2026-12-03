# SQL Tool

SQL Tool 用于数据库迁移或替换时的 SQL 核查：从 MyBatis / MyBatis-Plus 项目提取 SQL，准备固定参数，再让源库和目标库执行同一份输入。工具可以独立运行，也可以由统一入口串联。

```text
业务项目 → 提取器 → sql.json → 生成器 → querys.json / dml-case.json → 双库验证器
                                  ↑                                  ↓
                         显式参数或源库只读采样              verification.json / verification.csv
```

生成器逐条处理输入中的 SQL 定义及已提取的条件变体，不按数量、次数、场景配额或累计采样字节预算跳过。自动采样为各 SQL 结构和条件场景寻找代表性参数，显式场景完整保留，不把全量 SQL 覆盖扩展为数据库记录的逐行枚举。参数完整的查询即使源库报错或返回空结果也保留。SELECT 表达式支持同作用域列采样，并按提取的参数身份复用重复绑定。参数仍无法恢复时，对可确认的 WHERE、HAVING 或 JOIN ON 条件使用 `1=0` 兜底，保留查询主体并执行；清单及报告记录原 SQL 和替换明细。非条件位置缺参数、无法安全解析等剩余缺口写入 `error.json`，不进入执行报告。

验证器全量处理清单，支持双库验证及单库查询检查。JSON 和 CSV 仅展示至少一侧已执行的用例，失败排在成功之前；输入、生成失败以及两侧均未执行的条目不展示。已展示条目中任一侧失败或未执行，运行结果为失败。查询的结果比较结论独立记录：两侧执行成功并不表示数据相同，空结果执行成功也不表示有足够数据证明内容兼容。

## 先选择使用方式

| 目标 | 工具与产物 |
| --- | --- |
| 盘点项目 SQL | 提取器：SQL 模板、条件变体、来源和提取诊断 |
| 已有提取结果，需要补齐参数 | 生成器：`querys.json`、`dml-case.json`，有失败时另有 `error.json` |
| 已有固定 SQL 和参数，验证两个库 | 验证器：`verification.json`、`verification.csv` |
| 完整核对业务项目 | 统一入口：本轮提取、生成、验证文件及 `pipeline.json` 汇总 |

提取器不连接数据库，不启动完整 Spring 应用；生成器只读采样，不执行写入；验证器无需业务源码或 MyBatis。受控 DML 支持单表 INSERT / UPDATE，每侧独立事务、检查前后预期、回滚并核对恢复。DELETE 明确记录为未执行。

提取器通过业务适配器同步处理模板、顶层 SQL 和条件变体。AIMB 接入除固定表名映射外，还应用已启用的 MySQL 函数与排序转换，并补齐保留字标识符引用；具体规则见[提取器说明](sql-extractor/README.md#表名保留字与方言处理)。转换后的 SQL 仍须通过真实数据库验证。

动态 XML 展开后，提取器和生成器都会跳过 `SELECT` 顶层 `WHERE` 中的空 `AND ()`，保留其余筛选条件和绑定参数。

## 先试用离线示例

源码运行需要 JDK 17，统一脚本需要 Python 3.9 或以上。使用仓库 Gradle Wrapper，首次构建需要下载依赖。以下命令在仓库根目录执行；Windows 使用 `gradlew.bat`。

```bash
./gradlew run -PsqlExportConfig=config/extractor/demo.json
./gradlew :sql-manifest-generator:run --args='--config config/generator.offline.json'
```

两个命令使用各自的演示输入。提取结果在 `build/sql-export/`；生成结果在 `sql-manifest-generator/build/sql-generated/run-*/`。离线生成器使用输入定义中明确提供的参数，不连接两库验证。

## 从业务项目运行完整流程

### 1. 准备配置

复制并修改下列模板，本地配置建议存放在 `config/local/`。JSON 中相对路径以该 JSON 所在目录为基准；生成器模块模板复制到根配置目录后，要重新核对输入输出路径。

| 用途 | 模板 | 建议本地文件 |
| --- | --- | --- |
| 提取 | [pipeline.extractor.example.json](config/extractor/pipeline.extractor.example.json) | `config/local/extraction.json` |
| 生成 | [pipeline.generator.example.json](sql-manifest-generator/config/pipeline.generator.example.json) | `config/local/generation.json` |
| 查询验证 | [pipeline.verification.example.json](config/verifier/pipeline.verification.example.json) | `config/local/verification.json` |
| 流程 | [pipeline.example.json](config/pipeline/pipeline.example.json) | `config/local/pipeline.json` |

提取配置指定自己的业务项目、模块和扫描范围。例如业务项目与本仓库同级时：

```json
{
  "project-root": "../../../target-project",
  "module": ":app",
  "packages": "example.mapper",
  "xml-root": "../../../target-project/app/src/main/resources/mapper",
  "source-root": "../../../target-project/app/src/main/java",
  "source-packages": "example",
  "sources": "xml",
  "output": "../../build/sql-export"
}
```

提取 MyBatis-Plus 自动生成的 SQL 必须加载业务运行时 classpath。`project-root/module` 会编译业务工程并准备 classpath，更新其构建产物和缓存；也可接入已有 classpath。仅填写源码路径或包名不能替代类和依赖，详见[提取器说明](sql-extractor/README.md)。

生成器配置只接受 `input`、`output`、`datasource`：

```json
{
  "input": "../../build/sql-export/replace-with-run-directory",
  "output": "../../build/sql-generated",
  "datasource": {
    "driverClassName": "com.mysql.cj.jdbc.Driver",
    "jdbcUrl": "jdbc:mysql://localhost:3306/source_test",
    "username": "readonly",
    "passwordEnv": "SQL_SOURCE_PASSWORD"
  }
}
```

`input` 可指向提取目录或 `sql.json` 文件。显式绑定、场景、参数类型和 XML 资料放在输入 SQL 定义的 `generation` 对象，格式见[生成器说明](sql-manifest-generator/README.md)。不再接受 `simpleCaseCounts`、采样预算或其他旧生成配置。

双库查询验证只接受 `queries`、`output`、`datasources`：

```json
{
  "queries": "../../build/sql-generated/replace-with-run-directory/querys.json",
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

DML 配置将 `queries` 替换为 `dmlCases`，指向 `dml-case.json`；两个输入不能混用。验证器没有 ID 筛选或额外比较配置，所有清单条目都进入处理。单库查询另用 `mode: "single"`、`queries`、`output`、`datasource`，见[单库示例](config/verifier/verification.single.example.json)；单库不执行 DML。

密码通过启动进程的环境变量或本地 `passwordFile` 提供，每个数据源二选一。不要把密码写进 JSON 或 JDBC URL。采样数据源应与验证器的 `source` 对应；两库数据和会话条件需要自行准备，工具不复制数据。

### 2. 连接并运行

`config/local/pipeline.json` 引用同目录的组件配置：

```json
{
  "extractorConfig": "extraction.json",
  "generatorConfig": "generation.json",
  "queryVerificationConfig": "verification.json",
  "output": "../../build/sql-pipeline",
  "partialPolicy": "stop"
}
```

```bash
python3 scripts/sql-pipeline.py --config config/local/pipeline.json
```

入口自动构建工具，在独立轮次目录生成配置副本，将本轮提取目录传给生成器、将 `querys.json` 传给验证器；原配置不会改写。增加 `dmlVerificationConfig` 才会运行 DML 验证。

生成有缺口时仍验证有效查询，未生成原因查看生成器 `error.json`；执行报告仅展示实际执行用例。`partialPolicy: "stop"` 只暂停后续 DML；`continue` 允许在生成有缺口时继续 DML，查询出现 SQL 失败仍处理已配置的 DML，运行故障才中止。详细规则见[统一入口说明](docs/统一入口使用说明.md)。

### 3. 查看结果

| 文件 | 作用 |
| --- | --- |
| `pipeline.json` | 总状态、各阶段退出码和产物路径 |
| 提取目录的 `errors.json`、`exclusions.json` | 未提取或被排除的 SQL 及原因 |
| 生成目录的 `querys.json`、`dml-case.json` | 固定执行输入；查询清单同时携带 `generationIssues` |
| 生成目录的 `error.json` | 仅失败时生成，包含失败原因和已交付用例数量 |
| 验证目录的 `verification.csv` | 仅已执行用例，失败优先；查看运行结果、两侧结果、SQL、参数和执行报错 |
| 验证目录的 `verification.json` | 完整结构化证据，包括结果范围、比较和 DML 恢复情况 |

每个验证批次最终只有 JSON 和 CSV 两份文件，不生成 HTML、XLSX 或永久 JSONL。CSV 使用 UTF-8 BOM，按 CSV 规则处理逗号、引号和换行，并防护公式解释；完整原值以 JSON 为准。

## 如何理解执行与比较

使用 `1=0` 兜底的查询只核验改写后的 SQL 执行情况，比较结论为 `INCONCLUSIVE`，不证明原条件、原参数或数据结果兼容。`1=0` 替换局部谓词，不保证整个查询无结果，例如 OR 的其他分支仍可能命中。DML 不使用此兜底。

查询每侧固定保存前 30 行，并探测是否还有记录；查询超时、结果字节保护和只读检查仍保留，均不作为筛选 SQL 的预算。两侧成功执行时运行结果成功；比较按无序整行进行并保留重复次数，`MATCH`、`DIFFERENT`、`INCONCLUSIVE` 分别表示确认范围内一致、有差异和证据不足。分页、截断和空结果可能无法给出完整比较结论。

DML 还检查基线、断言、回滚和恢复，清理异常不能标为成功。生成完成不代表数据库兼容性通过，也不代表穷尽所有业务参数、未提取路径或应用层行为。

## 模块与进一步使用

| 模块 | 职责与说明 |
| --- | --- |
| [sql-extractor](sql-extractor/README.md) | 提取来源、业务项目接入、动态条件及 Wrapper |
| [sql-manifest-generator](sql-manifest-generator/README.md) | 输入资料、只读采样、全量生成及失败诊断 |
| [sql-verifier](sql-verifier/README.md) | 独立运行、结果比较、DML 恢复及 CSV |
| [sql-query-contract](sql-query-contract/README.md) | 查询 / DML 清单格式及参数类型 |

[配置目录](config/README.md)提供模板；[设计索引](docs/阶段方案索引.md)说明模块边界。

## 统一构建与检查

```bash
python3 scripts/sql_workspace.py build
python3 scripts/sql_workspace.py check
```

`build` 构建所有模块并准备运行目录；`check` 执行模块检查、H2 组件兼容检查及 Python 入口测试，不连接业务数据库。缓存齐全时可加 `--offline`。

定向检查使用 `./gradlew :sql-manifest-generator:test` 或 `./gradlew :sql-verifier:test`。JAR 在各模块 `build/libs/`，独立运行包在 `build/distributions/`，运行目录在 `build/install/`；独立运行包只需要 Java 17。
