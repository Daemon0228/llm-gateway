package dev.daemon.gateway.admin;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.billing.LedgerMapper;
import dev.daemon.gateway.billing.QuotaAdjustmentService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.mapper.AdminUserMapper;
import dev.daemon.gateway.mapper.DepartmentMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

@Service
public class DepartmentService {
    private final DepartmentMapper departments;
    private final AdminUserMapper users;
    private final LedgerMapper ledger;
    private final QuotaAdjustmentService adjustments;
    private final int deptShards;

    public DepartmentService(DepartmentMapper departments,
                             AdminUserMapper users,
                             LedgerMapper ledger,
                             QuotaAdjustmentService adjustments,
                             // V2 迁移不会拆分存量部门；dept-shards 配置仅决定此后新建部门创建的子账户数。
                             @Value("${gateway.billing.dept-shards:8}") int deptShards) {
        if (deptShards < 1) {
            throw new IllegalStateException("gateway.billing.dept-shards must be at least 1");
        }
        this.departments = departments;
        this.users = users;
        this.ledger = ledger;
        this.adjustments = adjustments;
        this.deptShards = deptShards;
    }

    @Transactional
    public DepartmentMapper.DepartmentView createDepartment(String rawName, Long initialQuota, String operator) {
        if (rawName == null || rawName.isBlank()) {
            throw new GatewayException(400, "invalid_request", "Department name is required");
        }
        String name = rawName.trim();
        if (name.codePointCount(0, name.length()) > 64) {
            throw new GatewayException(400, "invalid_request", "Department name must be at most 64 characters");
        }
        long initial = initialQuota == null ? 0L : initialQuota;
        if (initial < 0) {
            throw new GatewayException(400, "invalid_request", "Initial department quota cannot be negative");
        }
        var row = new DepartmentMapper.NewRow(name);
        try {
            departments.insertDepartment(row);
        } catch (DuplicateKeyException duplicate) {
            throw new GatewayException(409, "department_already_exists", "Department name already exists");
        }
        long base = initial / deptShards;
        int rem = (int) (initial % deptShards);
        for (int shard = 0; shard < deptShards; shard++) {
            long shardQuota = base + (shard < rem ? 1L : 0L);
            var account = new DepartmentMapper.NewAccount(row.getId(), shard, shardQuota);
            departments.insertDepartmentAccount(account);
            if (shard == 0) {
                departments.bindAccount(row.getId(), account.getId());
            }
            if (shardQuota > 0) {
                // 初始预算必须同事务写 ALLOCATE 流水，保证新建部门全部子账户当天即满足对账不变量。
                departments.appendInitialAllocation(account.getId(), shardQuota, operator);
            }
        }
        return departments.findById(row.getId());
    }

    @Transactional
    public DepartmentMapper.QuotaAccountView adjustDepartmentQuota(long deptId,
                                                                   Integer version,
                                                                   Long delta,
                                                                   String operator) {
        validateAdjustment(version, delta);
        validateOperator(operator);
        var department = departments.findById(deptId);
        if (department == null) {
            throw new GatewayException(404, "department_not_found", "Department does not exist");
        }
        var shardIds = ledger.departmentShards(deptId);
        if (shardIds == null || shardIds.isEmpty()) {
            throw new GatewayException(503, "invalid_quota_accounts", "Department quota account does not exist");
        }
        if (shardIds.size() == 1) {
            adjustments.adjust(shardIds.getFirst(), version, delta, operator);
            return departments.findDepartmentQuotaView(deptId);
        }

        var sortedIds = shardIds.stream().sorted().toList();
        var lockedById = new HashMap<Long, LedgerMapper.LockedAccount>(sortedIds.size() * 2);
        // 按 account_id 升序锁定部门全部子账户，与在线预扣/再平衡保持一致的防死锁加锁偏序。
        for (long id : sortedIds) {
            var locked = ledger.lockAccount(id);
            if (locked == null || locked.version() != version) {
                throw new GatewayException(409, "quota_version_conflict",
                        "Reload the quota account before adjusting it");
            }
            lockedById.put(id, locked);
        }

        var orderedByShard = lockedById.values().stream()
                .sorted(Comparator.comparingInt(LedgerMapper.LockedAccount::shardIndex))
                .toList();
        var deltaByAccountId = distributeAdjustment(orderedByShard, delta);

        for (long id : sortedIds) {
            long shardDelta = deltaByAccountId.get(id);
            if (ledger.adjust(id, version, shardDelta) != 1) {
                throw new GatewayException(409, "quota_version_conflict",
                        "Reload the quota account before adjusting it");
            }
            if (shardDelta != 0) {
                long newBalance = Math.addExact(lockedById.get(id).quota(), shardDelta);
                ledger.appendAdjustment(id, shardDelta, newBalance, operator);
            }
        }
        return departments.findDepartmentQuotaView(deptId);
    }

    private static HashMap<Long, Long> distributeAdjustment(List<LedgerMapper.LockedAccount> shards, long delta) {
        int k = shards.size();
        var result = new HashMap<Long, Long>(k * 2);
        if (delta > 0) {
            long base = delta / k;
            int rem = (int) (delta % k);
            for (int i = 0; i < k; i++) {
                result.put(shards.get(i).id(), base + (i < rem ? 1L : 0L));
            }
            return result;
        }

        long remainingToDeduct = Math.negateExact(delta);
        long[] working = new long[k];
        for (int i = 0; i < k; i++) {
            working[i] = shards.get(i).quota();
        }
        // 调减预算时先从余额最高的正数子账户逐级削峰，保证总余额仍非负时不会把已消费较多的子账户扣成负数。
        while (remainingToDeduct > 0) {
            long maxPos = 0;
            int maxCount = 0;
            long secondPos = 0;
            for (long q : working) {
                if (q > maxPos) {
                    secondPos = maxPos;
                    maxPos = q;
                    maxCount = 1;
                } else if (q == maxPos && q > 0) {
                    maxCount++;
                } else if (q > secondPos) {
                    secondPos = q;
                }
            }
            if (maxPos <= 0) {
                break;
            }
            long step = maxPos - secondPos;
            long capacity = Math.multiplyExact(step, maxCount);
            if (remainingToDeduct >= capacity) {
                for (int i = 0; i < k; i++) {
                    if (working[i] == maxPos) {
                        working[i] = secondPos;
                    }
                }
                remainingToDeduct -= capacity;
            } else {
                long dropBase = remainingToDeduct / maxCount;
                int dropRem = (int) (remainingToDeduct % maxCount);
                int seen = 0;
                for (int i = 0; i < k; i++) {
                    if (working[i] == maxPos) {
                        long drop = dropBase + (seen < dropRem ? 1L : 0L);
                        working[i] -= drop;
                        seen++;
                    }
                }
                remainingToDeduct = 0;
            }
        }
        if (remainingToDeduct > 0) {
            long negBase = remainingToDeduct / k;
            int negRem = (int) (remainingToDeduct % k);
            for (int i = 0; i < k; i++) {
                working[i] = Math.subtractExact(working[i], negBase + (i < negRem ? 1L : 0L));
            }
        }
        for (int i = 0; i < k; i++) {
            result.put(shards.get(i).id(), Math.subtractExact(working[i], shards.get(i).quota()));
        }
        return result;
    }

    @Transactional
    public DepartmentMapper.QuotaAccountView adjustUserQuota(AdminPrincipal caller,
                                                             long targetUserId,
                                                             Integer version,
                                                             Long delta) {
        validateAdjustment(version, delta);
        var target = users.findById(targetUserId);
        if (target == null) {
            throw new GatewayException(404, "user_not_found", "User does not exist");
        }
        if (caller.role() != 10 && target.deptId() != caller.deptId()) {
            throw new GatewayException(403, "forbidden", "Cannot adjust quota for a user outside your department");
        }
        adjustments.adjust(target.accountId(), version, delta, caller.username());
        return departments.findAccountById(target.accountId());
    }

    private static void validateAdjustment(Integer version, Long delta) {
        if (version == null || version < 0) {
            throw new GatewayException(400, "invalid_request", "A non-negative version is required");
        }
        if (delta == null || delta == 0) {
            throw new GatewayException(400, "invalid_request", "A non-zero quota delta is required");
        }
    }

    private static void validateOperator(String operator) {
        if (operator == null || operator.isBlank() || operator.codePointCount(0, operator.length()) > 64) {
            throw new IllegalArgumentException("An operator of at most 64 characters is required");
        }
    }
}
