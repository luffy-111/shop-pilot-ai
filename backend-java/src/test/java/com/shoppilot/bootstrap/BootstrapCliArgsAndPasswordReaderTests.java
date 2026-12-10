package com.shoppilot.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BootstrapCliArgsAndPasswordReaderTests {

    @Test
    void parsesValidArgumentsWithPasswordFile(@TempDir Path tempDir) throws Exception {
        Path pwFile = tempDir.resolve("bootstrap.pw");
        Files.writeString(pwFile, "  S3cure!Pass#2026  \r\n", StandardCharsets.UTF_8);

        BootstrapCliArgs parsed = BootstrapCliArgs.parse(new String[]{
                "--merchant-code", "M_PROD_01",
                "--merchant-name=旗舰示范店",
                "--username", "Shop_Admin.01",
                "--display-name=店长张三",
                "--password-file", pwFile.toString()
        });

        assertThat(parsed.helpRequested()).isFalse();
        assertThat(parsed.merchantCode()).isEqualTo("M_PROD_01");
        assertThat(parsed.merchantName()).isEqualTo("旗舰示范店");
        assertThat(parsed.username()).isEqualTo("Shop_Admin.01");
        assertThat(parsed.displayName()).isEqualTo("店长张三");
        assertThat(parsed.passwordSource()).isEqualTo(BootstrapCliArgs.PasswordSource.FILE);

        // 仅剥离单个末尾换行，绝不 trim 首尾空格。
        String password = BootstrapPasswordReader.readPassword(parsed, null, null);
        assertThat(password).isEqualTo("  S3cure!Pass#2026  ");
    }

    @Test
    void readsPasswordFromStdinStrippingAtMostOneTrailingNewline() {
        BootstrapCliArgs parsed = BootstrapCliArgs.parse(new String[]{
                "--merchant-code=M01",
                "--merchant-name=测试店",
                "--username=admin_01",
                "--display-name=管理员",
                "--password-stdin"
        });

        var stdin = new ByteArrayInputStream("StrongPass!12345\n".getBytes(StandardCharsets.UTF_8));
        String password = BootstrapPasswordReader.readPassword(parsed, null, stdin);
        assertThat(password).isEqualTo("StrongPass!12345");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "--password",
            "--password=SecretValue123!",
            "-p",
            "-p=SecretValue123!",
            "--admin-password=SecretValue123!",
            "--password-hash=$2a$12$abcdef"
    })
    void rejectsForbiddenPasswordCliArgumentsWithoutEchoingSecret(String forbiddenArg) {
        assertThatThrownBy(() -> BootstrapCliArgs.parse(new String[]{
                "--merchant-code=M01",
                "--merchant-name=测试店",
                "--username=admin_01",
                "--display-name=管理员",
                forbiddenArg,
                "SecretValue123!"
        }))
                .isInstanceOf(BootstrapException.class)
                .satisfies(ex -> {
                    BootstrapException be = (BootstrapException) ex;
                    assertThat(be.errorCode()).isEqualTo(BootstrapErrorCode.INVALID_ARGUMENT);
                    assertThat(be.getMessage()).doesNotContain("SecretValue123!");
                    assertThat(be.getMessage()).doesNotContain("$2a$12$");
                });
    }

    @Test
    void rejectsBothPasswordFileAndStdin() {
        assertThatThrownBy(() -> BootstrapCliArgs.parse(new String[]{
                "--merchant-code=M01",
                "--merchant-name=测试店",
                "--username=admin_01",
                "--display-name=管理员",
                "--password-file=/tmp/pw",
                "--password-stdin"
        }))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.INVALID_ARGUMENT);
    }

    @Test
    void rejectsConsoleModeWhenNoTtyIsAvailable() {
        BootstrapCliArgs parsed = BootstrapCliArgs.parse(new String[]{
                "--merchant-code=M01",
                "--merchant-name=测试店",
                "--username=admin_01",
                "--display-name=管理员"
        });

        assertThatThrownBy(() -> BootstrapPasswordReader.readPassword(parsed, null, null))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.INVALID_ARGUMENT);
    }

    @Test
    void validatesUsernameNormalizationAndStrictPasswordRules() {
        BootstrapRequest valid = new BootstrapRequest(
                "M_001", "示例商家", "Demo_Admin-01", "主管理员", "ValidPass!2026");
        assertThat(valid.validateAndNormalizeUsername()).isEqualTo("demo_admin-01");
        assertThat(valid.toString()).doesNotContain("ValidPass!2026").contains("[已脱敏]");

        // 用户名含空格、中文或连续符号均拒绝，不静默修正。
        assertValidationFails(new BootstrapRequest("M_001", "示例商家", " demo_admin", "主管理员", "ValidPass!2026"));
        assertValidationFails(new BootstrapRequest("M_001", "示例商家", "demo__admin", "主管理员", "ValidPass!2026"));
        assertValidationFails(new BootstrapRequest("M_001", "示例商家", "管理员01", "主管理员", "ValidPass!2026"));
        assertValidationFails(new BootstrapRequest("M_001", "示例商家", "abc", "主管理员", "ValidPass!2026"));

        // 密码少于 12 字符或超过 72 UTF-8 字节均拒绝，不截断。
        assertValidationFails(new BootstrapRequest("M_001", "示例商家", "demo_admin", "主管理员", "Short!123"));
        assertValidationFails(new BootstrapRequest("M_001", "示例商家", "demo_admin", "主管理员", "a".repeat(73)));
        // 25 个中文字符 = 75 UTF-8 字节 > 72，必须按字节拒绝。
        assertValidationFails(new BootstrapRequest("M_001", "示例商家", "demo_admin", "主管理员", "密".repeat(25)));
        // 72 字节边界允许通过。
        assertThat(new BootstrapRequest("M_001", "示例商家", "demo_admin", "主管理员", "a".repeat(72))
                .validateAndNormalizeUsername()).isEqualTo("demo_admin");

        // 商家名称首尾空白拒绝。
        assertValidationFails(new BootstrapRequest("M_001", " 示例商家", "demo_admin", "主管理员", "ValidPass!2026"));
        assertValidationFails(new BootstrapRequest("M 001", "示例商家", "demo_admin", "主管理员", "ValidPass!2026"));
    }

    @Test
    void helpFlagExitsZeroWithoutStartingSpringContext() {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int code = MerchantBootstrapApplication.run(
                new String[]{"--help"},
                null,
                null,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertThat(code).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("--merchant-code").contains("--password-file");
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void forbiddenPasswordArgExitsTwoWithoutLeakingSecretToStderr() {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        String secret = "UltraSecret!Password#999";
        int code = MerchantBootstrapApplication.run(
                new String[]{
                        "--merchant-code=M01",
                        "--merchant-name=测试店",
                        "--username=admin_01",
                        "--display-name=管理员",
                        "--password=" + secret
                },
                null,
                null,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertThat(code).isEqualTo(2);
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain(secret);
        assertThat(err.toString(StandardCharsets.UTF_8)).doesNotContain(secret).contains("INVALID_ARGUMENT");
    }

    private static void assertValidationFails(BootstrapRequest request) {
        assertThatThrownBy(request::validateAndNormalizeUsername)
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.VALIDATION_FAILED);
    }
}
