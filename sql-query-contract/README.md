# SQL 清单格式与读取模块

本模块定义查询和受控 DML 的交接格式，并提供 Java 模型、JSON 读取和校验。手工准备清单、对接其他工具或开发清单生成程序时使用；它不连接数据库，也不依赖 MyBatis、Spring 或 JDBC 驱动。

查询文件顶层使用 `queries`，并可用 `generationIssues` 交付未生成查询的原因；写入文件使用 `cases`，两种清单分别交给验证器运行。数据库地址放在验证配置的 `datasources` 或单库 `datasource` 中；验证器全量处理清单，不提供 ID 筛选或比较声明配置。

## 查询清单

```json
{
  "queries": [
    {
      "id": "record.byId",
      "sql": "SELECT id, name FROM demo_record WHERE id = ?",
      "parameters": [{"jdbcType": "INTEGER", "value": 1}]
    }
  ]
}
```

`id` 是清单内唯一的非空字符串，`sql` 为非空字符串；`parameters` 可省略，默认空数组。参数按数组顺序对应问号，每项必须同时包含 `jdbcType` 和 `value`。显式 `null` 合法，缺少 `value` 是错误。

### 条件参数替换证据

生成器无法恢复条件参数时，可以把对应谓词替换为 `1=0`，将改写后的查询放入 `queries`，并使用可选 `parameterFallback` 保留原 SQL 和替换位置：

```json
{
  "id": "record.byId.fallback",
  "sql": "SELECT id FROM demo_record WHERE 1=0",
  "parameterFallback": {
    "mode": "PREDICATE_FALSE",
    "originalSql": "SELECT id FROM demo_record WHERE id=?",
    "reason": "无法恢复条件参数",
    "replacements": [
      {"originalExpression": "id=?", "replacement": "1=0", "parameterIndexes": [1]}
    ]
  }
}
```

`mode` 固定为 `PREDICATE_FALSE`，`replacement` 固定为 `1=0`；原 SQL、原因与原表达式均须为非空字符串。替换项及参数位置数组不能为空，`parameterIndexes` 使用原 SQL 中从 1 开始的问号顺序，不能重复；未知字段或错误类型使该查询成为输入错误。剩余未替换的问号仍通过 `parameters` 按改写后 SQL 的顺序绑定；`parameterIndexes` 始终指原 SQL 中被替换的位置。保留参数的真实列采样或控制常量依据可以写入 `reason`。省略 `parameterFallback` 时保持正常查询行为。

验证器执行 `sql` 字段并在 JSON/CSV 中保留上述证据。此类用例只证明改写后 SQL 的执行行为，未验证被替换条件和原查询数据结果；双库最终比较为 `INCONCLUSIVE`，实际行数据观察及执行错误仍保留。`1=0` 处于 OR、NOT、外连接或聚合中时并不保证整个查询为空。

### 未生成查询的交付

生成器无法准备完整 SQL 或参数时，在同一清单的可选 `generationIssues` 数组中保留定义及原因：

```json
{
  "queries": [],
  "generationIssues": [
    {
      "id": "record.byId",
      "sql": "SELECT id FROM demo_record WHERE id = ?",
      "message": "INPUT_GAP：未取得可靠的参数绑定或真实样本"
    }
  ]
}
```

每项只接受 `id`、`sql`、`message`；`id` 和 `message` 必须为非空字符串，`sql` 可省略或为 null。ID 在 `queries` 与 `generationIssues` 两个数组之间也必须唯一。缺口格式错误会终止清单读取，不能默默忽略。

读取器将合法缺口放入 `issues()`，消息加上“查询未生成：”前缀，`total()` 同时包含可执行查询、输入错误和生成缺口。缺口不发送给数据库，也不进入验证 JSON/CSV；原因保留在本清单和生成器 `error.json`。验证器内部仍识别输入问题并影响整轮退出码，不能因报告过滤而判定通过。仅缺口清单生成空执行报告，无须建立数据库连接。

省略 `generationIssues` 时保持原有读取行为。该字段承载未覆盖证据，不允许用残缺参数或虚构参数代替可执行用例。

## 参数类型

| `jdbcType` | 非空值格式 | 示例 |
| --- | --- | --- |
| `VARCHAR` | JSON 字符串 | `"示例"` |
| `INTEGER` | 32 位有符号 JSON 整数 | `42` |
| `BIGINT` | 64 位有符号十进制整数字符串 | `"9223372036854775806"` |
| `DECIMAL` | 十进制字符串 | `"12.50"` |
| `BOOLEAN` | JSON 布尔值 | `true` |
| `DATE` | ISO 本地日期 | `"2026-10-15"` |
| `TIME` | ISO 本地时间 | `"09:30:00.123"` |
| `TIMESTAMP` | ISO 本地日期时间，不带时区偏移 | `"2026-10-15T09:30:00.123"` |

类型名必须大写，未知类型或不符合编码的值不会自动转换。八种类型均允许 null；时间最多保留 9 位小数秒。大整数和小数用字符串传递，避免经过浮点数损失精度。

## 受控 DML 清单

下面的用例将已有记录 1 的状态从 ACTIVE 改为 CLOSED，并声明影响 1 行。是否允许执行仍由验证器检查表、键和事务条件。

```json
{
  "cases": [
    {
      "id": "record.close",
      "sql": "UPDATE demo_record SET status = ? WHERE id = ?",
      "parameters": [
        {"jdbcType": "VARCHAR", "value": "CLOSED"},
        {"jdbcType": "INTEGER", "value": 1}
      ],
      "expectedAffectedRows": 1,
      "probe": {
        "sql": "SELECT id, status FROM demo_record WHERE id = ?",
        "parameters": [{"jdbcType": "INTEGER", "value": 1}],
        "columnTypes": ["INTEGER", "VARCHAR"],
        "expectedBefore": [[1, "ACTIVE"]],
        "expectedAfter": [[1, "CLOSED"]]
      }
    }
  ]
}
```

`probe` 是写入前、写入后和回滚后的回查定义。`columnTypes` 按投影列顺序声明类型，预期行中的每个值沿用上表编码；行宽必须与类型数一致。没有行用 `[]`，一行中某列为空则在该位置填 `null`。

`expectedAffectedRows` 接受非负 int。格式层允许多行，但执行器仍要求受控 SQL 子集：等值定位限 0 或 1 行，多行 UPDATE 需满足完整单列唯一键 IN 等规则。格式有效不能代替写入预检。

## Java 接入

从仓库根目录构建 JAR：

```bash
./gradlew :sql-query-contract:jar
```

产物在 `sql-query-contract/build/libs/`。读取入口位于 `com.kairui.tools.sqlquery`：

```java
import com.kairui.tools.sqlquery.QueryManifest;
import com.kairui.tools.sqlquery.QueryManifestReader;
import java.nio.file.Path;

QueryManifest manifest = new QueryManifestReader().read(Path.of("querys.json"));
// issues() 保存逐条输入错误和查询生成缺口；不能仅检查 queries() 中的有效条目。
System.out.println(manifest.queries().size());
System.out.println(manifest.issues().size());
```

DML 使用 `DmlManifestReader.read(Path)`，返回 `DmlManifest`，通过 `cases()` 和 `issues()` 分别读取有效用例与诊断。提取器、生成器和验证器均为根工程子模块，通过 Gradle 项目依赖复用本模块。

## 校验原理与错误处理

读取器先检查整体 JSON、字段白名单和 ID，再逐条解码 SQL、参数与预期值，避免一条内容错误阻断其他有效输入。

| 错误类别 | 行为 |
| --- | --- |
| JSON 结构错误、未知字段、缺失或重复 ID | 终止整份清单读取 |
| 单条 SQL、参数编码、DML 预期类型或行宽无效 | 放入 `issues()`，其他有效条目保留 |
| 空 `queries` / `cases` 数组 | 可以读取，但验证器不会据此判定通过 |

本模块不检查占位符数量、SQL 执行范围、真实表结构或数据库语法。前两者由验证器预检，数据库行为由 JDBC 执行确认。清单只携带固定输入，不包含业务 TypeHandler、来源对象或比较规则。

需要更多输入样例时，可直接查看[基础查询](../examples/verifier/queries.basic.json)与[INSERT / UPDATE / DELETE 用例](../examples/verifier/dml-cases.design.json)。
