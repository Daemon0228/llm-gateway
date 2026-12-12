package dev.daemon.gateway.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gateway.batch.enabled", havingValue = "true")
public class BatchQueues {
    static final String EXCHANGE = "gateway.batch";
    static final String MAIN = EXCHANGE + ".run";
    static final String DLQ = EXCHANGE + ".dead";

    @Bean
    Declarables topology() {
        var exchange = new DirectExchange(EXCHANGE);
        var bindings = new ArrayList<Declarable>();
        bindings.add(exchange);
        for (String route : List.of("run", "dead", "retry.1", "retry.10", "retry.60")) {
            var queue = QueueBuilder.durable(EXCHANGE + "." + route);
            if (route.startsWith("retry.")) {
                queue.ttl(Integer.parseInt(route.substring(6)) * 1000)
                        .deadLetterExchange(EXCHANGE).deadLetterRoutingKey("run");
            } else if ("run".equals(route)) {
                queue.deadLetterExchange(EXCHANGE).deadLetterRoutingKey("dead");
            }
            Queue target = queue.build();
            bindings.add(target);
            bindings.add(BindingBuilder.bind(target).to(exchange).with(route));
        }
        return new Declarables(bindings);
    }

    private final ObjectMapper json;
    private final BatchWorker worker;

    public BatchQueues(ObjectMapper json, BatchWorker worker,
                       @org.springframework.beans.factory.annotation.Value("${gateway.routing.max-in-flight:128}") int limit) {
        if (limit < 2) { throw new IllegalArgumentException("Batch requires at least two permits per channel"); }
        this.json = json;
        this.worker = worker;
    }

    @RabbitListener(id = "batchWorker", queues = MAIN, concurrency = "${gateway.batch.workers:2}",
            ackMode = "MANUAL", autoStartup = "${gateway.batch.consume:true}")
    public void receive(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        BatchMapper.Ticket ticket;
        try {
            ticket = json.readValue(message.getBody(), BatchMapper.Ticket.class);
            if (ticket == null || ticket.id() <= 0 || ticket.generation() < 0) {
                channel.basicReject(tag, false);
                return;
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            channel.basicReject(tag, false);
            return;
        }
        try {
            worker.process(ticket);
        } catch (RuntimeException transientFailure) {
            // 未提交时保留消息。已领取的项由租约回收，避免中途崩溃造成永久 RUNNING。
            channel.basicNack(tag, false, true);
            org.slf4j.LoggerFactory.getLogger(BatchQueues.class).warn("Batch delivery deferred item={} cause={}",
                    ticket.id(), transientFailure.getClass().getSimpleName());
        }
        channel.basicAck(tag, false);
    }
}
