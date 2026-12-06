package dev.daemon.gateway.billing;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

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

    @Select("""
            SELECT account_id FROM quota_ledger
             WHERE request_id=#{requestId} AND type='RESERVE' ORDER BY account_id
            """)
    List<Long> reservedAccounts(String requestId);
}
