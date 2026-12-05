package dev.daemon.gateway.routing;

import dev.daemon.gateway.model.Channel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

@Repository
public class ChannelRepository {

    private final JdbcTemplate jdbc;

    private static final RowMapper<Channel> MAPPER = (rs, rowNum) -> new Channel(
            rs.getLong("id"),
            rs.getString("name"),
            rs.getString("provider_type"),
            rs.getString("base_url"),
            rs.getString("api_key"),
            rs.getString("models"),
            rs.getInt("priority"),
            rs.getInt("weight"),
            rs.getInt("status"),
            rs.getTimestamp("created_at").toInstant()
    );

    public ChannelRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Channel create(String name, String providerType, String baseUrl, String apiKey, String models, int priority, int weight) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO channels (name, provider_type, base_url, api_key, models, priority, weight, status) VALUES (?, ?, ?, ?, ?, ?, ?, 1)",
                    new String[]{"id"}
            );
            ps.setString(1, name);
            ps.setString(2, providerType);
            ps.setString(3, baseUrl);
            ps.setString(4, apiKey);
            ps.setString(5, models);
            ps.setInt(6, priority);
            ps.setInt(7, weight);
            return ps;
        }, keyHolder);
        long id = ((Number) keyHolder.getKeys().get("id")).longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Channel> findById(long id) {
        return jdbc.query(
                "SELECT id, name, provider_type, base_url, api_key, models, priority, weight, status, created_at FROM channels WHERE id = ?",
                MAPPER,
                id
        ).stream().findFirst();
    }

    public List<Channel> findAllEnabled() {
        return jdbc.query(
                "SELECT id, name, provider_type, base_url, api_key, models, priority, weight, status, created_at FROM channels WHERE status = 1 ORDER BY priority DESC, id ASC",
                MAPPER
        );
    }

    public List<Channel> findAll() {
        return jdbc.query(
                "SELECT id, name, provider_type, base_url, api_key, models, priority, weight, status, created_at FROM channels ORDER BY priority DESC, id ASC",
                MAPPER
        );
    }
}
