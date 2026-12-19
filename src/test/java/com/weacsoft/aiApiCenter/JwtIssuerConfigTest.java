package com.weacsoft.aiApiCenter;

import com.weacsoft.jaravel.vendor.jwt.JwtConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 jaravel.jwt.issuer 配置真正生效（JwtIssuerConfigurer 的 BeanPostProcessor）。
 *
 * <p>vendor 0.1.3 装配 JwtConfig 时未调用 setIssuer，导致 application.yml 的
 * issuer 被忽略、实际用框架默认值 jaravel。本测试从 Spring 容器注入 JwtConfig，
 * 断言其 issuer 等于配置值，直接证明后处理器生效——而非仅验证能编译/启动。
 */
@SpringBootTest
@ActiveProfiles("test")
class JwtIssuerConfigTest {

    @Autowired
    private JwtConfig jwtConfig;

    @Autowired
    private Environment environment;

    @Test
    @DisplayName("JwtConfig.issuer 应等于 jaravel.jwt.issuer 配置值，而非 vendor 默认值")
    void issuerMatchesConfiguredValue() {
        String configured = environment.getProperty("jaravel.jwt.issuer");
        assertThat(configured).as("测试环境应能读到 jaravel.jwt.issuer 配置").isNotBlank();
        assertThat(jwtConfig.getIssuer())
                .as("JwtConfig 的 issuer 应来自配置（JwtIssuerConfigurer 后处理器已生效）")
                .isEqualTo(configured)
                .isNotEqualTo("jaravel");
    }
}
