package com.shoppilot.backend.common.validation;

import com.shoppilot.backend.dto.LoginRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

class CredentialValidationTests {
    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void initialize() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void close() {
        factory.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"abcd", "ABCD", "1234", "a.b1", "ab_1", "a-b1", "a.b_c-d",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void acceptsFrozenUsernameFormat(String username) {
        assertThat(validator.validate(new LoginRequest(username, "test-password"))).isEmpty();
        assertThat(UsernameNormalizer.normalize(username)).isEqualTo(username.toLowerCase(Locale.ROOT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "abc", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", ".abc", "abc_", "a..b",
            "a._b", "a--b", "a-_b", " abcd", "abcd ", "ab cd", "abcd\n", "ab\tc", "中文abcd", "Ａbcd", "éabc"})
    void rejectsInvalidRawUsernameWithoutRepair(String username) {
        assertThat(validator.validate(new LoginRequest(username, "test-password"))).isNotEmpty();
    }

    @Test
    void normalizesAsciiCapitalIWithRootLocale() {
        assertThat(UsernameNormalizer.normalize("IIII_Admin")).isEqualTo("iiii_admin");
    }

    @Test
    void measuresUtf8BytesRatherThanCharacters() {
        assertThat(validator.validate(new LoginRequest("abcd", "a".repeat(72)))).isEmpty();
        assertThat(validator.validate(new LoginRequest("abcd", "a".repeat(73)))).isNotEmpty();
        assertThat(validator.validate(new LoginRequest("abcd", "密".repeat(24)))).isEmpty();
        assertThat(validator.validate(new LoginRequest("abcd", "密".repeat(25)))).isNotEmpty();
    }

    @Test
    void rejectsMissingEmptyAndMalformedUnicodePasswords() {
        assertThat(validator.validate(new LoginRequest("abcd", null))).isNotEmpty();
        assertThat(validator.validate(new LoginRequest("abcd", ""))).isNotEmpty();
        assertThat(validator.validate(new LoginRequest("abcd", "\uD800"))).isNotEmpty();
        assertThat(validator.validate(new LoginRequest(null, "password"))).isNotEmpty();
    }

    @Test
    void doesNotTrimOrNormalizePassword() {
        LoginRequest request = new LoginRequest("abcd", " pＡss word ");
        assertThat(validator.validate(request)).isEmpty();
        assertThat(request.password()).isEqualTo(" pＡss word ");
        assertThat(request.toString()).doesNotContain(request.password());
    }
}
