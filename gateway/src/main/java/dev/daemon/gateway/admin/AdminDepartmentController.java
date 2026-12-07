package dev.daemon.gateway.admin;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.mapper.DepartmentMapper;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@SecurityRequirement(name="managementJwt")
public class AdminDepartmentController {
    private final DepartmentService service;

    public AdminDepartmentController(DepartmentService service) {
        this.service = service;
    }

    @PostMapping("/api/admin/departments")
    public ResponseEntity<DepartmentMapper.DepartmentView> create(@RequestBody CreateDepartmentRequest request,
                                                                  @AuthenticationPrincipal AdminPrincipal principal) {
        if (request == null) {
            return ResponseEntity.badRequest().build();
        }
        var created = service.createDepartment(request.name(), request.initialQuota(), principal.username());
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PatchMapping("/api/admin/departments/{id}/quota")
    public DepartmentMapper.QuotaAccountView adjustQuota(@PathVariable("id") long deptId,
                                                         @RequestBody QuotaAdjustRequest request,
                                                         @AuthenticationPrincipal AdminPrincipal principal) {
        if (request == null) {
            return service.adjustDepartmentQuota(deptId, null, null, principal.username());
        }
        return service.adjustDepartmentQuota(deptId, request.version(), request.delta(), principal.username());
    }

    public record CreateDepartmentRequest(String name, Long initialQuota) { }
    public record QuotaAdjustRequest(Integer version, Long delta) { }

    @PatchMapping("/api/admin/departments")
    public DepartmentMapper.QuotaAccountView adjust(@RequestBody DepartmentQuota body,
                                                     @AuthenticationPrincipal AdminPrincipal principal) {
        if (body.id() == null || body.id() <= 0) { throw AdminInput.invalid("Department id is required"); }
        return service.adjustDepartmentQuota(body.id(), body.version(), body.delta(), principal.username());
    }

    public record DepartmentQuota(Long id, Integer version, Long delta) { }
}
