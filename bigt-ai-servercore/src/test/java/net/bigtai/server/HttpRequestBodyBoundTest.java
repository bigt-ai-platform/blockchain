package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 2026-12-22 review R-2: the body bound must run before Spring allocates
 * {@code @RequestBody byte[]}. A declared oversized Content-Length is rejected
 * without reading, and a chunked body with no declared length is capped while
 * it is read.
 */
class HttpRequestBodyBoundTest {

    @Test
    void anOversizedDeclaredContentLengthIsRejectedBeforeTheBodyIsRead() throws Exception {
        int max = RequestBodyLimit.MAX_REQUEST_BODY_BYTES;
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getContentLengthLong()).thenReturn((long) max + 1);
        when(request.getInputStream()).thenThrow(new AssertionError("the oversized body must not be read"));

        HttpServletResponse response = responseMock();
        int[] status = new int[] { -1 };
        doAnswer(inv -> {
            status[0] = inv.getArgument(0);
            return null;
        }).when(response).setStatus(anyInt());
        StringWriter body = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        boolean[] reached = new boolean[] { false };
        new RequestBodyLimitFilter().doFilter(request, response,
                (req, res) -> reached[0] = true);

        assertFalse(reached[0], "the handler must not be reached");
        assertEquals(413, status[0], "the caller receives a payload-too-large status");
    }

    @Test
    void anOversizedChunkedBodyIsRejectedBeforeFullAllocation() throws Exception {
        int max = RequestBodyLimit.MAX_REQUEST_BODY_BYTES;
        CountingInputStream raw = new CountingInputStream(max * 2L + 1024L);
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getContentLengthLong()).thenReturn(-1L);
        when(request.getInputStream()).thenReturn(raw);
        when(request.getCharacterEncoding()).thenReturn(StandardCharsets.UTF_8.name());

        HttpServletResponse response = responseMock();
        int[] status = new int[] { -1 };
        doAnswer(inv -> {
            status[0] = inv.getArgument(0);
            return null;
        }).when(response).setStatus(anyInt());
        when(response.getWriter()).thenReturn(new PrintWriter(new StringWriter()));

        new RequestBodyLimitFilter().doFilter(request, response, (req, res) -> {
            // Models Spring reading an unknown-length @RequestBody into memory.
            ((HttpServletRequest) req).getInputStream().readAllBytes();
        });

        assertEquals(413, status[0], "an oversized chunked body is rejected with 413");
        assertTrue(raw.consumed() <= (long) max + 1L,
                "the filter must stop the stream at the limit, consumed " + raw.consumed());
    }

    @Test
    void anUnderLimitChunkedBodyIsAccepted() throws Exception {
        byte[] payload = "hello-body".getBytes(StandardCharsets.UTF_8);
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getContentLengthLong()).thenReturn(-1L);
        when(request.getInputStream()).thenReturn(new ArrayStream(payload));
        when(request.getCharacterEncoding()).thenReturn(StandardCharsets.UTF_8.name());

        HttpServletResponse response = responseMock();
        byte[][] seen = new byte[1][];
        new RequestBodyLimitFilter().doFilter(request, response, (req, res) -> {
            seen[0] = ((HttpServletRequest) req).getInputStream().readAllBytes();
        });
        assertNotNull(seen[0]);
        assertEquals("hello-body", new String(seen[0], StandardCharsets.UTF_8));
    }

    private static HttpServletResponse responseMock() throws IOException {
        return mock(HttpServletResponse.class);
    }

    private static final class CountingInputStream extends ServletInputStream {
        private final long length;
        private long pos;

        CountingInputStream(long length) {
            this.length = length;
        }

        long consumed() {
            return pos;
        }

        @Override
        public int read() {
            if (pos >= length) {
                return -1;
            }
            pos++;
            return 'x';
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) {
                return 0;
            }
            if (pos >= length) {
                return -1;
            }
            int n = (int) Math.min(len, length - pos);
            for (int i = 0; i < n; i++) {
                b[off + i] = 'x';
            }
            pos += n;
            return n;
        }

        @Override
        public boolean isFinished() {
            return pos >= length;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class ArrayStream extends ServletInputStream {
        private final byte[] data;
        private int pos;

        ArrayStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            return pos >= data.length ? -1 : data[pos++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) {
                return 0;
            }
            if (pos >= data.length) {
                return -1;
            }
            int n = Math.min(len, data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public boolean isFinished() {
            return pos >= data.length;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            throw new UnsupportedOperationException();
        }
    }
}
