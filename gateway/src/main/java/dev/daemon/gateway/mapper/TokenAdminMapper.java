package dev.daemon.gateway.mapper;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.apache.ibatis.annotations.*;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface TokenAdminMapper {
    String VIEW = """
            SELECT t.id, t.name, t.key_prefix, t.key_hash, t.account_id, t.rpm_limit, t.tpm_limit,
                   t.models, t.expires_at, t.status, t.auth_version, a.quota, a.frozen_quota, a.used_quota, a.version
              FROM tokens t LEFT JOIN quota_accounts a ON a.id=t.account_id
            """;

    @Select(VIEW + " WHERE t.user_id=#{user} ORDER BY t.id DESC")
    List<View> list(long user);

    @Select(VIEW + " WHERE t.user_id=#{user} AND t.id=#{id}")
    View owned(long user, long id);

    @Select("SELECT key_hash FROM tokens WHERE id=#{id} AND user_id=#{user} FOR UPDATE")
    String lockOwned(long user, long id);

    @Insert("""
            INSERT INTO tokens(user_id,name,key_hash,key_prefix,rpm_limit,tpm_limit,models,expires_at)
            VALUES(#{user},#{name},#{hash},#{prefix},#{rpm},#{tpm},#{models},#{expiry})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void create(NewToken token);

    @Update("""
            UPDATE tokens SET name=#{name}, rpm_limit=#{rpm}, tpm_limit=#{tpm},
                models=#{models}, expires_at=#{expiry}, status=#{status}, auth_version=auth_version+1
            WHERE id=#{id} AND user_id=#{user}
            """)
    void update(long user, long id, String name, int rpm, int tpm, String models, LocalDateTime expiry, int status);

    @Insert("INSERT INTO quota_accounts(owner_type,owner_id,quota) VALUES(3,#{token},#{quota})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void createAccount(NewAccount account);

    @Update("UPDATE tokens SET account_id=#{account} WHERE id=#{id}")
    void bind(long id, long account);

    @Insert("""
            INSERT INTO quota_ledger(account_id,type,delta_available,delta_frozen,balance_after,operator)
            VALUES(#{id},'ALLOCATE',#{quota},0,#{quota},#{operator})
            """)
    void allocate(long id, long quota, String operator);

    record View(long id, String name, String keyPrefix, @JsonIgnore String keyHash, Long accountId,
                int rpmLimit, int tpmLimit, String models, LocalDateTime expiresAt, int status,
                @JsonIgnore long authVersion,
                @JsonSerialize(using=ToStringSerializer.class) Long quota,
                @JsonSerialize(using=ToStringSerializer.class) Long frozenQuota,
                @JsonSerialize(using=ToStringSerializer.class) Long usedQuota, Integer version) { }

    final class NewToken {
        public Long id;
        public final long user;
        public final String name, hash, prefix, models;
        public final int rpm, tpm;
        public final LocalDateTime expiry;

        public NewToken(long user, String name, String hash, String prefix, int rpm, int tpm,
                        String models, LocalDateTime expiry) {
            this.user = user;
            this.name = name;
            this.hash = hash;
            this.prefix = prefix;
            this.rpm = rpm;
            this.tpm = tpm;
            this.models = models;
            this.expiry = expiry;
        }
    }

    final class NewAccount {
        public Long id;
        public final long token, quota;
        public NewAccount(long token, long quota) { this.token = token; this.quota = quota; }
    }
}
