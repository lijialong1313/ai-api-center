package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.config.SsoProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 统一身份认证客户端（广州城市理工学院智慧校园认证系统，文档 v1.0.4）。
 * <p>
 * 本系统使用 OAuth2 授权码模式（文档第 1 章），流程：
 * <ol>
 *   <li>浏览器跳到认证系统的 {@code /application/oauth/redirect}（带 client_id / callbackUrl / redirect_uri）；</li>
 *   <li>用户在认证系统页面完成登录（验证码等由认证方处理，本系统不接触用户口令）；</li>
 *   <li>认证系统带 {@code code} 回调本系统的 {@code /admin/sso/callback}；</li>
 *   <li>服务端用 {@code code} 换 {@code access_token}；</li>
 *   <li>服务端用 {@code access_token} 取用户信息（学工号 / 姓名 / 部门 / 角色）。</li>
 * </ol>
 */
@Service
public class SsoService {

    private static final Logger log = LoggerFactory.getLogger(SsoService.class);

    /** 会话中保存本次登录发起时使用的 redirect_uri，保证「授权」与「换令牌」两端一致 */
    public static final String SESSION_REDIRECT_URI = "sso.redirect_uri";

    /** 连接认证系统超时（秒）：IdP 无响应时快速失败，不让浏览器挂在登录页 */
    private static final int CONNECT_TIMEOUT_SECONDS = 5;

    /** 读取认证系统超时（秒）：OAuth2 接口正常都在秒级，15s 足够宽松又不会无限挂起 */
    private static final int READ_TIMEOUT_SECONDS = 15;

    private final SsoProperties props;

    public SsoService(SsoProperties props) {
        this.props = props;
    }

    /**
     * 构造带连接 / 读取超时的 HTTP 客户端。
     * <p>
     * 认证系统不可达时，无超时的调用会让登录回调线程长时间挂起；
     * 显式超时保证故障能在秒级暴露并转为可读的错误页。
     */
    private RestClient buildHttpClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_SECONDS * 1000);
        factory.setReadTimeout(READ_TIMEOUT_SECONDS * 1000);
        return RestClient.builder()
                .baseUrl(props.getBaseUrl())
                .requestFactory(factory)
                .build();
    }

    /**
     * SSO 返回的用户身份。
     *
     * @param staffNo  学工号（文档的 number / uid）
     * @param name     姓名
     * @param college  部门
     * @param roleCode 文档的 role：教师是 0，学生是 1
     * @param roleName 文档的 roleName
     * @param allRoles 全部角色名列表
     */
    public record SsoUser(String staffNo, String name, String college,
                          String roleCode, String roleName, List<String> allRoles) {}

    /**
     * 步骤 1：构造跳转到统一身份认证的地址。
     *
     * @param redirectUri 认证系统回调本系统的绝对地址（需 urlencode 后放入）
     * @return 完整授权地址
     */
    public String buildAuthorizeUrl(String redirectUri) {
        String cb = urlEncode(props.getCallbackUrl());
        String ru = urlEncode(redirectUri);
        return props.getBaseUrl()
                + "/application/oauth/redirect"
                + "?client_id=" + urlEncode(props.getClientId())
                + "&callbackUrl=" + cb
                + "&redirect_uri=" + ru;
    }

    /**
     * 步骤 6 + 8：用授权码换 access_token，再用 token 取用户信息。
     *
     * @param code        认证系统回传的授权码（约 1 分钟有效）
     * @param redirectUri 与发起授权时完全一致的 redirect_uri
     * @return 用户身份
     * @throws SsoException 认证系统拒绝或返回结构异常时
     */
    @SuppressWarnings("unchecked")
    public SsoUser exchangeCode(String code, String redirectUri) {
        RestClient http = buildHttpClient();

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("client_id", props.getClientId());
        form.add("client_secret", props.getClientSecret());
        form.add("redirect_uri", redirectUri);

        Map<String, Object> token;
        try {
            token = http.post()
                    .uri("/api/application/oauth/token")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .body(Map.class);
        } catch (Exception e) {
            // 详情只进日志；面向用户的消息保持泛化，避免把内部异常细节回显到浏览器
            log.warn("[sso] 换取令牌失败: {}", e.getMessage(), e);
            throw new SsoException("统一认证服务暂时不可用，请稍后重试或联系管理员");
        }
        if (token == null) {
            log.warn("[sso] 换取令牌：认证系统返回空响应");
            throw new SsoException("统一认证返回异常，请稍后重试或联系管理员");
        }
        Object err = token.get("error");
        if (err != null) {
            // error_description 可能含内部细节，仅记日志
            log.warn("[sso] 认证系统拒绝授权: error={}, description={}", err, token.get("error_description"));
            throw new SsoException("统一认证拒绝了本次登录，请联系管理员核对应用配置");
        }
        String accessToken = str(token.get("access_token"));
        if (accessToken == null || accessToken.isBlank()) {
            log.warn("[sso] 换取令牌：响应中缺少 access_token");
            throw new SsoException("统一认证返回异常，请稍后重试或联系管理员");
        }

        Map<String, Object> data;
        try {
            MultiValueMap<String, String> single = new LinkedMultiValueMap<>();
            single.add("access_token", accessToken);
            data = http.post()
                    .uri("/api/application/oauth/data")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(single)
                    .retrieve()
                    .body(Map.class);
        } catch (Exception e) {
            log.warn("[sso] 获取用户信息失败: {}", e.getMessage(), e);
            throw new SsoException("统一认证服务暂时不可用，请稍后重试或联系管理员");
        }
        if (data == null) {
            log.warn("[sso] 获取用户信息：认证系统返回空响应");
            throw new SsoException("统一认证返回异常，请稍后重试或联系管理员");
        }
        Object derr = data.get("error");
        if (derr != null) {
            log.warn("[sso] 获取用户信息被拒: error={}, description={}", derr, data.get("error_description"));
            throw new SsoException("统一认证拒绝了本次登录，请联系管理员核对应用配置");
        }
        return toUser(data);
    }

    /**
     * 归一化认证系统回包，映射到 {@link SsoUser}。
     */
    private static SsoUser toUser(Map<String, Object> m) {
        String staffNo = firstNonNull(str(m.get("number")), str(m.get("uid")), str(m.get("account")));
        String name = str(m.get("name"));
        String college = firstNonNull(str(m.get("college")), str(m.get("eduPersonCollege")));
        String roleCode = str(m.get("role"));
        String roleName = str(m.get("roleName"));

        List<String> all = null;
        Object ar = m.get("allRole");
        if (ar instanceof List<?> list) {
            all = list.stream().map(SsoService::str).filter(v -> v != null).toList();
        } else {
            String arn = str(m.get("allRoleName"));
            if (arn != null && !arn.isBlank()) {
                all = List.of(arn.split(","));
            }
        }
        if (staffNo == null || staffNo.isBlank()) {
            throw new SsoException("统一认证未返回学工号");
        }
        return new SsoUser(staffNo, name, college, roleCode, roleName, all);
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String firstNonNull(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank() && !"null".equals(v)) {
                return v;
            }
        }
        return null;
    }

    /** 统一身份认证业务异常（消息可直接呈现给用户） */
    public static class SsoException extends RuntimeException {
        public SsoException(String message) {
            super(message);
        }
    }
}
