package dev.daemon.gateway.relay;

import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class RelayCancellation implements CallableProcessingInterceptor, AutoCloseable {
    private final AtomicReference<Attempt> current = new AtomicReference<>();
    private final AtomicReference<String> reason = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    Attempt beginAttempt() throws IOException {
        var attempt = new Attempt();
        current.set(attempt);
        if (closed.get()) {
            close();
            throw new IOException("Relay was cancelled");
        }
        return attempt;
    }

    void endAttempt(Attempt attempt) {
        current.compareAndSet(attempt, null);
        attempt.close();
    }

    void cancel(String why) { reason.compareAndSet(null, why); close(); }
    String reason() { return reason.get(); }

    @Override
    public void close() {
        closed.set(true);
        Attempt attempt = current.getAndSet(null);
        if (attempt != null) { attempt.close(); }
    }

    static final class Attempt implements AutoCloseable {
        private enum Phase { WAITING, WRITING, TIMED_OUT }

        private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.WAITING);
        private final AtomicReference<InputStream> upstream = new AtomicReference<>();
        private final AtomicBoolean closed = new AtomicBoolean();

        void attach(InputStream input) throws IOException {
            upstream.set(input);
            if (closed.get()) {
                close();
                throw new IOException("Upstream attempt was closed");
            }
        }

        void timeout() {
            // 超时任务只持有本次响应体，不能关闭下一次重试的连接。
            if (phase.compareAndSet(Phase.WAITING, Phase.TIMED_OUT)) { close(); }
        }

        boolean timedOut() { return phase.get() == Phase.TIMED_OUT; }
        boolean startedWriting() { return phase.get() == Phase.WRITING; }

        void beginWriting() throws IOException {
            if (!phase.compareAndSet(Phase.WAITING, Phase.WRITING) || closed.get()) {
                throw new IOException("Upstream attempt was closed");
            }
        }

        @Override
        public void close() {
            closed.set(true);
            InputStream input = upstream.getAndSet(null);
            if (input != null) {
                try { input.close(); } catch (IOException ignored) { }
            }
        }
    }

    @Override
    public <T> Object handleTimeout(NativeWebRequest request, Callable<T> task) {
        cancel("upstream_timeout");
        return RESULT_NONE;
    }

    @Override
    public <T> Object handleError(NativeWebRequest request, Callable<T> task, Throwable error) {
        cancel("client_abort");
        return RESULT_NONE;
    }

    @Override
    public <T> void afterCompletion(NativeWebRequest request, Callable<T> task) { close(); }
}
