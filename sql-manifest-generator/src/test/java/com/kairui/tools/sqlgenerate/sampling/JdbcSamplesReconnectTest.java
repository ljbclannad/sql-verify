package com.kairui.tools.sqlgenerate.sampling;

import com.alibaba.fastjson2.JSONObject;
import com.kairui.tools.sqlgenerate.config.GeneratorConfig;
import com.kairui.tools.sqlgenerate.support.JsonSupport;
import com.kairui.tools.sqlgenerate.template.TemplateEngine;
import com.kairui.tools.sqlquery.QueryParameter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.JDBCType;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 模拟驱动已断开和活连接清理失败，验证只读会话恢复及缓存快照边界。 */
class JdbcSamplesReconnectTest {
    @TempDir Path temporary;
    private GeneratorConfig config;
    private String url;

    @BeforeEach void fixture() throws Exception {
        url = "jdbc:h2:mem:" + temporary.getFileName() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "fixture"); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE stock(id BIGINT PRIMARY KEY, label VARCHAR(20))");
            sql.execute("INSERT INTO stock VALUES(1,'旧样本')");
        }
        Path input = temporary.resolve("input"); Files.createDirectory(input);
        Path password = temporary.resolve("password.txt"); Files.writeString(password, "fixture");
        JSONObject json = new JSONObject(); json.put("input", input.toString()); json.put("output", temporary.resolve("output").toString());
        json.put("datasource", Map.of("driverClassName", "org.h2.Driver", "jdbcUrl", url, "username", "sa", "passwordFile", password.toString()));
        Path file = temporary.resolve("generator.json"); JsonSupport.write(file, json); config = GeneratorConfig.read(file);
    }

    @Test void closingAlreadyClosedReadConnectionDoesNotDiscardCompletedGeneration() throws Exception {
        var samples = new JdbcSamples(config);
        samples.connect();
        connection(samples).close();
        assertDoesNotThrow(samples::close);
        assertDoesNotThrow(samples::close);
    }

    @ParameterizedTest
    @ValueSource(strings = {"table", "dml", "rows", "lookup", "relational", "observe", "count"})
    void everyCacheEntryDetectsClosedSessionBeforeReturningOldSamples(String firstRead) throws Exception {
        try (var samples = new JdbcSamples(config)) {
            var table = samples.table("stock");
            var read = new QuerySamplingPlan.Read("SELECT label FROM stock WHERE id=1",
                    List.of(new QuerySamplingPlan.Cell("label", JDBCType.VARCHAR)), Map.of("label", List.of(0)), "scope-1");
            var bound = new TemplateEngine.Bound("SELECT COUNT(*) FROM stock", List.of(), List.of(), List.of());
            samples.dmlEligible(table); samples.rows(table); samples.lookup(table, List.of("LABEL"), Map.of("ID", new QueryParameter(JDBCType.BIGINT, 1L)));
            samples.relationalRows(read); samples.observe(bound); samples.count(bound.sql(), List.of());
            Connection old = connection(samples); old.close();
            try (var writer = DriverManager.getConnection(url, "sa", "fixture"); var sql = writer.createStatement()) {
                sql.execute("UPDATE stock SET label='新样本' WHERE id=1");
                sql.execute("INSERT INTO stock VALUES(2,'新增样本')");
            }
            switch (firstRead) {
                case "table" -> assertNotSame(table, samples.table("stock"));
                case "dml" -> samples.dmlEligible(table);
                case "rows" -> assertEquals(2, samples.rows(table).size());
                case "lookup" -> assertEquals("新样本", samples.lookup(table, List.of("LABEL"), Map.of("ID", new QueryParameter(JDBCType.BIGINT, 1L))).get(0).get("LABEL").value());
                case "relational" -> assertEquals("新样本", samples.relationalRows(read).rows().get(0).get(0).value());
                case "observe" -> assertEquals("2", samples.observe(bound).get("countValue"));
                case "count" -> assertEquals(2, samples.count(bound.sql(), List.of()));
                default -> fail("未知缓存入口");
            }
            assertNotSame(old, connection(samples));
            assertFalse(connection(samples).getAutoCommit());
            assertEquals(Connection.TRANSACTION_REPEATABLE_READ, connection(samples).getTransactionIsolation());
            assertEquals(2, samples.rows(table).size());
            assertEquals("新样本", samples.lookup(table, List.of("LABEL"), Map.of("ID", new QueryParameter(JDBCType.BIGINT, 1L))).get(0).get("LABEL").value());
            assertEquals("新样本", samples.relationalRows(read).rows().get(0).get(0).value());
            assertEquals("2", samples.observe(bound).get("countValue"));
            assertEquals(2, samples.count(bound.sql(), List.of()));
            assertEquals(2, samples.evidence().get("sessions"));
            assertTrue(samples.evidence().get("consistency").toString().contains("跨会话"));
        }
    }

    @Test void connectionSqlStateInvalidatesCachesWithoutRetryingFailedRead() throws Exception {
        try (var samples = new JdbcSamples(config)) {
            assertEquals(1, samples.count("SELECT COUNT(*) FROM stock", List.of()));
            Connection actual = connection(samples);
            AtomicInteger attempts = new AtomicInteger();
            SQLException disconnected = new SQLException("模拟传输断开", "08006");
            Connection wrapped = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                if (method.getName().equals("prepareStatement")) { attempts.incrementAndGet(); throw disconnected; }
                try { return method.invoke(actual, args); }
                catch (InvocationTargetException failure) { throw failure.getCause(); }
            });
            connectionField().set(samples, wrapped);
            assertSame(disconnected, assertThrows(SQLException.class,
                    () -> samples.count("SELECT COUNT(*) FROM stock WHERE id>0", List.of())));
            assertEquals(1, attempts.get(), "本次失败不得被无证据重试掩盖");
            assertTrue(actual.isClosed());
            try (var writer = DriverManager.getConnection(url, "sa", "fixture"); var sql = writer.createStatement()) {
                sql.execute("INSERT INTO stock VALUES(2,'新会话样本')");
            }
            assertEquals(2, samples.count("SELECT COUNT(*) FROM stock", List.of()), "断连之后不能命中旧快照计数");
            assertEquals(2, samples.evidence().get("sessions"));
            assertTrue(samples.evidence().get("reconnections").toString().contains("READ_CONNECTION_FAILURE"));
        }
    }

    @Test void liveConnectionRollbackFailureRemainsVisibleAndConnectionStillCloses() throws Exception {
        var samples = new JdbcSamples(config); samples.connect();
        Connection actual = connection(samples);
        SQLException rollbackFailure = new SQLException("模拟活连接回滚失败", "40001");
        AtomicBoolean closed = new AtomicBoolean();
        Connection wrapped = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            if (method.getName().equals("rollback")) throw rollbackFailure;
            if (method.getName().equals("close")) closed.set(true);
            try { return method.invoke(actual, args); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
        });
        connectionField().set(samples, wrapped);
        assertSame(rollbackFailure, assertThrows(SQLException.class, samples::close));
        assertTrue(closed.get());
        assertTrue(actual.isClosed());
    }

    private static Field connectionField() throws Exception {
        Field field = JdbcSamples.class.getDeclaredField("connection"); field.setAccessible(true); return field;
    }

    private static Connection connection(JdbcSamples samples) throws Exception { return (Connection) connectionField().get(samples); }
}
