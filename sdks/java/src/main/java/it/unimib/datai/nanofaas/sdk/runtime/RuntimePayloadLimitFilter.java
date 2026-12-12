package it.unimib.datai.nanofaas.sdk.runtime;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@SuppressWarnings("EmptyCatch") // Closing a timed-out request body is best-effort.
final class RuntimePayloadLimitFilter extends OncePerRequestFilter {
    private static final byte[] TOO_LARGE = ("{\"error\":{\"code\":\"RUNTIME_INPUT_TOO_LARGE\","
            + "\"message\":\"Runtime input exceeds configured byte limit\"}}")
            .getBytes(StandardCharsets.UTF_8);
    private static final byte[] READ_TIMEOUT = ("{\"error\":{\"code\":\"RUNTIME_BODY_READ_TIMEOUT\","
            + "\"message\":\"Runtime request body read timed out\"}}")
            .getBytes(StandardCharsets.UTF_8);
    private final int maxInputBytes;
    private final long bodyReadTimeoutMs;

    @Autowired
    RuntimePayloadLimitFilter(
            @Value("${nanofaas.input.max-bytes:${NANOFAAS_MAX_INPUT_BYTES:1048576}}") int maxInputBytes,
            @Value("${nanofaas.body.read.timeout-ms:${NANOFAAS_BODY_READ_TIMEOUT_MS:${NANOFAAS_BODY_READ_TIMEOUT:5000}}}") long bodyReadTimeoutMs) {
        if (maxInputBytes <= 0 || bodyReadTimeoutMs <= 0) {
            throw new IllegalArgumentException("max input bytes and body read timeout must be positive");
        }
        this.maxInputBytes = maxInputBytes;
        this.bodyReadTimeoutMs = bodyReadTimeoutMs;
    }

    RuntimePayloadLimitFilter(int maxInputBytes) { this(maxInputBytes, 5_000); }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!"POST".equalsIgnoreCase(request.getMethod()) || !"/invoke".equals(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }
        ServletInputStream input = request.getInputStream();
        if (!request.isAsyncSupported()) {
            byte[] body = blockingRead(input, response);
            if (body == null) return;
            if (body.length > maxInputBytes) reject(response, 413, TOO_LARGE);
            else chain.doFilter(new BufferedRequest(request, body), response);
            return;
        }

        // Consume buffered bytes directly. Never leave a worker blocked on a servlet
        // stream after the container is free to recycle its request buffers.
        long length = request.getContentLengthLong();
        if (length > maxInputBytes) {
            reject(response, 413, TOO_LARGE);
            return;
        }
        byte[] body = new byte[length < 0 ? 0 : (int) Math.min(length, 8192)];
        int offset = 0;
        while (offset < body.length && input.available() > 0) {
            int n = input.read(body, offset, body.length - offset);
            if (n <= 0) break;
            offset += n;
        }
        if (offset == length) {
            chain.doFilter(new BufferedRequest(request, body), response);
            return;
        }
        BufferedRequest buffered = new BufferedRequest(request, body);
        AsyncContext context = request.startAsync(buffered, response);
        // The container checks timeouts in coarse ticks. The reader enforces the
        // configured millisecond deadline, including when no further bytes arrive.
        context.setTimeout(0);
        BodyReader reader = new BodyReader(context, input, buffered, offset);
        input.setReadListener(reader);
        reader.timer.start();
    }

    private static void reject(HttpServletResponse response, int status, byte[] error) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getOutputStream().write(error);
    }

    private final class BodyReader implements ReadListener {
        private final AsyncContext context;
        private final ServletInputStream input;
        private final BufferedRequest request;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final long start = System.nanoTime();
        private final Thread timer = Thread.ofVirtual().name("nanofaas-body-deadline").unstarted(this::timeout);
        private boolean done;

        BodyReader(AsyncContext context, ServletInputStream input, BufferedRequest request, int offset) {
            this.context = context;
            this.input = input;
            this.request = request;
            bytes.write(request.body, 0, offset);
        }

        private void timeout() {
            try {
                TimeUnit.NANOSECONDS.sleep(TimeUnit.MILLISECONDS.toNanos(bodyReadTimeoutMs) - (System.nanoTime() - start));
                synchronized (this) {
                    if (!done) fail(408, READ_TIMEOUT);
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            } catch (IOException disconnected) {
                // fail() already completed the request.
            }
        }

        @Override public synchronized void onDataAvailable() throws IOException {
            byte[] chunk = new byte[Math.min(8192, maxInputBytes)];
            while (!done && input.isReady() && !input.isFinished()) {
                if (expired()) return;
                int n = input.read(chunk);
                if (n <= 0) return;
                if (n > maxInputBytes - bytes.size()) {
                    fail(413, TOO_LARGE);
                    return;
                }
                bytes.write(chunk, 0, n);
            }
        }

        private boolean expired() throws IOException {
            if (System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(bodyReadTimeoutMs)) return false;
            fail(408, READ_TIMEOUT);
            return true;
        }

        @Override public synchronized void onAllDataRead() throws IOException {
            if (done || expired()) return;
            done = true;
            timer.interrupt();
            request.body = bytes.toByteArray();
            context.dispatch();
        }

        private void fail(int status, byte[] error) throws IOException {
            done = true;
            if (Thread.currentThread() != timer) timer.interrupt();
            try {
                reject((HttpServletResponse) context.getResponse(), status, error);
            } finally {
                context.complete();
            }
        }

        @Override public synchronized void onError(Throwable error) {
            if (done) return;
            done = true;
            timer.interrupt();
            ((HttpServletResponse) context.getResponse()).setStatus(HttpServletResponse.SC_BAD_REQUEST);
            context.complete();
        }
    }

    private byte[] blockingRead(ServletInputStream input, HttpServletResponse response) throws ServletException, IOException {
        FutureTask<byte[]> read = new FutureTask<>(() -> input.readNBytes(maxInputBytes + 1));
        Thread reader = Thread.ofVirtual().name("nanofaas-body-reader").start(read);
        try {
            return read.get(bodyReadTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            read.cancel(true);
            reader.interrupt();
            response.setStatus(408);
            response.setContentType("application/json");
            response.getOutputStream().write(READ_TIMEOUT);
            try { input.close(); } catch (IOException _) { /* best effort: unblocks the reader */ }
            return null;
        } catch (InterruptedException ex) {
            read.cancel(true);
            reader.interrupt();
            try { input.close(); } catch (IOException _) { /* best effort: unblocks the reader */ }
            Thread.currentThread().interrupt();
            throw new ServletException("Interrupted while reading invocation body", ex);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof IOException ioException) throw ioException;
            throw new ServletException("Failed to read invocation body", ex.getCause());
        }
    }

    private static final class BufferedRequest extends HttpServletRequestWrapper {
        private byte[] body;
        private BufferedRequest(HttpServletRequest request, byte[] body) { super(request); this.body = body; }
        @Override public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public boolean isFinished() { return input.available() == 0; }
                @Override public boolean isReady() { return true; }
                // The body is already buffered, so a non-blocking reader can read it all at once.
                @Override public void setReadListener(ReadListener listener) {
                    try {
                        listener.onDataAvailable();
                        listener.onAllDataRead();
                    } catch (IOException failure) {
                        listener.onError(failure);
                    }
                }
                @Override public int read() { return input.read(); }
                @Override public int read(byte[] bytes, int off, int len) { return input.read(bytes, off, len); }
            };
        }
    }
}
