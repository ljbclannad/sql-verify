package com.kairui.tools.sqlverify.query;

import com.kairui.tools.sqlquery.QueryCase;
import com.kairui.tools.sqlverify.config.VerificationConfig;
import org.h2.Driver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 失效连接关闭阻塞时，新连接仍执行全部后续查询，最终清理期限明确报告失败。 */
class ReconnectCleanupTest {
    @TempDir Path directory;

    @Test void retiredConnectionCloseCannotBlockDeliveryOfRemainingQueries() throws Exception {
        String url = "jdbc:reconnect-cleanup:" + UUID.randomUUID();
        AtomicInteger opened = new AtomicInteger();
        AtomicInteger delivered = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        Driver driver = new Driver() {
            @Override public Connection connect(String requested, Properties properties) throws SQLException {
                if (!url.equals(requested)) return null;
                int number = opened.incrementAndGet();
                long owner = Thread.currentThread().getId();
                Connection delegate = super.connect("jdbc:h2:mem:" + UUID.randomUUID(), properties);
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                        (proxy, method, args) -> {
                            assertEquals(owner, Thread.currentThread().getId());
                            if (number == 1 && method.getName().equals("prepareStatement")) throw new SQLException("模拟失效连接", "08003");
                            if (number == 1 && method.getName().equals("close")) {
                                boolean interrupted = false;
                                while (true) {
                                    try { release.await(); break; }
                                    catch (InterruptedException exception) { interrupted = true; }
                                }
                                delegate.close();
                                closed.countDown();
                                if (interrupted) Thread.currentThread().interrupt();
                                return null;
                            }
                            try { return method.invoke(delegate, args); }
                            catch (InvocationTargetException exception) { throw exception.getCause(); }
                        });
            }
        };
        DriverManager.registerDriver(driver);
        try {
            var source = new VerificationConfig.DataSource("source", "org.h2.Driver", url, "sa", "secret", 1000, 1000);
            var target = new VerificationConfig.DataSource("target", "org.h2.Driver", "jdbc:h2:mem:cleanup_target", "sa", "secret", 1000, 1000);
            var config = new VerificationConfig(directory, directory, 30, 5, 4096, source, target, 1);
            var queries = List.of(new QueryCase("first", "SELECT 1", List.of()),
                    new QueryCase("second", "SELECT 2", List.of()), new QueryCase("third", "SELECT 3", List.of()));
            IOException error = assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertThrows(IOException.class,
                    () -> new ConcurrentQueryRunner(JdbcQuerySession::open, Duration.ofMillis(150)).run(queries, 0, config, entry -> {
                        Map<String, Object> report = entry.report();
                        assertEquals(report.get("id").equals("first") ? "FAILED" : "SUCCESS",
                                ((Map<?, ?>) report.get("source")).get("status"));
                        delivered.incrementAndGet();
                    })));
            assertEquals(3, delivered.get());
            assertEquals(2, opened.get());
            assertTrue(error.getMessage().contains("工作线程清理未完成"));
        } finally {
            release.countDown();
            assertTrue(closed.await(3, TimeUnit.SECONDS));
            DriverManager.deregisterDriver(driver);
        }
    }
}
