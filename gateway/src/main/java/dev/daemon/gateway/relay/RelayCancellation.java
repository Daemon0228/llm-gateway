package dev.daemon.gateway.relay;

import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class RelayCancellation implements CallableProcessingInterceptor, AutoCloseable {
    private final AtomicReference<InputStream> upstream = new AtomicReference<>();
    private final AtomicReference<String> reason = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    void attach(InputStream input) throws IOException {
        upstream.set(input);
        // 超时可能先于连接建立，不能在取消后重新留下一个打开的响应体。
        if (closed.get()) {
            close();
            throw new IOException("Relay was cancelled");
        }
    }

    void cancel(String why) { reason.compareAndSet(null, why); close(); }
    String reason() { return reason.get(); }

    @Override
    public void close() {
        closed.set(true);
        InputStream input = upstream.getAndSet(null);
        if (input != null) {
            try { input.close(); } catch (IOException ignored) { }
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
