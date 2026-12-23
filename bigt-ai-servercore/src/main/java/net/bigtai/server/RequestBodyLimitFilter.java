package net.bigtai.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.utils.Json;

/**
 * Servlet-level body bound for the shared dispatcher (2026-12-22 review R-2).
 *
 * <p>Spring reads {@code @RequestBody byte[]} before the controller's length
 * check runs, so an unauthenticated oversized or chunked POST could exhaust
 * heap first. This filter rejects a declared oversized {@code Content-Length}
 * before any read and caps the input stream for a body whose length is not
 * declared (chunked transfer). The controller keeps its own length check as a
 * second guard.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestBodyLimitFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(RequestBodyLimitFilter.class);

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest httpRequest)
                || !(response instanceof HttpServletResponse httpResponse)) {
            chain.doFilter(request, response);
            return;
        }
        int limit = RequestBodyLimit.MAX_REQUEST_BODY_BYTES;
        long declared = httpRequest.getContentLengthLong();
        if (declared > limit) {
            reject(httpResponse, declared);
            return;
        }
        try {
            chain.doFilter(new LimitedBodyRequest(httpRequest, limit), response);
        } catch (IOException | ServletException e) {
            if (isTooLarge(e) && !httpResponse.isCommitted()) {
                log.warn("Rejected oversized request body from {}", httpRequest.getRemoteAddr());
                reject(httpResponse, -1L);
                return;
            }
            throw e;
        }
    }

    private static boolean isTooLarge(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof RequestBodyTooLargeException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static void reject(HttpServletResponse response, long declared) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        AbstractResponse body = ErrorResponse.create(100);
        body.setMessage(declared >= 0 ? "request body too large: " + declared : "request body too large");
        PrintWriter writer = response.getWriter();
        if (writer != null) {
            writer.write(Json.jsonmapper().writeValueAsString(body));
            writer.flush();
        }
    }

    /** Request wrapper that caps both the byte stream and the character reader. */
    private static final class LimitedBodyRequest extends HttpServletRequestWrapper {
        private final int limit;
        private ServletInputStream inputStream;
        private BufferedReader reader;

        LimitedBodyRequest(HttpServletRequest request, int limit) {
            super(request);
            this.limit = limit;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (inputStream == null) {
                inputStream = new BoundedServletInputStream(super.getInputStream(), limit);
            }
            return inputStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (reader == null) {
                String encoding = getCharacterEncoding();
                Charset charset = encoding == null ? StandardCharsets.ISO_8859_1 : Charset.forName(encoding);
                reader = new BufferedReader(new InputStreamReader(getInputStream(), charset));
            }
            return reader;
        }
    }

    /**
     * Streams at most {@code limit} bytes to the caller. Once the limit is
     * reached it probes one byte so an exactly-sized body still sees EOF, and
     * throws for any body that continues. No downstream buffer can grow past
     * the bound because the overflow byte is never returned.
     */
    private static final class BoundedServletInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private final long limit;
        private long consumed;
        private boolean eof;
        private boolean overflow;

        BoundedServletInputStream(ServletInputStream delegate, long limit) {
            this.delegate = delegate;
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            if (overflow) {
                throw new RequestBodyTooLargeException(limit);
            }
            if (eof) {
                return -1;
            }
            if (consumed >= limit) {
                int probe = delegate.read();
                if (probe < 0) {
                    eof = true;
                    return -1;
                }
                overflow = true;
                throw new RequestBodyTooLargeException(limit);
            }
            int b = delegate.read();
            if (b < 0) {
                eof = true;
                return -1;
            }
            consumed++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (overflow) {
                throw new RequestBodyTooLargeException(limit);
            }
            if (eof) {
                return -1;
            }
            if (consumed >= limit) {
                int probe = delegate.read();
                if (probe < 0) {
                    eof = true;
                    return -1;
                }
                overflow = true;
                throw new RequestBodyTooLargeException(limit);
            }
            int permitted = (int) Math.min((long) len, limit - consumed);
            int read = delegate.read(b, off, permitted);
            if (read < 0) {
                eof = true;
                return -1;
            }
            consumed += read;
            return read;
        }

        @Override
        public int available() throws IOException {
            long remaining = Math.max(0L, limit - consumed);
            return (int) Math.min(delegate.available(), remaining);
        }

        @Override
        public boolean isFinished() {
            return eof || overflow;
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            throw new UnsupportedOperationException("async request bodies are not bounded by this filter");
        }
    }

    /** Internal marker so the filter can turn an overflow into an explicit 413. */
    private static final class RequestBodyTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        RequestBodyTooLargeException(long limit) {
            super("request body exceeds " + limit + " bytes");
        }
    }
}
