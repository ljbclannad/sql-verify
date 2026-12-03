# 验证清单生成器

生成器读取提取结果，为每条输入 SQL 准备固定参数，交付查询清单和受控 DML 用例。输入中的全部定义、已提取的条件变体和显式场景均进入生成流程；不再按用例数量、尝试次数、采样次数或采样字节预算跳过输入。缺少参数时尝试将含未绑定参数的条件谓词替换为 `1=0`；仍无法生成的条目保留具体原因。

生成器只访问一个源库，用于只读采样和核对查询，不连接目标库，也不执行生成的写入语句。参数完整的查询即使源库报错、返回空结果或无法探测，仍交给验证器检查兼容性。生成成功不代表双库执行成功。

本模块属于 `sql-tool` 根工程，通过项目依赖复用 `sql-query-contract`，运行需要 Java 17。

## 快速开始

在仓库根目录运行离线示例：

```bash
./gradlew :sql-manifest-generator:run --args='--config config/generator.offline.json'
```

示例使用固定参数和 XML 条件，不连接数据库。打开终端打印的 `sql-manifest-generator/build/sql-generated/run-*/`，查看 `querys.json` 和 `dml-case.json`；有生成失败时另有 `error.json`。

长批次每处理 100 个定义及本轮完成时打印已处理数、候选数和诊断数，便于观察进度；进度计数不限制生成范围。

Gradle 生成任务的工作目录为 `sql-manifest-generator/`，`--config` 相对路径按该目录解析。在 IntelliJ IDEA 中，以 Gradle 工程打开完整仓库，使用 JDK 17；已有 `GeneratorMain（查询与DML示例）` 运行配置调用同一模块入口，配置文件为 `../config/generator/generator.example.json`，运行前准备源库及其外部密码引用。

独立运行包在解压目录执行：

```bash
./bin/sql-manifest-generator --config config/generator.offline.json
```

Windows 使用 `bin\sql-manifest-generator.bat`。运行包包含依赖及 MySQL 驱动，公开示例输出位于包内 `reports/run-*/`。

## 三项运行配置

生成器配置只接受 `input`、`output`、`datasource`。`input` 和 `output` 必填；离线生成时省略 `datasource`。

```json
{
  "input": "../examples/sampling/export",
  "output": "../build/sql-generated",
  "datasource": {
    "driverClassName": "com.mysql.cj.jdbc.Driver",
    "jdbcUrl": "jdbc:mysql://localhost:3306/source_test",
    "username": "readonly",
    "passwordEnv": "SQL_SAMPLE_PASSWORD"
  }
}
```

- `input`：包含 `sql.json` 的提取目录，或该 JSON 文件的路径。文件内容为定义数组；生成器不读取提取目录内的 `errors.json` 和 `java-sql.json`。
- `output`：生成结果的父目录，每次建立独立 `run-*` 目录；不能放入输入目录内。
- `datasource`：只读源库连接。密码使用 `passwordEnv` 或 `passwordFile`，必须二选一；JDBC URL 不允许携带凭据。生成器按需连接，不自动读取验证器的数据源配置。

配置中的路径相对于配置文件所在目录。移动配置后需要同步核对相对路径。使用只读账号；生成器设置只读事务，读取结束后回滚，不创建表或测试记录。

未知配置字段直接报错。旧 `simpleCaseCounts`、`maxSampleBytes`、`maxGeneratedCases`、`maxCandidateAttempts`、`maxReadQueries`、`maxXmlScenariosPerStatement`、`sampleRows`、`pageSampleSize`、`queryTimeoutSeconds`、`excludedTables` 等均已移除；`statements` 和 `xmlResources` 也不再属于运行配置。参数资料改为放入对应输入定义的 `generation` 字段。

| 参数来源 | 输入方式 | 示例 |
| --- | --- | --- |
| 已知每个问号的值和类型 | `generation.scenarios[].parameters` | [离线生成](config/generator.offline.json) |
| 已知 MyBatis 参数路径和值 | `generation.scenarios[].values` | [显式场景](config/generator.scenarios.json) |
| 从源库准备参数 | 配置 `datasource`，按需在定义中补充绑定与类型 | [查询采样](config/generator.sampling.mysql.example.json) |
| 准备写入及恢复预期 | 源库只读采样，按需补充 `generation.writeValues` | [DML 采样](config/generator.dml.sampling.mysql.example.json) |

自动采样覆盖每条输入 SQL 及已提取变体，按实际绑定后的 SQL 结构和参数语义选择代表记录：查询保留 NULL、空字符串、布尔值和数值符号差异，并补充已有边界与集合单元素/多元素场景；多元素场景使用两个不同真实值表达该语义，不把整表主键枚举为参数。DML 为每个结构寻找首个通过只读预检查的样本，行值不适用时继续寻找；与行值无关的结构限制在采样前报告。显式 `generation.scenarios` 和变体的显式参数仍逐组处理。该策略覆盖 SQL 兼容性，不穷举每条业务记录；没有生成数量预算。同一自动采样模板复用编译后的 MyBatis SqlSource，逐次绑定仍独立计算动态分支、参数和事件。当前辅助读取仍完整读取和缓存相关源数据，采样体积仍可能随源表规模增长。

## 在输入中提供参数

### 固定 SQL

以下为 `sql.json` 中的完整定义示例。固定参数严格按问号顺序绑定，只对应该定义顶层的 `parameterizedSql`，不会自动套到不同变体：

```json
[
  {
    "id": "example.mapper.RecordMapper.find",
    "sourceType": "PROVIDER",
    "parameterizedSql": "SELECT id FROM records WHERE id = ?",
    "generation": {
      "scenarios": [
        {
          "name": "按编号查询",
          "parameters": [{"jdbcType": "BIGINT", "value": "42"}]
        }
      ]
    }
  }
]
```

同一定义可提供多组场景，工具逐组处理，不混用不同场景的参数。也可以在定义上直接提供 `parameters`；仅当未声明 `generation.scenarios` 时，将它作为一组固定参数场景。

提取结果的可选 `parameterPaths` 按当前 SQL 的问号顺序保存 MyBatis 属性身份，顶层和各变体分别读取，不能跨变体借用。它不包含参数值或 JDBC 类型，不替代真实采样；未提供时使用独立位置参数，空列表同样表示身份未知；非空列表格式或数量不符时保留输入诊断。例如下面的提取片段表明两个问号对应同一属性，实际值仍由显式场景或源库准备：

```json
{
  "parameterizedSql": "SELECT CASE WHEN ? = 1 THEN name ELSE code END FROM records WHERE kind = ?",
  "parameterPaths": ["criteria.kind", "criteria.kind"]
}
```


### 动态 XML

重放动态模板后，生成器会与提取器一样，跳过 `SELECT` 顶层 `WHERE` 中拼出的空 `AND ()`，保留剩余条件和绑定参数。已有提取文件中的固定变体可以重新提取后更新。

为原定义补充 `generation.scenarios[].values`，按 MyBatis 参数路径提供值。下面是单条定义的片段：

```json
{
  "id": "example.mapper.RecordMapper.search",
  "sourceType": "XML",
  "template": "<select id=\"search\">SELECT id FROM records <where><if test=\"query.status != null\">status = #{query.status}</if></where></select>",
  "generation": {
    "scenarios": [
      {
        "name": "指定状态",
        "expand": false,
        "values": {
          "query.status": {"jdbcType": "VARCHAR", "value": "ACTIVE"}
        }
      }
    ]
  }
}
```

`expand: false` 只求值这组完整原值；默认 `true` 会继续探索可推导的有限参数域。自动探索用于覆盖已知条件结构，不承诺穷举无限业务值或所有运行时组合。

每个场景必须且只能提供 `parameters` 或 `values`。类型化值支持 `VARCHAR` 字符串、`INTEGER` 整数、`BIGINT/DECIMAL` 十进制字符串、`BOOLEAN` 布尔值，以及 ISO 本地格式的 `DATE/TIME/TIMESTAMP`。所有类型均可显式填写 `null`，不能省略 `value`。集合使用类型化值数组；标量根参数使用 `$value`，不自动同步参数别名。

`generation.bindings` 可将原参数路径映射到单表列，`generation.parameterTypes` 提供 JDBC 类型提示，`generation.writeValues` 按列提供类型化写入值。它们属于当前定义，不通过运行配置按 ID 分发。已展开 SQL 不重放 Wrapper 对象，优先使用固定 JDBC 参数或实际列采样。

### 补充 XML include 资料

模板仍有未展开的 `include` 时，在该定义的 `generation` 内提供同版本 Mapper 及依赖片段：

```json
{
  "generation": {
    "xmlResources": [
      {"path": "mappers/Mapper.xml", "sha256": "替换为该文件的64位小写SHA-256"}
    ]
  }
}
```

`xmlResources` 是 `{path, sha256}` 对象数组，资源路径相对于输入 `sql.json` 所在目录。用 `shasum -a 256 mappers/Mapper.xml` 取得指纹。工具校验内容指纹、namespace、语句 ID、databaseId 和模板后恢复 include；DOCTYPE 离线读取，不访问外部实体。资源数量和累计字节不再设置生成预算。

指纹匹配不自动证明整个业务环境一致。已改写的模板与原 XML 不一致时会记录 `XML_VERSION_MISMATCH`；自足模板无需额外提供 XML。参见 [include 示例](config/generator.includes.json)。

## 全量生成与失败处理

生成器逐条处理输入定义及全部已提取的 `variants`。显式场景先生成候选，未覆盖的提取结构继续独立恢复参数；不会因为一个定义已有成功用例就跳过其他结构。同 SQL、同有序参数的重复候选可以合并，不同参数保留为不同用例。

自动采样识别参数列、表关系及固定条件，再把真实参数绑定回业务 SQL。正常生成时，辅助取样可以弱化条件，但最终 SQL 保持原投影、条件和占位符顺序，不将 `列 = ?` 的 null 参数擅自改成 `IS NULL`。当前支持直接列比较、IN、BETWEEN、常见 LIKE、受限 JOIN、可恢复的子查询和 UNION 作用域，以及普通聚合参数。SELECT 内的 `CASE`、`SUM(CASE …)` 直接列比较也可恢复参数；投影与 WHERE 使用同一参数路径时复用绑定，固定 SQL 无路径资料时各问号保持独立。复杂关系或业务表达式不能可靠恢复时，先使用显式场景补充；尚未覆盖的提取查询结构继续尝试条件置假兜底。

生成过程没有用例配额、累计读次数、采样字节或候选尝试预算，也不按源侧返回行数筛掉完整查询。最终查询探测只判断是否返回数据；唯一键核对等必要读取仍按其语义读取所需记录，不代表限制参与生成的 SQL 数量。

采样连接断开时保留当前读取的失败，后续读取重新建立只读会话并清空上一会话的样本和观察缓存；不盲目重试当前 SQL。重连前后不保证同一数据库快照，已经冻结的用例仍保留。已关闭的只读连接不再回滚；仍存活连接的回滚失败继续作为运行错误处理。

- 参数完整且 SQL 结构有效：无论源侧有数据、空结果、执行报错或无法探测，均保留查询用例。
- 参数缺失或辅助采样无法恢复：对已经提取、可可靠解析的查询，将 `WHERE`、`HAVING`、`JOIN ON` 中含未绑定参数的最小谓词替换成 `1=0`，递归处理 CTE、子查询、派生表和 UNION。保留 AND/OR/NOT、固定条件、投影和查询主体，不伪造参数；条件置假不保证整条查询为空。
- 条件置假前可保留已恢复的 SELECT 参数：时间等参数读取同一关联作用域的真实列；`CASE WHEN 参数=字面常量` 可选取 SQL 明确给出的有限代表控制值，同一路径在各位置保持一致。控制常量只用于确有条件置假且标记为兜底的兼容性用例，不视为真实业务取值或全部分支覆盖；没有可替换条件时，单凭控制常量不新增普通查询用例。参数依据写入 `parameterFallback.reason`（`PROJECTION_RELATIONAL_SAMPLE` / `SQL_CONTROL_CONSTANT`）。剩余 JDBC 参数按改写后问号顺序绑定；排序、分页及无法可靠恢复的投影参数仍保留缺口。
- 条件置假用例携带 `parameterFallback`：模式 `PREDICATE_FALSE`、`originalSql`、原因，以及每个原谓词、替换文本和原始问号位置（从 1 开始）。不同原 SQL 即使改写后相同也保留独立条目；成功兜底不再重复记为该结构的生成缺口。其结果只说明改写后 SQL 的执行情况，不能证明原条件或原 SQL 的数据语义兼容。
- 投影、排序、分页等非条件位置仍有参数，模板没有可用提取 SQL、解析失败或结构无效：保留原 SQL、来源和具体失败原因。显式参数格式错误、显式场景失败和输入元信息错误仍独立报告，其他用例成功不能遮蔽。DML 不采用条件置假。
- 查询生成失败：同时写入 `querys.json.generationIssues` 和 `error.json`。显式变体、显式场景按输入位置分别保留失败，同 SQL 的其他参数成功不会遮蔽这些失败；定义元数据格式错误时仍保留可辨认的原 SQL 和输入位置。验证器内部识别缺口并使整轮不通过，但不将缺口加入执行报告；原 SQL 和原因在本清单及 `error.json` 中查看。
- DML 生成失败：在 `error.json` 中列出原因；已生成的用例继续交付。

生成器会回读两份清单核对契约。无生成失败时只产生两份文件；有失败时增加一份错误文件，不再生成 HTML、覆盖报告或成功标记文件。

## 受控 DML

生成器只读推导写入参数、预期影响行数和前后回查结果，不执行写入。INSERT 使用真实字段样本及可核对的新键；UPDATE 优先使用 `generation.writeValues`，否则尝试同列不同真实值。无匹配或同值用例需在场景中显式设置 `expectedAffectedRows: 0`。

支持单行显式列 INSERT、完整主键或唯一键定位的 UPDATE / DELETE；UPDATE 还支持受控单列唯一键 IN、固定整数赋值、同列加一及限定的 null→1 CASE。回查必须覆盖定位键和写入列，不能通过业务过滤隐藏恢复结果。生成列、自增列、CHECK、外键、触发器、未知引擎或无法可靠确定的新值可能形成生成缺口。

验证器当前仅执行受控 INSERT / UPDATE，并逐侧回滚及确认恢复。生成器可交付 DELETE 用例，但验证器会明确记录为未执行，不删除数据。验证器的运行配置只需 `dmlCases/output/datasources`，表范围从用例的安全解析结果推导，无需配置 `allowedTables`。

## 产物与退出码

| 文件 | 用途 |
| --- | --- |
| `querys.json` | 固定查询 SQL、参数、可选 `parameterFallback` 及 `generationIssues`；交给验证器的 `queries` |
| `dml-case.json` | 受控 DML、预期影响行数及完整前后回查预期；交给验证器的 `dmlCases` |
| `error.json` | 仅在生成失败时出现，包含 `status`、已生成数量和逐项 `errors` |

| Java 退出码 | 含义 |
| --- | --- |
| `0` | 本轮输入生成完成，可继续双库验证 |
| `2` | 存在生成缺口，查看 `error.json`；完整交付的有效清单仍可验证 |
| `1` | 配置、运行或交付失败，需要修复后重跑 |

Gradle 会把非零 Java 退出码显示为任务失败。有效配置已读取且输出目录可写时，输入读取或运行失败也会生成包含 `FAILED` 状态的 `error.json`。配置本身非法或输出无法写入时，原因写入终端，不能保证生成文件。交付失败的目录不能作为完整输入继续运行。

查询与 DML 分批交给验证器，使用本轮准确路径。查询配置仅包含 `queries/output/datasources`；DML 配置仅包含 `dmlCases/output/datasources`。验证器输出 JSON 和 CSV，仅展示至少一侧已执行的条目并按失败优先排序；CSV 包含两侧结果、SQL、参数及报错，已展示条目中任一侧未成功，运行结果即为失败。结果比较另列，不与执行成功混为一谈。

## 能力边界

全量覆盖指输入已提取的有限 SQL 及其条件变体都尝试生成；不包含提取器未发现的 SQL，也不代表所有业务参数组合已穷举。提取状态 `FILLED`、生成数量或源侧命中均不证明双库兼容。

复杂 OGNL、业务 DTO、TypeHandler、自定义语言驱动和插件链不会完整重建；CTE、复杂派生表、扩展分组或复杂分页可能无法自动恢复。遇到缺口先查看 `error.json` 的原 SQL 和原因，再补充输入定义中的显式参数。生成器不会修改 SQL 来掩盖方言不兼容。

## 构建与打包

参见 [项目说明](../README.md#统一构建与检查)，或在完整仓库根目录构建本模块：

```bash
./gradlew :sql-manifest-generator:distZip
```

归档位于 `sql-manifest-generator/build/distributions/`；`:sql-manifest-generator:installDist` 创建 `sql-manifest-generator/build/install/sql-manifest-generator/`。运行包包含公开配置及样本，不包含 H2 测试驱动和跨组件流程模板；使用其他驱动时，将驱动及依赖加入 Java classpath。
