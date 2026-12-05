package dev.daemon.gateway.billing;

import dev.daemon.gateway.model.QuotaReservation;
import dev.daemon.gateway.model.UserAccount;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class QuotaRepository {

    private final JdbcTemplate jdbc;

    private static final RowMapper<UserAccount> USER_MAPPER = (rs, rowNum) -> new UserAccount(
            rs.getLong("id"),
            rs.getString("username"),
            rs.getLong("quota_balance"),
            rs.getLong("frozen_quota"),
            rs.getBoolean("unlimited_quota"),
            rs.getInt("status"),
            rs.getInt("version"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at").toInstant()
    );

    private static final RowMapper<QuotaReservation> RESERVATION_MAPPER = (rs, rowNum) -> {
        Timestamp settledTs = rs.getTimestamp("settled_at");
        return new QuotaReservation(
                rs.getString("request_id"),
                rs.getLong("user_id"),
                rs.getLong("token_id"),
                rs.getString("model"),
                rs.getLong("reserved_quota"),
                rs.getLong("actual_quota"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                settledTs != null ? settledTs.toInstant() : null
        );
    };

    public QuotaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public UserAccount createUser(String username, long quotaBalance, boolean unlimitedQuota) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO users (username, quota_balance, frozen_quota, unlimited_quota, status, version) VALUES (?, ?, 0, ?, 1, 0)",
                    new String[]{"id"}
            );
            ps.setString(1, username);
            ps.setLong(2, quotaBalance);
            ps.setInt(3, unlimitedQuota ? 1 : 0);
            return ps;
        }, keyHolder);
        long id = ((Number) keyHolder.getKeys().get("id")).longValue();
        return findUserById(id).orElseThrow();
    }

    public Optional<UserAccount> findUserById(long userId) {
        List<UserAccount> rows = jdbc.query(
                "SELECT id, username, quota_balance, frozen_quota, unlimited_quota, status, version, created_at, updated_at FROM users WHERE id = ?",
                USER_MAPPER,
                userId
        );
        return rows.stream().findFirst();
    }

    public int tryReserveUserQuota(long userId, int expectedVersion, long amount) {
        return jdbc.update(
                """
                UPDATE users
                SET quota_balance = quota_balance - ?,
                    frozen_quota = frozen_quota + ?,
                    version = version + 1,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND version = ? AND quota_balance >= ?
                """,
                amount, amount, userId, expectedVersion, amount
        );
    }

    public int trySettleUserQuota(long userId, int expectedVersion, long reservedQuota, long balanceDelta) {
        return jdbc.update(
                """
                UPDATE users
                SET quota_balance = quota_balance + ?,
                    frozen_quota = frozen_quota - ?,
                    version = version + 1,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND version = ? AND frozen_quota >= ?
                """,
                balanceDelta, reservedQuota, userId, expectedVersion, reservedQuota
        );
    }

    public void insertReservation(String requestId, long userId, long tokenId, String model, long reservedQuota) {
        jdbc.update(
                """
                INSERT INTO quota_reservations (request_id, user_id, token_id, model, reserved_quota, actual_quota, status)
                VALUES (?, ?, ?, ?, ?, 0, 'RESERVED')
                """,
                requestId, userId, tokenId, model, reservedQuota
        );
    }

    public Optional<QuotaReservation> findReservation(String requestId) {
        List<QuotaReservation> rows = jdbc.query(
                "SELECT request_id, user_id, token_id, model, reserved_quota, actual_quota, status, created_at, settled_at FROM quota_reservations WHERE request_id = ?",
                RESERVATION_MAPPER,
                requestId
        );
        return rows.stream().findFirst();
    }

    public int transitionReservation(String requestId, String expectedStatus, String newStatus, long actualQuota) {
        return jdbc.update(
                """
                UPDATE quota_reservations
                SET status = ?, actual_quota = ?, settled_at = CURRENT_TIMESTAMP
                WHERE request_id = ? AND status = ?
                """,
                newStatus, actualQuota, requestId, expectedStatus
        );
    }

    public List<QuotaReservation> findStaleReservations(Instant cutoff, int limit) {
        return jdbc.query(
                """
                SELECT request_id, user_id, token_id, model, reserved_quota, actual_quota, status, created_at, settled_at
                FROM quota_reservations
                WHERE status = 'RESERVED' AND created_at < ?
                ORDER BY created_at ASC
                LIMIT ?
                """,
                RESERVATION_MAPPER,
                Timestamp.from(cutoff),
                limit
        );
    }

    public void backdateReservationForTest(String requestId, Instant createdAt) {
        jdbc.update("UPDATE quota_reservations SET created_at = ? WHERE request_id = ?", Timestamp.from(createdAt), requestId);
    }
}
