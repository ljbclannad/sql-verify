package com.kairui.tools.sqlverify.query;

import com.kairui.tools.sqlverify.config.VerificationConfig;

import com.kairui.tools.sqlquery.QueryCase;
import com.kairui.tools.sqlverify.jdbc.JdbcQueryExecutor;
import com.kairui.tools.sqlverify.jdbc.QueryExecution;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** 单个所属线程管理 JDBC 会话；运行期断连仅在下一条查询前由所属线程重建。 */
class JdbcQuerySession implements AutoCloseable {
    private final JdbcQueryExecutor executor = new JdbcQueryExecutor();
    private final Map<String, Object> environment = new LinkedHashMap<>();
    private Connection connection;
    private Map<String, Object> unavailableReason;
    private VerificationConfig.DataSource dataSource;
    private boolean reconnectPending;
    private final List<Map<String, Object>> reconnections = new ArrayList<>();
    private final List<Connection> retiredConnections = new ArrayList<>();

    /** 驱动及连接错误转为证据；不需要执行时不加载驱动。 */
    static JdbcQuerySession open(VerificationConfig.DataSource config, boolean required) {
        JdbcQuerySession session = new JdbcQuerySession();
        session.dataSource = config;
        session.environment.put("driverClassName", config.driverClassName());
        if (!required) {
            session.environment.put("status", "NOT_CONNECTED");
            return session;
        }
        String stage = "DRIVER";
        try {
            // 建连步骤 1：加载 JDBC 驱动；仅在确有待执行查询时进入。
            Class.forName(config.driverClassName());
            stage = "CONNECT";
            Properties properties = new Properties();
            properties.setProperty("user", config.username());
            properties.setProperty("password", config.password());
            properties.setProperty("connectTimeout", Integer.toString(config.connectTimeoutMillis()));
            properties.setProperty("socketTimeout", Integer.toString(config.socketTimeoutMillis()));
            // 建连步骤 2：实际建立数据库连接，凭据与超时通过连接属性传入。
            session.connection = DriverManager.getConnection(config.jdbcUrl(), properties);
            session.environment.put("status", "CONNECTED");
            try {
                // 只读提示可能被驱动拒绝，记录告警后继续；它不能替代数据库账号的只读权限。
                session.connection.setReadOnly(true);
                session.environment.put("readOnlyHintApplied", true);
            } catch (SQLException exception) {
                session.environment.put("readOnlyHintApplied", false);
                session.environment.put("readOnlyWarning", exception.getMessage());
            }
            try {
                DatabaseMetaData metadata = session.connection.getMetaData();
                session.environment.put("databaseProduct", metadata.getDatabaseProductName());
                session.environment.put("databaseVersion", metadata.getDatabaseProductVersion());
                session.environment.put("driverName", metadata.getDriverName());
                session.environment.put("driverVersion", metadata.getDriverVersion());
                session.environment.put("catalog", session.connection.getCatalog());
            } catch (SQLException exception) {
                session.environment.put("metadataWarning", exception.getMessage());
            }
        } catch (SQLException | ReflectiveOperationException exception) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("stage", stage);
            error.put("message", exception.getMessage());
            if (exception instanceof SQLException sql) {
                error.put("sqlState", sql.getSQLState());
                error.put("vendorCode", sql.getErrorCode());
            }
            session.environment.put("status", "FAILED");
            session.environment.put("error", error);
            session.disable(error);
        } catch (RuntimeException | Error exception) {
            // 调用方尚未取得 session，驱动初始化异常时由创建线程清理已建立连接。
            try { session.close(); }
            catch (RuntimeException | Error closeFailure) { exception.addSuppressed(closeFailure); }
            throw exception;
        }
        return session;
    }

    // 串行入口先取得该视图、关闭后再汇总；并发入口只在所属任务关闭后发布其快照。
    Map<String, Object> environment() { return environment; }

    Map<String, Object> unavailableReason() { return unavailableReason; }

    /** 运行期连接故障只属于当前会话，不能发布成健康工作线程的数据源故障。 */
    boolean reconnectPending() { return reconnectPending; }

    /** 保留实际 SQLState 08 原因，后续未执行项不替换成笼统连接错误。 */
    QuerySideResult execute(QueryCase query, VerificationConfig config) {
        if (reconnectPending) reconnect(query.id());
        if (connection == null || unavailableReason != null) {
            return QuerySideResult.notExecuted(unavailableReason != null
                    ? unavailableReason : Map.of("stage", "CONNECT", "message", "数据源连接已不可用"));
        }
        // 执行步骤：将当前线程拥有的连接交给执行器；执行器仅关闭语句和结果集，不关闭连接。
        QueryExecution result = executor.executeTyped(connection, query, config.rows(),
                config.queryTimeoutSeconds(), config.maxResultBytes());
        if (result.error() != null && result.error().sqlState() != null
                && result.error().sqlState().startsWith("08")) {
            QueryExecution.QueryError error = result.error();
            Map<String, Object> reason = new LinkedHashMap<>();
            reason.put("stage", error.stage().name());
            reason.put("sqlState", error.sqlState());
            reason.put("vendorCode", error.vendorCode());
            reason.put("message", error.message());
            // 先返回实际执行证据，关闭由所属线程的停用或 finally 完成，避免关闭延迟遮住错误。
            unavailableReason = reason;
            environment.put("unavailableReason", reason);
            environment.put("status", "RECONNECT_PENDING");
            reconnectPending = true;
        }
        return QuerySideResult.executed(result);
    }

    /** 每条新查询最多建连一次；当前失败 SQL 不重试，重建失败留待下一条新查询再尝试。 */
    private void reconnect(String queryId) {
        Map<String, Object> attempt = new LinkedHashMap<>();
        attempt.put("queryId", queryId);
        attempt.put("previousError", unavailableReason);
        // 坏连接关闭可能阻塞；先移出执行路径，最终由所属线程统一清理并受运行器关闭期限监督。
        if (connection != null) retiredConnections.add(connection);
        connection = null;
        JdbcQuerySession replacement = open(dataSource, true);
        connection = replacement.connection;
        replacement.connection = null;
        unavailableReason = replacement.unavailableReason;
        reconnectPending = unavailableReason != null;
        environment.remove("error");
        environment.remove("unavailableReason");
        environment.putAll(replacement.environment);
        attempt.put("status", reconnectPending ? "FAILED" : "CONNECTED");
        if (reconnectPending) attempt.put("error", unavailableReason);
        reconnections.add(attempt);
        environment.put("reconnections", reconnections);
    }

    /** 由连接所有者标记停用；最终统一关闭，避免阻塞关闭妨碍未执行证据交付。 */
    void disable(Map<String, Object> reason) {
        reconnectPending = false;
        if (unavailableReason == null) unavailableReason = new LinkedHashMap<>(reason);
        environment.put("unavailableReason", unavailableReason);
    }

    @Override public void close() {
        List<Connection> closing = new ArrayList<>(retiredConnections);
        retiredConnections.clear();
        if (connection != null) closing.add(0, connection);
        connection = null;
        Throwable failure = null;
        for (Connection item : closing) {
            try { item.close(); }
            catch (SQLException exception) { environment.put("closeWarning", exception.getMessage()); }
            catch (RuntimeException | Error exception) {
                if (failure == null) failure = exception;
                else failure.addSuppressed(exception);
            }
        }
        if (failure instanceof RuntimeException exception) throw exception;
        if (failure instanceof Error error) throw error;
    }
}
