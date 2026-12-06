package dev.daemon.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(UpstreamConfiguration.Settings.class)
public class UpstreamConfiguration {
    @ConfigurationProperties("gateway.upstream")
    public record Settings(@DefaultValue("3s") Duration connectTimeout, @DefaultValue("30s") Duration requestTimeout,
                           @DefaultValue("10s") Duration responseStartTimeout) {
        public Settings {
            if (connectTimeout.isNegative() || connectTimeout.isZero() || requestTimeout.isNegative()
                    || requestTimeout.isZero() || responseStartTimeout.isNegative() || responseStartTimeout.isZero()) {
                throw new IllegalArgumentException("Upstream timeouts must be positive");
            }
        }
    }

    @Bean(destroyMethod = "shutdownNow")
    HttpClient upstreamHttpClient(Settings settings) {
        return HttpClient.newBuilder().connectTimeout(settings.connectTimeout())
                .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService upstreamDeadlines() {
        var executor = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon(true).name("upstream-deadline").factory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
