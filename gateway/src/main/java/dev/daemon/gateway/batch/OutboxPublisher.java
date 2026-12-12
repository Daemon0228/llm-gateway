package dev.daemon.gateway.batch;

import dev.daemon.gateway.config.ClusterJobs;
import dev.daemon.gateway.metrics.GatewayMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

@Service
@ConditionalOnProperty(name = "gateway.batch.enabled", havingValue = "true")
public class OutboxPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxPublisher.class);
    private final OutboxMapper outbox;
    private final BatchMapper items;
    private final RabbitTemplate rabbit;
    private final ClusterJobs jobs;
    private final TransactionTemplate tx;

    public OutboxPublisher(OutboxMapper outbox, BatchMapper items, RabbitTemplate rabbit, AmqpAdmin admin,
                           ClusterJobs jobs, GatewayMetrics metrics, PlatformTransactionManager manager) {
        this.outbox = outbox;
        this.items = items;
        this.rabbit = rabbit;
        this.jobs = jobs;
        this.tx = new TransactionTemplate(manager);
        metrics.setOutboxBacklogSupplier(outbox::pending);
        metrics.setDlqMessagesSupplier(() -> {
            var queue = admin.getQueueInfo(BatchQueues.DLQ);
            if (queue == null) { throw new IllegalStateException("DLQ unavailable"); }
            return queue.getMessageCount();
        });
    }

    @Scheduled(fixedDelayString = "${gateway.batch.publish-ms:200}", initialDelayString = "${gateway.batch.start-ms:200}")
    public void publish() {
        var events = tx.execute(txStatus -> {
            var ready = outbox.ready();
            for (var event : ready) { outbox.claim(event.id()); }
            return ready;
        });
        if (events == null) { return; }
        boolean unavailable = false;
        for (var event : events) {
            int attempt = event.attempts() + 1;
            if (!unavailable && confirmed(event)) {
                outbox.sent(event.id(), attempt);
            } else {
                // 一轮只等待一次连接超时，防止离线时整批串行等待。
                unavailable = true;
                outbox.defer(event.id(), attempt);
            }
        }
    }

    private boolean confirmed(OutboxMapper.Event event) {
        var correlation = new CorrelationData();
        var message = MessageBuilder.withBody(event.payload().getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT).build();
        try {
            rabbit.send(BatchQueues.EXCHANGE, event.eventType(), message, correlation);
            var confirm = correlation.getFuture().get(2, TimeUnit.SECONDS);
            return confirm.isAck() && correlation.getReturned() == null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            LOG.warn("Batch publish pending event={} cause={}", event.id(), unavailable.getClass().getSimpleName());
        }
        return false;
    }

    @Scheduled(fixedDelay = 15000)
    public void recover() {
        tx.executeWithoutResult(status -> {
            for (var ticket : items.expired()) {
                if (outbox.outstanding(Long.toString(ticket.id())) == 0) {
                    items.enqueue(ticket.id(), ticket.generation(), "run");
                }
            }
        });
    }

    @Scheduled(cron = "0 10 3 * * *", zone = "UTC")
    public void clean() {
        jobs.once("outbox-clean", () -> {
            while (outbox.clean() == 1000) { /* 每次独立提交，控制删除事务长度。 */ }
        });
    }
}
