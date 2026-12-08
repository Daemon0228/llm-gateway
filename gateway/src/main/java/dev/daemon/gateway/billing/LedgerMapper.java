package dev.daemon.gateway.billing;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Collection;
import java.util.List;

@Mapper
public interface LedgerMapper {
    @Update("""
            UPDATE quota_accounts SET quota=quota+#{delta}, version=version+1
             WHERE id=#{id} AND version=#{version}
            """)
    int adjust(long id, int version, long delta);

    @Insert("""
            INSERT INTO quota_ledger(account_id,type,delta_available,delta_frozen,balance_after,operator)
            VALUES(#{id},'ADJUST',#{delta},0,#{balance},#{operator})
            """)
    void appendAdjustment(long id, long delta, long balance, String operator);

    @Update("""
            UPDATE quota_accounts SET quota=quota-#{amount}, frozen_quota=frozen_quota+#{amount}
             WHERE id=#{id} AND quota>=#{amount}
            """)
    int reserve(long id, long amount);

    @Update("""
            UPDATE quota_accounts SET quota=quota+#{delta}, frozen_quota=frozen_quota-#{pre},
                                      used_quota=used_quota+#{cost}
             WHERE id=#{id}
            """)
    int settle(long id, long delta, long pre, long cost);

    @Select("SELECT quota FROM quota_accounts WHERE id=#{id}")
    long balance(long id);

    @Insert("""
            INSERT INTO quota_ledger(account_id,request_id,type,delta_available,delta_frozen,balance_after)
            VALUES(#{id},#{requestId},#{type},#{available},#{frozen},#{balance})
            """)
    void append(long id, String requestId, String type, long available, long frozen, long balance);

    @Insert("""
            <script>
            INSERT INTO quota_ledger(account_id,request_id,type,delta_available,delta_frozen,balance_after)
            SELECT id,#{requestId},#{type},#{available},#{frozen},quota
              FROM quota_accounts
             WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
             ORDER BY id
            </script>
            """)
    int appendAll(@Param("ids") Collection<Long> ids,
                  @Param("requestId") String requestId,
                  @Param("type") String type,
                  @Param("available") long available,
                  @Param("frozen") long frozen);

    @Select("""
            SELECT l.account_id, b.pre_charged
              FROM billing_records b
              JOIN quota_ledger l ON l.request_id=b.request_id AND l.type='RESERVE'
             WHERE b.request_id=#{requestId}
             ORDER BY l.account_id
            """)
    List<ReservedAccount> reservedSlice(String requestId);

    @Select("""
            SELECT id FROM quota_accounts
             WHERE owner_type=1 AND owner_id=#{deptId}
             ORDER BY shard_index
            """)
    List<Long> departmentShards(long deptId);

    @Select("""
            SELECT id, shard_index, quota, version
              FROM quota_accounts
             WHERE id=#{id}
             FOR UPDATE
            """)
    LockedAccount lockAccount(long id);

    @Update("UPDATE quota_accounts SET quota=#{quota} WHERE id=#{id}")
    int updateQuota(@Param("id") long id, @Param("quota") long quota);

    @Insert("""
            INSERT INTO quota_ledger(account_id,type,delta_available,delta_frozen,balance_after,operator)
            VALUES(#{id},'REBALANCE',#{delta},0,#{balance},#{operator})
            """)
    void appendRebalance(@Param("id") long id,
                         @Param("delta") long delta,
                         @Param("balance") long balance,
                         @Param("operator") String operator);

    record ReservedAccount(long accountId, long preCharged) { }

    record LockedAccount(long id, int shardIndex, long quota, int version) { }
}
