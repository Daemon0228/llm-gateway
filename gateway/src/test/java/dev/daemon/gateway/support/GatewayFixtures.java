package dev.daemon.gateway.support;

import dev.daemon.gateway.auth.TokenHash;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.UUID;

public abstract class GatewayFixtures {
    @Autowired protected JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    protected void allocate(long account, long amount) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("UPDATE quota_accounts SET quota=quota+? WHERE id=?", amount, account);
            jdbc.update("""
                    INSERT INTO quota_ledger(account_id,type,delta_available,delta_frozen,balance_after)
                    SELECT id,'ALLOCATE',?,0,quota FROM quota_accounts WHERE id=?
                    """, amount, account);
        });
    }
    @LocalServerPort protected int port;

    protected Identity identity(String models) {
        String suffix = UUID.randomUUID().toString();
        long department = insert("INSERT INTO departments (name, account_id) VALUES (?,0)", "dept-" + suffix);
        long departmentAccount = insert("INSERT INTO quota_accounts (owner_type, owner_id) VALUES (1,?)", department);
        jdbc.update("UPDATE departments SET account_id=? WHERE id=?", departmentAccount, department);
        long user = insert("INSERT INTO users (username,password_hash,dept_id,account_id) VALUES (?,?,?,0)",
                "user-" + suffix, "unused-before-login-milestone", department);
        long account = insert("INSERT INTO quota_accounts (owner_type,owner_id) VALUES (2,?)", user);
        jdbc.update("UPDATE users SET account_id=? WHERE id=?", account, user);
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        String key = "sk-" + HexFormat.of().formatHex(random);
        String hash = TokenHash.sha256(key);
        long token = insert("INSERT INTO tokens (user_id,key_hash,key_prefix,name,models) VALUES (?,?,?,?,?)",
                user, hash, key.substring(0, 10), "integration-test", models);
        return new Identity(department, user, token, key, hash);
    }

    protected long insert(String sql, Object... values) {
        var holder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            return statement;
        }, holder);
        return holder.getKey().longValue();
    }

    protected record Identity(long department, long user, long token, String key, String hash) { }
}
