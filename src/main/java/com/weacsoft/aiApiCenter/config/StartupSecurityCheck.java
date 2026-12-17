package com.weacsoft.aiApiCenter.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 启动时的安全自检。
 * <p>
 * 两类告警：
 * <ul>
 *   <li>{@code app.admin.auth-enabled=false} 时提示后台无认证暴露风险；</li>
 *   <li>{@code jaravel.key} / {@code app.jwt.secret} 仍是配置文件里的默认占位值时，
 *       提示会话密钥可被推算（生产必须经环境变量注入真实随机值）。</li>
 * </ul>
 */
@Configuration
public class StartupSecurityCheck {

    private static final Logger log = LoggerFactory.getLogger(StartupSecurityCheck.class);

    /** application.yml 中 jaravel.key 的默认占位值 */
    private static final String DEFAULT_JARAVEL_KEY = "please-set-JARAVEL_KEY-in-production";

    /** application.yml 中 app.jwt.secret 的默认占位值 */
    private static final String DEFAULT_JWT_SECRET = "change-me-in-production-32-bytes-min!!";

    @Bean
    public ApplicationRunner adminAuthSafetyNotice(AdminAccessProperties props,
                                                   @Value("${jaravel.key:}") String jaravelKey,
                                                   @Value("${app.jwt.secret:}") String jwtSecret) {
        return args -> {
            checkSecrets(jaravelKey, jwtSecret);

            if (props.isAuthEnabled()) {
                log.info("[security] 管理后台认证：已启用（统一身份认证 + 管理员校验）");
                return;
            }
            log.warn("");
            log.warn("==================== 安全警告 ====================");
            log.warn("管理后台认证已【关闭】：app.admin.auth-enabled=false");
            log.warn("任何能访问本端口的人都可以：");
            log.warn("  · 创建 / 删除 API Key（等于拿到调用模型的权限）");
            log.warn("  · 修改 GPU 后端地址与容量（可把流量导到任意地址）");
            log.warn("  · 查看全部配置");
            log.warn("这只应在本机联调时使用。对外暴露前必须设：");
            log.warn("  ADMIN_AUTH_ENABLED=true  （或 app.admin.auth-enabled: true）");
            log.warn("================================================");
            log.warn("");
        };
    }

    /**
     * 密钥占位符检查：默认值出现在生产配置里 = 会话可被伪造 / 解密。
     * 只告警不阻断（本地开发用默认值跑通流程是合理场景）。
     */
    private void checkSecrets(String jaravelKey, String jwtSecret) {
        boolean weakKey = jaravelKey == null || jaravelKey.isBlank()
                || DEFAULT_JARAVEL_KEY.equals(jaravelKey.trim());
        boolean weakJwt = jwtSecret == null || jwtSecret.isBlank()
                || DEFAULT_JWT_SECRET.equals(jwtSecret.trim());
        if (!weakKey && !weakJwt) {
            return;
        }
        log.warn("[security] 检测到默认占位密钥：{}{}。生产环境必须经环境变量注入真实随机值：",
                weakKey ? "jaravel.key（会话/加密主密钥）" : "",
                (weakKey && weakJwt) ? " 与 " : "",
                weakJwt ? "app.jwt.secret（JWT 签名密钥）" : "");
        log.warn("[security]   JARAVEL_KEY=<openssl rand -hex 32 的输出>");
        log.warn("[security]   JWT_SECRET=<openssl rand -hex 32 的输出>");
    }
}
