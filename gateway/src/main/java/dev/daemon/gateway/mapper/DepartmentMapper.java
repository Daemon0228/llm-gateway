package dev.daemon.gateway.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface DepartmentMapper {
    @Insert("INSERT INTO departments (name, account_id) VALUES (#{name}, 0)")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insertDepartment(NewRow department);

    @Insert("""
            INSERT INTO quota_accounts (owner_type, owner_id, shard_index, quota)
            VALUES (1, #{ownerId}, #{shardIndex}, #{quota})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insertDepartmentAccount(NewAccount account);

    @Update("UPDATE departments SET account_id = #{accountId} WHERE id = #{id}")
    void bindAccount(@Param("id") long id, @Param("accountId") long accountId);

    @Insert("""
            INSERT INTO quota_ledger (account_id, type, delta_available, delta_frozen, balance_after, operator)
            VALUES (#{accountId}, 'ALLOCATE', #{amount}, 0, #{amount}, #{operator})
            """)
    void appendInitialAllocation(@Param("accountId") long accountId,
                                 @Param("amount") long amount,
                                 @Param("operator") String operator);

    @Select("""
            SELECT d.id,
                   d.name,
                   d.account_id,
                   COALESCE(SUM(a.quota), 0) AS quota,
                   COALESCE(SUM(a.frozen_quota), 0) AS frozen_quota,
                   COALESCE(SUM(a.used_quota), 0) AS used_quota,
                   COALESCE(MIN(a.version), 0) AS version,
                   d.status
              FROM departments d
              JOIN quota_accounts a ON a.owner_type = 1 AND a.owner_id = d.id
             WHERE d.id = #{id}
             GROUP BY d.id, d.name, d.account_id, d.status
            """)
    DepartmentView findById(long id);

    @Select("""
            SELECT d.account_id,
                   COALESCE(SUM(a.quota), 0) AS quota,
                   COALESCE(SUM(a.frozen_quota), 0) AS frozen_quota,
                   COALESCE(SUM(a.used_quota), 0) AS used_quota,
                   COALESCE(MIN(a.version), 0) AS version
              FROM departments d
              JOIN quota_accounts a ON a.owner_type = 1 AND a.owner_id = d.id
             WHERE d.id = #{deptId}
             GROUP BY d.account_id
            """)
    QuotaAccountView findDepartmentQuotaView(long deptId);

    @Select("""
            SELECT id AS account_id, quota, frozen_quota, used_quota, version
              FROM quota_accounts
             WHERE id = #{accountId}
            """)
    QuotaAccountView findAccountById(long accountId);

    final class NewRow {
        private Long id;
        private final String name;

        public NewRow(String name) { this.name = name; }
        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getName() { return name; }
    }

    final class NewAccount {
        private Long id;
        private final long ownerId;
        private final int shardIndex;
        private final long quota;

        public NewAccount(long ownerId, int shardIndex, long quota) {
            this.ownerId = ownerId;
            this.shardIndex = shardIndex;
            this.quota = quota;
        }
        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public long getOwnerId() { return ownerId; }
        public int getShardIndex() { return shardIndex; }
        public long getQuota() { return quota; }
    }

    record DepartmentView(
            long id,
            String name,
            long accountId,
            long quota,
            long frozenQuota,
            long usedQuota,
            int version,
            int status
    ) { }

    record QuotaAccountView(
            long accountId,
            long quota,
            long frozenQuota,
            long usedQuota,
            int version
    ) { }
}
