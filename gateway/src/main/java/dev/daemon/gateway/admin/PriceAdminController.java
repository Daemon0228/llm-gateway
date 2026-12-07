package dev.daemon.gateway.admin;

import dev.daemon.gateway.mapper.PriceAdminMapper;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/admin/prices")
@SecurityRequirement(name="managementJwt")
public class PriceAdminController {
    private final PriceAdminMapper mapper;
    public PriceAdminController(PriceAdminMapper mapper) { this.mapper = mapper; }

    @GetMapping
    public List<PriceAdminMapper.View> list() { return mapper.list(); }

    @PutMapping
    public PriceAdminMapper.View put(@RequestBody Input input) {
        String model = AdminInput.required(input.model(), 64, "Model");
        if (input.inputPrice() == null || input.inputPrice() < 0
                || input.outputPrice() == null || input.outputPrice() < 0
                || input.cachedInputPrice() != null && input.cachedInputPrice() < 0) {
            throw AdminInput.invalid("Provide non-negative integer model prices");
        }
        mapper.save(model, input.inputPrice(), input.outputPrice(), input.cachedInputPrice());
        return mapper.find(model);
    }

    public record Input(String model, Long inputPrice, Long outputPrice, Long cachedInputPrice) { }
}
