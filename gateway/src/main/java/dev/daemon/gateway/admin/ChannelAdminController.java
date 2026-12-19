package dev.daemon.gateway.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.relay.Channel;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.relay.ChannelSelector;
import dev.daemon.gateway.relay.ChatRequest;
import dev.daemon.gateway.relay.UpstreamClient;
import dev.daemon.gateway.mapper.ChannelAdminMapper;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static dev.daemon.gateway.admin.AdminInput.*;

@RestController
@RequestMapping("/api/admin/channels")
@SecurityRequirement(name="managementJwt")
public class ChannelAdminController {
    private final ChannelAdminMapper mapper;
    private final ChannelKeyCipher cipher;
    private final ChannelSelector selector;
    private final UpstreamClient upstream;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    public ChannelAdminController(ChannelAdminMapper mapper, ChannelKeyCipher cipher, ChannelSelector selector,
                                  UpstreamClient upstream, ObjectMapper json, PlatformTransactionManager transactions) {
        this.mapper = mapper;
        this.cipher = cipher;
        this.selector = selector;
        this.upstream = upstream;
        this.json = json;
        this.tx = new TransactionTemplate(transactions);
    }

    @GetMapping
    public List<View> list() {
        var abilities = mapper.abilities().stream().collect(Collectors.groupingBy(ChannelAdminMapper.Ability::channelId));
        return mapper.list().stream().map(row -> view(row, abilities.getOrDefault(row.id(), List.of()))).toList();
    }

    @PostMapping
    public ResponseEntity<View> create(@RequestBody Input input) {
        return ResponseEntity.status(201).body(save(input, false));
    }

    @PatchMapping
    public View update(@RequestBody Input input) {
        return save(input, true);
    }

    private View save(Input input, boolean edit) {
        if (edit && (input.id() == null || input.id() <= 0)) { throw invalid("Channel id is required"); }
        var result = tx.execute(status -> {
            var old = edit ? requireChannel(mapper.lock(input.id())) : null;
            String name = required(input.name() != null ? input.name() : old == null ? null : old.name(), 64, "Channel name");
            String type = required(input.type() != null ? input.type() : old == null ? null : old.type(), 16, "Provider type");
            if (!Set.of("openai", "deepseek", "mock").contains(type)) { throw invalid("Unsupported channel type"); }
            String url = required(input.baseUrl() != null ? input.baseUrl() : old == null ? null : old.baseUrl(), 255, "Base URL");
            try { UpstreamClient.completionsUri(url); }
            catch (GatewayException invalidUrl) { throw invalid("Base URL must be an HTTP or HTTPS endpoint without credentials"); }
            byte[] encrypted = input.apiKey() == null && old != null ? old.apiKeyEnc()
                    : cipher.encrypt(required(input.apiKey(), 160, "Upstream API key"));
            int priority = input.priority() != null ? input.priority() : old == null ? 0 : old.priority();
            int weight = nonnegative(input.weight(), old == null ? 1 : old.weight(), "Weight");
            int nextStatus = input.status() != null ? input.status() : old == null ? 1 : old.status();
            if (nextStatus < 1 || nextStatus > 3) { throw invalid("Status must be 1, 2 or 3"); }
            var row = new ChannelAdminMapper.Write(edit ? input.id() : null, name, type, url, encrypted,
                    priority, weight, nextStatus);
            List<Ability> bindings = input.abilities() == null && edit
                    ? mapper.abilitiesFor(input.id()).stream().map(this::ability).toList()
                    : validate(input.abilities());
            if (edit) {
                mapper.update(row);
                mapper.unbind(row.id);
            } else {
                mapper.insert(row);
            }
            for (var binding : bindings) {
                mapper.bind(row.id, binding.groupName(), binding.model(), priority, weight, binding.enabled());
            }
            return row.id;
        });
        selector.configurationChanged(result);
        return view(requireChannel(mapper.find(result)), mapper.abilitiesFor(result));
    }

    @PostMapping("/{id}/test")
    public Probe test(@PathVariable long id) {
        var row = requireChannel(mapper.find(id));
        var ability = mapper.abilitiesFor(id).stream().filter(a -> a.enabled() == 1).findFirst()
                .orElseThrow(() -> invalid("Channel has no enabled model"));
        var body = json.createObjectNode().put("model", ability.model()).put("max_tokens", 1);
        body.putArray("messages").addObject().put("role","user").put("content","ping");
        var channel = new Channel(row.id(), row.baseUrl(), row.apiKeyEnc(), row.priority(), row.weight());
        long start = System.nanoTime();
        try {
            var response = upstream.open(channel, ChatRequest.parse(body),
                    java.util.UUID.randomUUID().toString().replace("-", ""), Duration.ofSeconds(15));
            try (var stream = response.body()) {
                return new Probe(response.statusCode() == 200, response.statusCode(), elapsed(start));
            }
        } catch (IOException unavailable) {
            return new Probe(false, null, elapsed(start));
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return new Probe(false, null, elapsed(start));
        }
    }

    private long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start); }

    private ChannelAdminMapper.Row requireChannel(ChannelAdminMapper.Row row) {
        if (row == null) { throw new GatewayException(404, "channel_not_found", "Channel does not exist"); }
        return row;
    }

    private List<Ability> validate(List<Ability> input) {
        if (input == null || input.isEmpty() || input.size() > 128) { throw invalid("Provide 1 to 128 channel abilities"); }
        var seen = new java.util.HashSet<String>();
        return input.stream().map(binding -> {
            if (binding == null) { throw invalid("Invalid channel ability"); }
            String group = required(binding.groupName(), 32, "Group");
            String model = required(binding.model(), 64, "Model");
            int enabled = binding.enabled() == null ? 1 : binding.enabled();
            if ((enabled != 0 && enabled != 1) || !seen.add((group+"\n"+model).toLowerCase(Locale.ROOT))) {
                throw invalid("Duplicate or invalid channel ability");
            }
            return new Ability(group, model, enabled);
        }).toList();
    }

    private Ability ability(ChannelAdminMapper.Ability row) {
        return new Ability(row.groupName(), row.model(), row.enabled());
    }

    private View view(ChannelAdminMapper.Row row, List<ChannelAdminMapper.Ability> bindings) {
        var health = selector.health(row.id());
        return new View(row.id(), row.name(), row.type(), row.baseUrl(), row.priority(), row.weight(), row.status(),
                selector.circuitState(row.id()), health.ewmaLatencyMs(), health.ewmaErrorRate(), health.samples(),
                bindings.stream().map(this::ability).toList());
    }

    public record Ability(String groupName, String model, Integer enabled) { }
    public record Input(Long id, String name, String type, String baseUrl,
                        @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) String apiKey,
                        Integer priority, Integer weight, Integer status, List<Ability> abilities) { }
    public record View(long id, String name, String type, String baseUrl, int priority, int weight, int status,
                       String circuitState, Double ewmaLatencyMs, Double ewmaErrorRate, long healthSamples,
                       List<Ability> abilities) { }
    public record Probe(boolean reachable, Integer upstreamStatus, long latencyMs) { }
}
