import dev.daemon.gateway.billing.QuotaRepository;
import dev.daemon.gateway.billing.QuotaService;
import dev.daemon.gateway.config.GatewayException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import com.zaxxer.hikari.HikariDataSource;

import java.util.ArrayList;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class LegacyReserveTest {
    @Test
    void reserveSameAccountWithOneHundredThreads() throws Exception {
        try (var db = new MySQLContainer<>("mysql:8.0"); var pool = new HikariDataSource()) {
            db.start();
            pool.setJdbcUrl(db.getJdbcUrl());
            pool.setUsername(db.getUsername());
            pool.setPassword(db.getPassword());
            pool.setMaximumPoolSize(20);
            Flyway.configure().dataSource(pool).load().migrate();
            var jdbc = new JdbcTemplate(pool);
            String isolation = jdbc.queryForObject("SELECT @@transaction_isolation", String.class);
            assertEquals("REPEATABLE-READ", isolation);
            jdbc.update("INSERT INTO users(id,username,quota_balance) VALUES(1,'shared',10000)");
            var service = new QuotaService(new QuotaRepository(jdbc));
            // One default transaction surrounds all sixteen attempts, as in the original proxy.
            var tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
            var ready = new CountDownLatch(100);
            var go = new CountDownLatch(1);
            var results = new ArrayList<Future<Integer>>();
            try (var threads = Executors.newFixedThreadPool(100)) {
                for (int i = 0; i < 100; i++) {
                    String id = "%032d".formatted(i);
                    results.add(threads.submit(() -> {
                        ready.countDown();
                        go.await(30, TimeUnit.SECONDS);
                        try {
                            tx.execute(s -> service.reserve(id, 1, 1, "mock", 100));
                            return 200;
                        } catch (GatewayException e) {
                            return e.getStatus().value();
                        }
                    }));
                }
                assertTrue(ready.await(20, TimeUnit.SECONDS));
                go.countDown();
                int ok = 0, conflicts = 0, insufficient = 0;
                for (var result : results) {
                    switch (result.get(60, TimeUnit.SECONDS)) {
                        case 200 -> ok++;
                        case 409 -> conflicts++;
                        case 402 -> insufficient++;
                        default -> fail("Unexpected status");
                    }
                }
                System.out.printf("LEGACY isolation=%s threads=100 pool=20 initial=10000 pre=100 success=%d 409=%d 402=%d%n",
                        isolation, ok, conflicts, insufficient);
                assertEquals(0, insufficient);
                assertEquals(100, ok + conflicts);
                assertEquals(10000L - ok * 100L, jdbc.queryForObject("SELECT quota_balance FROM users", Long.class));
                assertEquals(ok * 100L, jdbc.queryForObject("SELECT frozen_quota FROM users", Long.class));
                assertEquals(ok, jdbc.queryForObject("SELECT COUNT(*) FROM quota_reservations", Integer.class));
            }
        }
    }
}
