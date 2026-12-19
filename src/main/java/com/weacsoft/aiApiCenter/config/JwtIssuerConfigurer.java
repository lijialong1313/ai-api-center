package com.weacsoft.aiApiCenter.config;

import com.weacsoft.jaravel.vendor.jwt.JwtConfig;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 让 {@code jaravel.jwt.issuer} 配置真正生效。
 *
 * <p>vendor 0.1.3 的 {@code JwtAutoConfiguration#jwtConfig(..)} 装配 JwtConfig 时
 * 没有调用 {@link JwtConfig#setIssuer(String)}，且 {@code JwtProperties} 没有 issuer
 * 字段，导致 application.yml 里配的 {@code jaravel.jwt.issuer: ai-api-center} 被忽略，
 * 实际签发/校验都用框架默认值 {@code jaravel}。
 *
 * <p>本后处理器在 JwtConfig Bean 初始化完成后补一次 setIssuer，使配置生效；
 * 不改动 vendor 装配的其它逻辑（密钥回退、生产 fail-fast、ttl、黑名单、宽限期等）。
 * JwtService 依赖 JwtConfig，必然在其完成 BPP 后处理后才创建，签发与校验读到同一 issuer。
 *
 * <p>用 {@link Environment} 读配置而非 {@code @Value}，避免 BeanPostProcessor
 * 过早初始化时占位符尚未注入的时序问题。
 */
@Component
public class JwtIssuerConfigurer implements BeanPostProcessor {

    private final Environment environment;

    public JwtIssuerConfigurer(Environment environment) {
        this.environment = environment;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof JwtConfig jwtConfig) {
            String issuer = environment.getProperty("jaravel.jwt.issuer");
            if (issuer != null && !issuer.isBlank()) {
                jwtConfig.setIssuer(issuer);
            }
        }
        return bean;
    }
}
