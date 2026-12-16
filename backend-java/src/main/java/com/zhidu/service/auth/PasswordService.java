package com.zhidu.service.auth;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 密码哈希。
 *
 * <p>用 BCrypt 而不是 SHA-256：BCrypt 自带盐、内置工作因子，
 * 抗彩虹表和暴力枚举；SHA-256 加盐仍然太快，GPU 每秒能算几十亿次。
 *
 * <p>强度固定 10。种子数据里的哈希是 {@code $2a$10$} 前缀，
 * 强度必须一致才能对上——这是 $2a$ 格式里编码进哈希本身的。
 * 如果以后调强度，老用户的密码仍能验证（BCrypt 会读哈希里的强度），
 * 只是新密码用新强度。
 *
 * <p>{@link BCryptPasswordEncoder} 直接来自 spring-security-crypto，
 * 不依赖 Security 框架本体，所以不需要 {@code @Bean} 注册到过滤链里。
 */
@Service
public class PasswordService {

    private static final int STRENGTH = 10;

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(STRENGTH);

    public String hash(String rawPassword) {
        return encoder.encode(rawPassword);
    }

    /**
     * 校验。
     *
     * <p>哈希为空或格式非法时返回 false 而不是抛异常——
     * 种子数据被手工改坏、历史数据迁移出错都可能让这里收到脏值，
     * 抛异常会让登录接口 500，不如当作"密码不对"。
     */
    public boolean matches(String rawPassword, String encodedPassword) {
        if (rawPassword == null || encodedPassword == null || encodedPassword.isBlank()) {
            return false;
        }
        try {
            return encoder.matches(rawPassword, encodedPassword);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
