package com.shoppilot.backend.config;

import com.shoppilot.backend.vo.LoginResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuthConfigTests {
    @Test
    void usesCostTwelveRandomSaltAndStandardPasswordMatching() {
        var encoder = new AuthConfig().passwordEncoder();
        String first = encoder.encode("test-password");
        String second = encoder.encode("test-password");
        assertThat(first).matches("\\$2[aby]\\$12\\$.*").isNotEqualTo(second);
        assertThat(encoder.matches("test-password", first)).isTrue();
        assertThat(encoder.matches("test-password", second)).isTrue();
        assertThat(encoder.matches("wrong-password", first)).isFalse();
    }

    @Test
    void generatesUtcMillisecondTimeAndRedactsResponseToken() {
        var clock = new AuthConfig().authClock();
        assertThat(clock.getZone().getId()).isEqualTo("Z");
        assertThat(clock.instant().getNano() % 1_000_000).isZero();
        assertThat(new LoginResponse("secret-token", "Bearer", 7200, null).toString())
                .doesNotContain("secret-token");
    }
}
