package dev.daemon.gateway.auth;

import dev.daemon.gateway.billing.QuotaRepository;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.model.ApiToken;
import dev.daemon.gateway.model.UserAccount;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Service
public class TokenAuthService {

    public record AuthContext(UserAccount user, ApiToken token) {
    }

    public record CreatedToken(ApiToken token, String plaintextKey) {
    }

    private static final RowMapper<ApiToken> TOKEN_MAPPER = (rs, rowNum) -> {
        Timestamp exp = rs.getTimestamp("expires_at");
        return new ApiToken(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("name"),
                rs.getString("token_hash"),
                rs.getString("token_prefix"),
                rs.getInt("rpm_limit"),
                rs.getInt("tpm_limit"),
                rs.getLong("remain_quota"),
                rs.getBoolean("unlimited_quota"),
                rs.getInt("status"),
                exp != null ? exp.toInstant() : null,
                rs.getInt("version"),
                rs.getTimestamp("created_at").toInstant()
        );
    };

    private final JdbcTemplate jdbc;
    private final QuotaRepository quotaRepository;

    public TokenAuthService(JdbcTemplate jdbc, QuotaRepository quotaRepository) {
        this.jdbc = jdbc;
        this.quotaRepository = quotaRepository;
    }

    public CreatedToken createToken(long userId, String name, int rpmLimit, int tpmLimit) {
        quotaRepository.findUserById(userId)
                .orElseThrow(() -> new GatewayException(HttpStatus.NOT_FOUND, "user_not_found", "User not found: " + userId));

        String plaintext = TokenHashUtil.generatePlaintextKey();
        String hash = TokenHashUtil.sha256Hex(plaintext);
        String prefix = TokenHashUtil.prefixOf(plaintext);

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    """
                    INSERT INTO api_tokens (user_id, name, token_hash, token_prefix, rpm_limit, tpm_limit, remain_quota, unlimited_quota, status, version)
                    VALUES (?, ?, ?, ?, ?, ?, 0, 1, 1, 0)
                    """,
                    new String[]{"id"}
            );
            ps.setLong(1, userId);
            ps.setString(2, name);
            ps.setString(3, hash);
            ps.setString(4, prefix);
            ps.setInt(5, rpmLimit);
            ps.setInt(6, tpmLimit);
            return ps;
        }, keyHolder);

        long id = ((Number) keyHolder.getKeys().get("id")).longValue();
        ApiToken token = jdbc.query(
                "SELECT id, user_id, name, token_hash, token_prefix, rpm_limit, tpm_limit, remain_quota, unlimited_quota, status, expires_at, version, created_at FROM api_tokens WHERE id = ?",
                TOKEN_MAPPER,
                id
        ).stream().findFirst().orElseThrow();

        return new CreatedToken(token, plaintext);
    }

    public AuthContext authenticate(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new GatewayException(HttpStatus.UNAUTHORIZED, "missing_api_key", "Missing or malformed Authorization: Bearer <key>");
        }
        String rawKey = authorizationHeader.substring("Bearer ".length()).trim();
        if (rawKey.isEmpty()) {
            throw new GatewayException(HttpStatus.UNAUTHORIZED, "missing_api_key", "API key is empty");
        }

        String hash = TokenHashUtil.sha256Hex(rawKey);
        List<ApiToken> tokens = jdbc.query(
                "SELECT id, user_id, name, token_hash, token_prefix, rpm_limit, tpm_limit, remain_quota, unlimited_quota, status, expires_at, version, created_at FROM api_tokens WHERE token_hash = ?",
                TOKEN_MAPPER,
                hash
        );
        ApiToken token = tokens.stream().findFirst()
                .orElseThrow(() -> new GatewayException(HttpStatus.UNAUTHORIZED, "invalid_api_key", "Invalid API key"));

        if (token.status() != 1) {
            throw new GatewayException(HttpStatus.UNAUTHORIZED, "token_disabled", "API key is disabled");
        }
        if (token.expiresAt() != null && token.expiresAt().isBefore(Instant.now())) {
            throw new GatewayException(HttpStatus.UNAUTHORIZED, "token_expired", "API key has expired");
        }

        UserAccount user = quotaRepository.findUserById(token.userId())
                .orElseThrow(() -> new GatewayException(HttpStatus.UNAUTHORIZED, "user_not_found", "Token owner does not exist"));

        if (user.status() != 1) {
            throw new GatewayException(HttpStatus.FORBIDDEN, "user_disabled", "User account is disabled");
        }

        return new AuthContext(user, token);
    }
}
