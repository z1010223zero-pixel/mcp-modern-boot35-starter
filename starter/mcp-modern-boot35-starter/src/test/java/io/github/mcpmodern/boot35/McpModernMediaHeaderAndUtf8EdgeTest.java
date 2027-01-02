package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.server.transport.HeaderAccessor;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class McpModernMediaHeaderAndUtf8EdgeTest {

    private static HeaderAccessor headersOf(Map<String, List<String>> map) {
        return new HeaderAccessor() {
            @Override
            public List<String> getHeader(String name) {
                return map.get(name);
            }

            @Override
            public List<String> getHeaderNames() {
                return List.copyOf(map.keySet());
            }
        };
    }

    @Test
    void validateMediaHeadersHandlesNullAndInvalidValuesWithoutNpe() throws Exception {
        // Null Content-Type returns 415 (not NPE)
        ServerTransportSecurityException nullCt = assertThrows(ServerTransportSecurityException.class,
                () -> McpModernServerAutoConfiguration.validateMediaHeaders(headersOf(Map.of())));
        assertEquals(415, nullCt.getStatusCode());

        // Multiple Content-Type values return 415
        ServerTransportSecurityException multiCt = assertThrows(ServerTransportSecurityException.class,
                () -> McpModernServerAutoConfiguration.validateMediaHeaders(headersOf(Map.of(
                        "Content-Type", List.of("application/json", "text/plain")))));
        assertEquals(415, multiCt.getStatusCode());

        // UTF-16 charset returns 415
        ServerTransportSecurityException utf16 = assertThrows(ServerTransportSecurityException.class,
                () -> McpModernServerAutoConfiguration.validateMediaHeaders(headersOf(Map.of(
                        "Content-Type", List.of("application/json; charset=UTF-16")))));
        assertEquals(415, utf16.getStatusCode());

        // Invalid Accept returns 400
        ServerTransportSecurityException badAccept = assertThrows(ServerTransportSecurityException.class,
                () -> McpModernServerAutoConfiguration.validateMediaHeaders(headersOf(Map.of(
                        "Content-Type", List.of("application/json"),
                        "Accept", List.of("not-a-valid-media-type")))));
        assertEquals(400, badAccept.getStatusCode());

        // Valid UTF-8 Content-Type with null Accept passes cleanly
        assertDoesNotThrow(() -> McpModernServerAutoConfiguration.validateMediaHeaders(headersOf(Map.of(
                "Content-Type", List.of("application/json; charset=utf-8")))));
    }

    @Test
    void framingFilterRejectsTruncatedUtf8AtEofAndAcceptsSplitMultibyteUtf8() throws Exception {
        var filter = new McpModernServerAutoConfiguration().mcpModernFramingFilter().getFilter();

        // 1. Truncated multibyte sequence at EOF -> HTTP 400
        byte[] truncated = new byte[]{'{', '"', 'a', '"', ':', '"', (byte) 0xE2, (byte) 0x82};
        AtomicInteger sentError = new AtomicInteger(0);
        filter.doFilter(mockPost(truncated), mockRes(sentError), (req, res) -> {
            byte[] buf = new byte[16];
            ServletInputStream in = req.getInputStream();
            while (in.read(buf, 0, 1) != -1) {
                // drain
            }
        });
        assertEquals(400, sentError.get());

        // 2. Valid multibyte UTF-8 read 1 byte at a time across chunk boundaries -> succeeds cleanly
        byte[] valid = "{\"ok\":\"你好\"}".getBytes(StandardCharsets.UTF_8);
        AtomicInteger validError = new AtomicInteger(0);
        ByteArrayOutputStream readOut = new ByteArrayOutputStream();
        FilterChain readOneByte = (req, res) -> {
            ServletInputStream in = req.getInputStream();
            int b;
            while ((b = in.read()) != -1) {
                readOut.write(b);
            }
        };
        filter.doFilter(mockPost(valid), mockRes(validError), readOneByte);
        assertEquals(0, validError.get());
        assertEquals("{\"ok\":\"你好\"}", readOut.toString(StandardCharsets.UTF_8));
    }

    private static HttpServletRequest mockPost(byte[] body) {
        return (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMethod" -> "POST";
                    case "getInputStream" -> new ServletInputStream() {
                        private int pos = 0;

                        @Override
                        public int read(byte[] b, int off, int len) throws IOException {
                            if (pos >= body.length) return -1;
                            int n = Math.min(len, body.length - pos);
                            System.arraycopy(body, pos, b, off, n);
                            pos += n;
                            return n;
                        }

                        @Override
                        public int read() throws IOException {
                            return pos >= body.length ? -1 : Byte.toUnsignedInt(body[pos++]);
                        }

                        @Override public boolean isFinished() { return pos >= body.length; }
                        @Override public boolean isReady() { return true; }
                        @Override public void setReadListener(ReadListener readListener) {}
                    };
                    default -> null;
                }
        );
    }

    private static HttpServletResponse mockRes(AtomicInteger sentError) {
        return (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> {
                    if ("sendError".equals(method.getName())) {
                        sentError.set((Integer) args[0]);
                    }
                    return null;
                }
        );
    }
}
