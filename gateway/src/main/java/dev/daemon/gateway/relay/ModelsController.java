package dev.daemon.gateway.relay;

import dev.daemon.gateway.auth.SkKeyFilter;
import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.mapper.ChannelMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class ModelsController {
    private final ChannelMapper channels;

    public ModelsController(ChannelMapper channels) { this.channels = channels; }

    @GetMapping("/v1/models")
    Map<String, Object> models(@RequestAttribute(SkKeyFilter.PRINCIPAL) TokenPrincipal principal) {
        // 能力表不保存模型创建时间，兼容字段用 0 表示未知。
        var models = channels.availableModels(principal.groupName()).stream().filter(principal::allows)
                .map(model -> Map.of("id", model, "object", "model", "created", 0L, "owned_by", "gateway"))
                .toList();
        return Map.of("object", "list", "data", models);
    }
}
