package dev.daemon.gateway.admin;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.billing.QuotaAdjustmentService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.mapper.AdminUserMapper;
import dev.daemon.gateway.mapper.DepartmentMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DepartmentService {
    private final DepartmentMapper departments;
    private final AdminUserMapper users;
    private final QuotaAdjustmentService adjustments;

    public DepartmentService(DepartmentMapper departments,
                             AdminUserMapper users,
                             QuotaAdjustmentService adjustments) {
        this.departments = departments;
        this.users = users;
        this.adjustments = adjustments;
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
        var account = new DepartmentMapper.NewAccount(row.getId(), initial);
        departments.insertDepartmentAccount(account);
        departments.bindAccount(row.getId(), account.getId());
        if (initial > 0) {
            // 初始预算必须同事务写 ALLOCATE 流水，保证新建部门当天即满足对账不变量。
            departments.appendInitialAllocation(account.getId(), initial, operator);
        }
        return departments.findById(row.getId());
    }

    @Transactional
    public DepartmentMapper.QuotaAccountView adjustDepartmentQuota(long deptId,
                                                                   Integer version,
                                                                   Long delta,
                                                                   String operator) {
        validateAdjustment(version, delta);
        var department = departments.findById(deptId);
        if (department == null) {
            throw new GatewayException(404, "department_not_found", "Department does not exist");
        }
        adjustments.adjust(department.accountId(), version, delta, operator);
        return departments.findAccountById(department.accountId());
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
}
