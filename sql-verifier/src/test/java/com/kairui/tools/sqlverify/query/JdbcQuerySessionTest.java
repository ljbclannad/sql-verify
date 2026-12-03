package com.kairui.tools.sqlverify.query;

import com.kairui.tools.sqlverify.config.VerificationConfig;
import com.kairui.tools.sqlquery.QueryCase;

import org.h2.Driver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 驱动初始化在返回会话前失败时，也必须释放已创建连接。 */
class JdbcQuerySessionTest {
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void rebuildsOnlyBeforeNewQueryAndKeepsFailedReconnectLocal(boolean failReconnect) throws Exception {
        AtomicInteger opened = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger readOnlyHints = new AtomicInteger();
        List<String> prepared = new ArrayList<>();
        long owner = Thread.currentThread().getId();
        String prefix = "jdbc:session-reconnect:" + UUID.randomUUID();
        Driver driver = new Driver() {
            @Override public Connection connect(String url, Properties properties) throws SQLException {
                if (!url.equals(prefix)) return null;
                assertEquals(owner, Thread.currentThread().getId());
                assertEquals("1000", properties.getProperty("connectTimeout"));
                assertEquals("5000", properties.getProperty("socketTimeout"));
                int number = opened.incrementAndGet();
                if (failReconnect && number == 2) throw new SQLException("模拟重连失败", "08001");
                Connection delegate = super.connect("jdbc:h2:mem:" + UUID.randomUUID(), properties);
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                        new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                            assertEquals(owner, Thread.currentThread().getId());
                            if (method.getName().equals("setReadOnly") && Boolean.TRUE.equals(args[0])) readOnlyHints.incrementAndGet();
                            if (method.getName().equals("close")) closed.incrementAndGet();
                            if (method.getName().equals("prepareStatement")) {
                                prepared.add((String) args[0]);
                                if (number == 1) throw new SQLException("模拟连接断开", "08003");
                            }
                            try { return method.invoke(delegate, args); }
                            catch (InvocationTargetException exception) { throw exception.getCause(); }
                        });
            }
        };
        DriverManager.registerDriver(driver);
        try {
            var datasource = new VerificationConfig.DataSource("source", "org.h2.Driver", prefix, "sa", "secret", 1000, 5000);
            var config = new VerificationConfig(Path.of("queries.json"), Path.of("reports"), 30, 5, 4096, datasource, datasource);
            try (JdbcQuerySession session = JdbcQuerySession.open(datasource, true)) {
                assertFalse(session.execute(new QueryCase("first", "SELECT 1", List.of()), config).successful());
                assertTrue(session.reconnectPending());
                assertEquals(1, opened.get());
                QuerySideResult second = session.execute(new QueryCase("second", "SELECT 2", List.of()), config);
                assertEquals(!failReconnect, second.successful());
                assertEquals(failReconnect, session.reconnectPending());
                if (failReconnect) {
                    assertEquals("CONNECT", ((Map<?, ?>) second.toReport().get("error")).get("stage"));
                    assertTrue(session.execute(new QueryCase("third", "SELECT 3", List.of()), config).successful());
                    assertEquals(List.of("SELECT 1", "SELECT 3"), prepared);
                } else assertEquals(List.of("SELECT 1", "SELECT 2"), prepared);
                assertEquals(failReconnect ? 3 : 2, opened.get());
                assertEquals(2, readOnlyHints.get());
                assertEquals(0, closed.get(), "失效连接关闭应延至最终清理，不阻塞后续新查询");
                assertFalse(session.reconnectPending());
                assertEquals("CONNECTED", session.environment().get("status"));
                assertEquals(failReconnect ? 2 : 1, ((List<?>) session.environment().get("reconnections")).size());
            }
            assertEquals(2, closed.get());
        } finally { DriverManager.deregisterDriver(driver); }
    }

    @Test void uncheckedMetadataFailureClosesConnectionOnCreatingThread() throws Exception {
        for (Throwable cause : List.of(new IllegalStateException("驱动元数据异常"), new AssertionError("驱动元数据错误"))) {
            AtomicInteger closed = new AtomicInteger();
            long owner = Thread.currentThread().getId();
            Driver driver = new Driver() {
                @Override public Connection connect(String url, Properties properties) throws SQLException {
                    if (!url.startsWith("jdbc:session-failure:")) return null;
                    Connection delegate = super.connect("jdbc:h2:mem:" + UUID.randomUUID(), properties);
                    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                            new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                                if (method.getName().equals("getMetaData")) throw cause;
                                if (method.getName().equals("close")) {
                                    assertEquals(owner, Thread.currentThread().getId());
                                    closed.incrementAndGet();
                                }
                                try { return method.invoke(delegate, args); }
                                catch (InvocationTargetException exception) { throw exception.getCause(); }
                            });
                }
            };
            DriverManager.registerDriver(driver);
            try {
                VerificationConfig.DataSource config = new VerificationConfig.DataSource("source", "org.h2.Driver",
                        "jdbc:session-failure:test", "sa", "source-secret", 1000, 5000);
                Throwable failure = assertThrows(cause.getClass(), () -> JdbcQuerySession.open(config, true));
                assertSame(cause, failure);
                assertEquals(1, closed.get());
            } finally {
                DriverManager.deregisterDriver(driver);
            }
        }
    }
}
