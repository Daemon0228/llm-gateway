package dev.daemon.gateway.admin;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.mapper.DepartmentMapper;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@SecurityRequirement(name="managementJwt")
public class DeptQuotaController {
    private final DepartmentService service;

    public DeptQuotaController(DepartmentService service) {
        this.service = service;
    }

    @PatchMapping("/api/dept/users/{id}/quota")
    public DepartmentMapper.QuotaAccountView adjustUserQuota(@PathVariable("id") long userId,
                                                             @RequestBody(required = false) AdminDepartmentController.QuotaAdjustRequest request,
                                                             @AuthenticationPrincipal AdminPrincipal principal) {
        if (request == null) {
            return service.adjustUserQuota(principal, userId, null, null);
        }
        return service.adjustUserQuota(principal, userId, request.version(), request.delta());
    }
}
