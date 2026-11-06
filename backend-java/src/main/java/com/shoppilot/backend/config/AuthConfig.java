package com.shoppilot.backend.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.ZoneOffset;

@Configuration(proxyBeanMethods = false)
public class AuthConfig {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    SecureRandom loginTokenRandom() {
        return new SecureRandom();
    }

    @Bean
    Clock authClock() {
        // 直接生成毫秒精度时间，不在持久化处理器中截断外部输入。
        return Clock.tickMillis(ZoneOffset.UTC);
    }
}
