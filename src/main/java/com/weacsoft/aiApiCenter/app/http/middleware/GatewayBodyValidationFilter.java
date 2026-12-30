package com.weacsoft.aiApiCenter.app.http.middleware;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 网关 chat/completions 请求体前置校验（W200 D1，2026-12-30）。
 * <p>
 * jaravel-vendor 的 {@code RequestFactory.handleJsonRequest} 在控制器之前调用
 * {@code Json.parseToMap(body)}，畸形 JSON（{@code {not json}、纯文本、JSON 数组会先抛
 * 运行时异常变成 500，控制器里的 {@code validateChatRequest} 根本来不及执行。
 * 本过滤器在请求进入框架前读完并缓存原始 body：空 body / 非法 JSON / 非 JSON 对象
 * 直接按 OpenAI 兼容语义返回 400 {@code invalid_request_error}；合法请求原样包装回传，
 * 保证下游 {@code RequestFactory} 与网关透传拿到完全一致字节。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class GatewayBodyValidationFilter extends OncePerRequestFilter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CHAT_COMPLETIONS_PATH = "/v1/chat/completions";
    /** W216 P3-10：网关请求体读取上限（字节）。超限直接 413，防止恶意超大 body 打爆内存。 */
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path != null && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        String contentType = request.getContentType();
        if (!CHAT_COMPLETIONS_PATH.equals(path)
                || contentType == null || !contentType.contains("application/json")) {
            filterChain.doFilter(request, response);
            return;
        }

        // W216 P3-10：readAllBytes 无上限——恶意超大 body 会一次性读进堆内存。
        // 改为限长读取：累计超过 MAX_BODY_BYTES 即停，返回 413 拒绝。
        byte[] body;
        boolean oversize = false;
        try (var in = request.getInputStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) != -1) {
                if (buf.size() + n > MAX_BODY_BYTES) {
                    oversize = true;
                    break;
                }
                buf.write(chunk, 0, n);
            }
            body = buf.toByteArray();
        }
        if (oversize) {
            response.setStatus(413);
            response.setContentType("application/json;charset=utf-8");
            response.getWriter().write("{\"error\":{\"message\":\"请求体超过上限 "
                    + (MAX_BODY_BYTES / 1024 / 1024) + "MB\",\"type\":\"invalid_request_error\"}}");
            return;
        }
        String message = null;
        if (body.length == 0) {
            message = "请求体为空";
        } else {
            try {
                JsonNode root = MAPPER.readTree(body);
                if (root == null || !root.isObject()) {
                    message = "请求体必须是 JSON 对象";
                }
            } catch (Exception e) {
                message = "请求体不是合法 JSON";
            }
        }
        if (message != null) {
            response.setStatus(400);
            response.setContentType("application/json;charset=utf-8");
            response.getWriter().write("{\"error\":{\"message\":\"" + message
                    + "\",\"type\":\"invalid_request_error\"}}");
            return;
        }
        filterChain.doFilter(new CachedBodyRequest(request, body), response);
    }

    /** 把已读出的原始 body 回放给下游，避免输入流只能读一次。 */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // 同步请求体，无需异步读监听
                }

                @Override
                public int read() {
                    return in.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
