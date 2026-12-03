package com.kairui.tools.sqlverify.config;

import cn.hutool.core.util.StrUtil;
import com.kairui.tools.sqlquery.JsonFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/** 独立验证配置；默认两库数据基线一致，路径按配置目录解析，凭据不进入公开诊断。 */
public record VerificationConfig(Path queries, Path output, int rows, int queryTimeoutSeconds,
        long maxResultBytes, DataSource source, DataSource target, int concurrency, Path dmlCases, boolean singleMode) {
    private static final int DEFAULT_QUERY_CONCURRENCY = 16;
    private static final int MAX_QUERY_CONCURRENCY = 32;
    private static final Set<String> DUAL_KEYS = Set.of("queries", "dmlCases", "output", "datasources");
    private static final Set<String> SINGLE_KEYS = Set.of("mode", "queries", "output", "datasource");
    private static final Set<String> SOURCE_KEYS = Set.of("driverClassName", "jdbcUrl", "username",
            "passwordEnv", "passwordFile", "connectTimeoutMillis", "socketTimeoutMillis");

    public VerificationConfig {
        if (target == null || !singleMode && source == null) throw new IllegalArgumentException("验证模式缺少所需数据源");
        if (singleMode && (source != null || dmlCases != null)) throw new IllegalArgumentException("单库模式只支持查询及单个数据源");
        if ((queries == null) == (dmlCases == null)) throw new IllegalArgumentException("queries 与 dmlCases 必须且只能填写一个");
        if (concurrency < 1 || concurrency > MAX_QUERY_CONCURRENCY) {
            throw new IllegalArgumentException("内部查询并发必须在 1 至 " + MAX_QUERY_CONCURRENCY + " 范围内");
        }
        if (dmlCases != null && concurrency != 1) throw new IllegalArgumentException("DML 必须串行执行");
    }

    public boolean dmlMode() { return dmlCases != null; }

    /** 双库运行参数；DML 仍强制串行，不提供用例筛选或人工比较声明。 */
    public VerificationConfig(Path queries, Path output, int rows, int queryTimeoutSeconds,
            long maxResultBytes, DataSource source, DataSource target, int concurrency, Path dmlCases) {
        this(queries, output, rows, queryTimeoutSeconds, maxResultBytes, source, target, concurrency, dmlCases, false);
    }

    /** 查询运行参数；执行保护由入口固定，定向检查可构造不同的内部保护值。 */
    public VerificationConfig(Path queries, Path output, int rows, int queryTimeoutSeconds,
            long maxResultBytes, DataSource source, DataSource target, int concurrency) {
        this(queries, output, rows, queryTimeoutSeconds, maxResultBytes, source, target, concurrency, null);
    }

    /** 未指定内部并发时使用 16 个工作线程，实际线程数受有效查询数限制。 */
    public VerificationConfig(Path queries, Path output, int rows, int queryTimeoutSeconds,
            long maxResultBytes, DataSource source, DataSource target) {
        this(queries, output, rows, queryTimeoutSeconds, maxResultBytes, source, target, DEFAULT_QUERY_CONCURRENCY);
    }

    /** 配置与环境变量先完整校验，通过后调用方才可连接数据库。 */
    public static VerificationConfig read(Path path, Map<String, String> environment) throws IOException {
        // 输入准备步骤 1：路径以配置文件所在目录解析，与启动命令的工作目录无关。
        Path base = path.toAbsolutePath().normalize().getParent();
        Map<String, Object> json = JsonFiles.readObject(path);
        boolean single = json.containsKey("mode");
        if (single && !"single".equals(JsonFiles.string(json.get("mode"), "mode"))) {
            throw new IllegalArgumentException("mode 仅接受 single；双库验证省略 mode");
        }
        JsonFiles.requireKeys(json, single ? SINGLE_KEYS : DUAL_KEYS, "验证配置");
        if (json.containsKey("queries") == json.containsKey("dmlCases")) {
            throw new IllegalArgumentException("queries 与 dmlCases 必须且只能填写一个");
        }
        // 双库支持查询或 DML；单库仅支持查询。两种模式都覆盖完整输入。
        boolean dml = json.containsKey("dmlCases");
        String inputKey = dml ? "dmlCases" : "queries";
        Path input = base.resolve(JsonFiles.string(json.get(inputKey), inputKey)).normalize();
        if (!Files.isRegularFile(input)) throw new IllegalArgumentException("输入清单文件不存在或不是文件");
        Path output = base.resolve(JsonFiles.string(json.get("output"), "output")).normalize();
        if (Files.exists(output) && !Files.isDirectory(output)) {
            throw new IllegalArgumentException("output 必须是目录路径");
        }
        if (single) {
            return new VerificationConfig(input, output, 30, 30, 5L * 1024 * 1024, null,
                    dataSource(JsonFiles.object(json.get("datasource"), "datasource"), "target", base, environment),
                    DEFAULT_QUERY_CONCURRENCY, null, true);
        }
        Map<String, Object> sources = JsonFiles.object(json.get("datasources"), "datasources");
        JsonFiles.requireKeys(sources, Set.of("source", "target"), "datasources");
        // 执行保护固定在内部；不再通过筛选、并发或比较配置改变输入 SQL 的覆盖范围。
        return new VerificationConfig(dml ? null : input, output, 30, 30, 5L * 1024 * 1024,
                dataSource(JsonFiles.object(sources.get("source"), "source"), "source", base, environment),
                dataSource(JsonFiles.object(sources.get("target"), "target"), "target", base, environment),
                dml ? 1 : DEFAULT_QUERY_CONCURRENCY, dml ? input : null);
    }

    /** 数据源只接受外部凭据引用，默认限定网络等待时间。 */
    public record DataSource(String name, String driverClassName, String jdbcUrl, String username,
            String password, int connectTimeoutMillis, int socketTimeoutMillis) {
        @Override
        public String toString() {
            return "DataSource[name=" + name + ", password=已隐藏]";
        }
    }

    private static DataSource dataSource(Map<String, Object> json, String name, Path base,
            Map<String, String> environment) throws IOException {
        JsonFiles.requireKeys(json, SOURCE_KEYS, name);
        String driver = JsonFiles.string(json.get("driverClassName"), "driverClassName");
        String url = JsonFiles.string(json.get("jdbcUrl"), "jdbcUrl");
        if (!url.startsWith("jdbc:")) throw new IllegalArgumentException(name + ".jdbcUrl 必须为 JDBC URL");
        if (url.matches("(?is).*([?&;](password|user|username)=|://[^/]*@).*")) {
            throw new IllegalArgumentException(name + ".jdbcUrl 不允许携带用户名或密码");
        }
        String username = JsonFiles.string(json.get("username"), "username");
        boolean env = json.containsKey("passwordEnv");
        boolean file = json.containsKey("passwordFile");
        if (env == file) throw new IllegalArgumentException(name + " 必须且只能配置 passwordEnv 或 passwordFile");
        String password;
        if (env) {
            String variable = JsonFiles.string(json.get("passwordEnv"), "passwordEnv");
            password = environment.get(variable);
        } else {
            Path passwordFile = base.resolve(JsonFiles.string(json.get("passwordFile"), "passwordFile")).normalize();
            if (!Files.isRegularFile(passwordFile)) throw new IllegalArgumentException(name + " 的密码文件不存在");
            password = Files.readString(passwordFile);
            // 密码文件允许一个行尾，保留密码本身的空格和制表符。
            if (password.endsWith("\r\n")) password = password.substring(0, password.length() - 2);
            else if (password.endsWith("\n")) password = password.substring(0, password.length() - 1);
        }
        if (StrUtil.isBlank(password)) throw new IllegalArgumentException(name + " 的外部密码未提供或为空");
        return new DataSource(name, driver, url, username, password,
                integer(json, "connectTimeoutMillis", 10000, Integer.MAX_VALUE),
                integer(json, "socketTimeoutMillis", 30000, Integer.MAX_VALUE));
    }

    private static int integer(Map<String, Object> json, String key, int fallback, int maximum) {
        long value = positiveLong(json, key, fallback);
        if (value > maximum) throw new IllegalArgumentException(key + " 超出支持范围");
        return (int) value;
    }

    private static long positiveLong(Map<String, Object> json, String key, long fallback) {
        Object raw = json.getOrDefault(key, fallback);
        if (!(raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long)) {
            throw new IllegalArgumentException(key + " 必须为正整数");
        }
        long value = ((Number) raw).longValue();
        if (value <= 0) throw new IllegalArgumentException(key + " 必须为正整数");
        return value;
    }
}
