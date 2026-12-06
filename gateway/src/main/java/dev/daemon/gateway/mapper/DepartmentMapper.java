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

    @Insert("INSERT INTO quota_accounts (owner_type, owner_id, quota) VALUES (1, #{ownerId}, #{quota})")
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
            SELECT d.id, d.name, d.account_id, a.quota, a.frozen_quota, a.used_quota, a.version, d.status
              FROM departments d
              JOIN quota_accounts a ON a.id = d.account_id
             WHERE d.id = #{id}
            """)
    DepartmentView findById(long id);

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
        private final long quota;

        public NewAccount(long ownerId, long quota) {
            this.ownerId = ownerId;
            this.quota = quota;
        }
        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public long getOwnerId() { return ownerId; }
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
