package dev.daemon.gateway.logging;

import dev.daemon.gateway.model.CallLogEntry;
import dev.daemon.gateway.model.CursorPage;
import dev.daemon.gateway.model.UsageAnalyticsSummary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

@Repository
public class CallLogRepository {

    private final JdbcTemplate jdbc;

    private static final RowMapper<CallLogEntry> MAPPER = (rs, rowNum) -> new CallLogEntry(
            rs.getLong("id"),
            rs.getString("request_id"),
            rs.getLong("user_id"),
            rs.getLong("token_id"),
            rs.getLong("channel_id"),
            rs.getString("model"),
            rs.getBoolean("stream"),
            rs.getInt("prompt_tokens"),
            rs.getInt("cached_prompt_tokens"),
            rs.getInt("cache_write_tokens"),
            rs.getInt("completion_tokens"),
            rs.getLong("cost_quota"),
            rs.getLong("latency_ms"),
            rs.getInt("http_status"),
            rs.getString("error_message"),
            rs.getTimestamp("created_at").toInstant()
    );

    public CallLogRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void batchInsert(List<CallLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(
                """
                INSERT INTO call_logs (
                    request_id, user_id, token_id, channel_id, model, stream,
                    prompt_tokens, cached_prompt_tokens, cache_write_tokens, completion_tokens,
                    cost_quota, latency_ms, http_status, error_message, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                entries,
                entries.size(),
                (ps, e) -> {
                    ps.setString(1, e.requestId());
                    ps.setLong(2, e.userId());
                    ps.setLong(3, e.tokenId());
                    ps.setLong(4, e.channelId());
                    ps.setString(5, e.model());
                    ps.setInt(6, e.stream() ? 1 : 0);
                    ps.setInt(7, e.promptTokens());
                    ps.setInt(8, e.cachedPromptTokens());
                    ps.setInt(9, e.cacheWriteTokens());
                    ps.setInt(10, e.completionTokens());
                    ps.setLong(11, e.costQuota());
                    ps.setLong(12, e.latencyMs());
                    ps.setInt(13, e.httpStatus());
                    ps.setString(14, e.errorMessage());
                    ps.setTimestamp(15, Timestamp.from(e.createdAt() != null ? e.createdAt() : Instant.now()));
                }
        );
    }

    /**
     * Keyset / cursor pagination avoiding deep OFFSET scans on large call_logs tables.
     * Uses explicit expanded predicate for H2 MySQL-mode & MySQL 8 compatibility.
     */
    public CursorPage<CallLogEntry> findByUserCursor(long userId, String cursor, int limit) {
        int pageSize = Math.max(1, Math.min(limit, 100));
        int fetchSize = pageSize + 1;

        List<CallLogEntry> rows;
        if (cursor == null || cursor.isBlank()) {
            rows = jdbc.query(
                    """
                    SELECT id, request_id, user_id, token_id, channel_id, model, stream,
                           prompt_tokens, cached_prompt_tokens, cache_write_tokens, completion_tokens,
                           cost_quota, latency_ms, http_status, error_message, created_at
                    FROM call_logs
                    WHERE user_id = ?
                    ORDER BY created_at DESC, id DESC
                    LIMIT ?
                    """,
                    MAPPER,
                    userId,
                    fetchSize
            );
        } else {
            DecodedCursor decoded = decodeCursor(cursor);
            Timestamp cursorTs = Timestamp.from(decoded.createdAt());
            rows = jdbc.query(
                    """
                    SELECT id, request_id, user_id, token_id, channel_id, model, stream,
                           prompt_tokens, cached_prompt_tokens, cache_write_tokens, completion_tokens,
                           cost_quota, latency_ms, http_status, error_message, created_at
                    FROM call_logs
                    WHERE user_id = ?
                      AND (created_at < ? OR (created_at = ? AND id < ?))
                    ORDER BY created_at DESC, id DESC
                    LIMIT ?
                    """,
                    MAPPER,
                    userId,
                    cursorTs,
                    cursorTs,
                    decoded.id(),
                    fetchSize
            );
        }

        boolean hasMore = rows.size() > pageSize;
        List<CallLogEntry> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
        String nextCursor = null;
        if (hasMore && !pageItems.isEmpty()) {
            CallLogEntry last = pageItems.get(pageItems.size() - 1);
            nextCursor = encodeCursor(last.createdAt(), last.id());
        }
        return new CursorPage<>(pageItems, hasMore, nextCursor);
    }

    /**
     * Half-open date-range SQL aggregation [startInclusive, endExclusive) keeping (user_id, created_at) index usable.
     */
    public UsageAnalyticsSummary aggregateUsage(long userId, Instant startInclusive, Instant endExclusive) {
        Timestamp startTs = Timestamp.from(startInclusive);
        Timestamp endTs = Timestamp.from(endExclusive);

        List<UsageAnalyticsSummary.ModelBreakdown> byModel = jdbc.query(
                """
                SELECT model,
                       COUNT(*) AS calls,
                       COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens,
                       COALESCE(SUM(cached_prompt_tokens), 0) AS cached_prompt_tokens,
                       COALESCE(SUM(completion_tokens), 0) AS completion_tokens,
                       COALESCE(SUM(cost_quota), 0) AS cost_quota
                FROM call_logs
                WHERE user_id = ?
                  AND created_at >= ?
                  AND created_at < ?
                GROUP BY model
                ORDER BY cost_quota DESC
                """,
                (rs, rowNum) -> new UsageAnalyticsSummary.ModelBreakdown(
                        rs.getString("model"),
                        rs.getLong("calls"),
                        rs.getLong("prompt_tokens"),
                        rs.getLong("cached_prompt_tokens"),
                        rs.getLong("completion_tokens"),
                        rs.getLong("cost_quota")
                ),
                userId, startTs, endTs
        );

        long totalCalls = 0L;
        long totalPrompt = 0L;
        long totalCached = 0L;
        long totalCompletion = 0L;
        long totalCost = 0L;
        for (UsageAnalyticsSummary.ModelBreakdown m : byModel) {
            totalCalls += m.calls();
            totalPrompt += m.promptTokens();
            totalCached += m.cachedPromptTokens();
            totalCompletion += m.completionTokens();
            totalCost += m.costQuota();
        }
        double cacheHitRate = totalPrompt == 0L ? 0.0 : (double) totalCached / totalPrompt;
        return new UsageAnalyticsSummary(
                userId,
                totalCalls,
                totalPrompt,
                totalCached,
                totalCompletion,
                totalCost,
                cacheHitRate,
                byModel
        );
    }

    private String encodeCursor(Instant createdAt, long id) {
        String raw = createdAt.toEpochMilli() + ":" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private DecodedCursor decodeCursor(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = raw.split(":", 2);
            return new DecodedCursor(Instant.ofEpochMilli(Long.parseLong(parts[0])), Long.parseLong(parts[1]));
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid pagination cursor");
        }
    }

    private record DecodedCursor(Instant createdAt, long id) {
    }
}
