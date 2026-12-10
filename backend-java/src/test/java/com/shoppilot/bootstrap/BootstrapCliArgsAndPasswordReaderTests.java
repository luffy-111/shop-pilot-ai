package com.shoppilot.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BootstrapCliArgsAndPasswordReaderTests {

    @Test
    void parsesValidDualAdminArgumentsWithDistinctPasswordFiles(@TempDir Path tempDir) throws Exception {
        Path merchantPwFile = tempDir.resolve("merchant-admin.pw");
        Path systemPwFile = tempDir.resolve("system-admin.pw");
        Files.writeString(merchantPwFile, "  Merch!Pass#2026  \r\n", StandardCharsets.UTF_8);
        Files.writeString(systemPwFile, "SysRoot!Pass#2026\n", StandardCharsets.UTF_8);

        BootstrapCliArgs parsed = BootstrapCliArgs.parse(new String[]{
                "--merchant-code", "qiang-shop",
                "--merchant-name=强A的店铺",
                "--username", "Qiang",
                "--display-name=强A",
                "--system-admin-username", "Shop-Root",
                "--system-admin-display-name=Shop管理员",
                "--password-file", merchantPwFile.toString(),
                "--system-admin-password-file", systemPwFile.toString()
        });

        assertThat(parsed.helpRequested()).isFalse();
        assertThat(parsed.merchantCode()).isEqualTo("qiang-shop");
        assertThat(parsed.merchantName()).isEqualTo("强A的店铺");
        assertThat(parsed.merchantAdminUsername()).isEqualTo("Qiang");
        assertThat(parsed.merchantAdminDisplayName()).isEqualTo("强A");
        assertThat(parsed.systemAdminUsername()).isEqualTo("Shop-Root");
        assertThat(parsed.systemAdminDisplayName()).isEqualTo("Shop管理员");
        assertThat(parsed.passwordSource()).isEqualTo(BootstrapCliArgs.PasswordSource.FILES);

        BootstrapPasswordReader.DualPasswords passwords = BootstrapPasswordReader.readPasswords(parsed, null);
        // 仅剥离单个末尾换行，绝不 trim 首尾空格。
        assertThat(passwords.merchantAdminPassword()).isEqualTo("  Merch!Pass#2026  ");
        assertThat(passwords.systemAdminPassword()).isEqualTo("SysRoot!Pass#2026");
        assertThat(passwords.toString()).doesNotContain("Merch!Pass#2026").doesNotContain("SysRoot!Pass#2026");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "--password",
            "--password=SecretValue123!",
            "-p",
            "-p=SecretValue123!",
            "-pSecretValue123!",
            "-pMySecret123",
            "-p=MySecret123",
            "--admin-password=SecretValue123!",
            "--merchant-admin-password=SecretValue123!",
            "--system-admin-password=SecretValue123!",
            "--password-hash=$2a$12$abcdef"
    })
    void rejectsForbiddenPasswordCliArgumentsWithoutEchoingSecret(String forbiddenArg) {
        assertThatThrownBy(() -> BootstrapCliArgs.parse(new String[]{
                "--merchant-code=qiang-shop",
                "--merchant-name=强A的店铺",
                "--username=qiang",
                "--display-name=强A",
                "--system-admin-username=shop-root",
                "--system-admin-display-name=Shop管理员",
                forbiddenArg,
                "SecretValue123!"
        }))
                .isInstanceOf(BootstrapException.class)
                .satisfies(ex -> {
                    BootstrapException be = (BootstrapException) ex;
                    assertThat(be.errorCode()).isEqualTo(BootstrapErrorCode.INVALID_ARGUMENT);
                    assertThat(be.getMessage())
                            .doesNotContain("SecretValue123!")
                            .doesNotContain("MySecret123")
                            .doesNotContain("$2a$12$");
                });
    }

    @Test
    void rejectsAttachedShortPasswordFlagAndPositionalSecretWithoutLeakingInExceptionOrCliOutput() {
        String secret = "MySecret123";
        String[][] forbiddenInvocations = new String[][]{
                new String[]{
                        "--merchant-code=qiang-shop",
                        "--merchant-name=强A的店铺",
                        "--username=qiang",
                        "--display-name=强A",
                        "--system-admin-username=shop-root",
                        "--system-admin-display-name=Shop管理员",
                        "-p" + secret
                },
                new String[]{
                        "--merchant-code=qiang-shop",
                        "--merchant-name=强A的店铺",
                        "--username=qiang",
                        "--display-name=强A",
                        "--system-admin-username=shop-root",
                        "--system-admin-display-name=Shop管理员",
                        "-p=" + secret
                },
                new String[]{
                        "--merchant-code=qiang-shop",
                        "--merchant-name=强A的店铺",
                        "--username=qiang",
                        "--display-name=强A",
                        "--system-admin-username=shop-root",
                        "--system-admin-display-name=Shop管理员",
                        "--password",
                        secret
                },
                new String[]{
                        "--merchant-code=qiang-shop",
                        "--merchant-name=强A的店铺",
                        "--username=qiang",
                        "--display-name=强A",
                        "--system-admin-username=shop-root",
                        "--system-admin-display-name=Shop管理员",
                        secret
                },
                new String[]{secret}
        };

        for (String[] args : forbiddenInvocations) {
            assertThatThrownBy(() -> BootstrapCliArgs.parse(args))
                    .isInstanceOf(BootstrapException.class)
                    .satisfies(ex -> {
                        BootstrapException be = (BootstrapException) ex;
                        assertThat(be.errorCode()).isEqualTo(BootstrapErrorCode.INVALID_ARGUMENT);
                        assertThat(be.getMessage()).doesNotContain(secret);
                    });

            var out = new ByteArrayOutputStream();
            var err = new ByteArrayOutputStream();
            int code = MerchantBootstrapApplication.run(
                    args,
                    null,
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8)
            );
            assertThat(code).isEqualTo(2);
            assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain(secret);
            assertThat(err.toString(StandardCharsets.UTF_8))
                    .contains("INVALID_ARGUMENT")
                    .doesNotContain(secret);
        }
    }

    @Test
    void rejectsSinglePasswordFileOrSharedPasswordFile(@TempDir Path tempDir) {
        Path pwFile = tempDir.resolve("only-one.pw");
        assertThatThrownBy(() -> BootstrapCliArgs.parse(new String[]{
                "--merchant-code=qiang-shop",
                "--merchant-name=强A的店铺",
                "--username=qiang",
                "--display-name=强A",
                "--system-admin-username=shop-root",
                "--system-admin-display-name=Shop管理员",
                "--password-file", pwFile.toString()
        }))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.INVALID_ARGUMENT);

        assertThatThrownBy(() -> BootstrapCliArgs.parse(new String[]{
                "--merchant-code=qiang-shop",
                "--merchant-name=强A的店铺",
                "--username=qiang",
                "--display-name=强A",
                "--system-admin-username=shop-root",
                "--system-admin-display-name=Shop管理员",
                "--password-file", pwFile.toString(),
                "--system-admin-password-file", pwFile.toString()
        }))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.INVALID_ARGUMENT);
    }

    @Test
    void rejectsConsoleModeSafelyWhenNoTtyIsAvailable() {
        BootstrapCliArgs parsed = BootstrapCliArgs.parse(new String[]{
                "--merchant-code=qiang-shop",
                "--merchant-name=强A的店铺",
                "--username=qiang",
                "--display-name=强A",
                "--system-admin-username=shop-root",
                "--system-admin-display-name=Shop管理员"
        });

        assertThatThrownBy(() -> BootstrapPasswordReader.readPasswords(parsed, null))
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.INVALID_ARGUMENT);
    }

    @Test
    void validatesDualUsernamesDistinctPasswordsAndStrictRules() {
        BootstrapRequest valid = new BootstrapRequest(
                "qiang-shop", "强A的店铺",
                "Qiang", "强A", "Merchant!Pass#2026",
                "Shop-Root", "Shop管理员", "SystemRoot!Pass#2026");
        BootstrapRequest.NormalizedUsernames normalized = valid.validateAndNormalizeUsernames();
        assertThat(normalized.merchantAdminUsername()).isEqualTo("qiang");
        assertThat(normalized.systemAdminUsername()).isEqualTo("shop-root");
        assertThat(valid.toString())
                .doesNotContain("Merchant!Pass#2026")
                .doesNotContain("SystemRoot!Pass#2026")
                .contains("[已脱敏]");

        // 两个管理员规范化用户名相同（忽略大小写）必须拒绝。
        assertValidationFails(new BootstrapRequest(
                "qiang-shop", "强A的店铺",
                "Shop-Root", "强A", "Merchant!Pass#2026",
                "shop-root", "Shop管理员", "SystemRoot!Pass#2026"));

        // 两个管理员密码相同必须拒绝。
        assertValidationFails(new BootstrapRequest(
                "qiang-shop", "强A的店铺",
                "qiang", "强A", "SameStrong!Pass#2026",
                "shop-root", "Shop管理员", "SameStrong!Pass#2026"));

        // 用户名含空格、中文、连续符号或过短均拒绝。
        assertValidationFails(new BootstrapRequest(
                "qiang-shop", "强A的店铺", " qiang", "强A", "Merchant!Pass#2026",
                "shop-root", "Shop管理员", "SystemRoot!Pass#2026"));
        assertValidationFails(new BootstrapRequest(
                "qiang-shop", "强A的店铺", "qiang", "强A", "Merchant!Pass#2026",
                "shop__root", "Shop管理员", "SystemRoot!Pass#2026"));
        assertValidationFails(new BootstrapRequest(
                "qiang-shop", "强A的店铺", "abc", "强A", "Merchant!Pass#2026",
                "shop-root", "Shop管理员", "SystemRoot!Pass#2026"));

        // 密码少于 12 字符或超过 72 UTF-8 字节均拒绝。
        assertValidationFails(new BootstrapRequest(
                "qiang-shop", "强A的店铺", "qiang", "强A", "Short!123",
                "shop-root", "Shop管理员", "SystemRoot!Pass#2026"));
        assertValidationFails(new BootstrapRequest(
                "qiang-shop", "强A的店铺", "qiang", "强A", "Merchant!Pass#2026",
                "shop-root", "Shop管理员", "密".repeat(25)));
        assertValidationFails(new BootstrapRequest(
                "qiang-shop", "强A的店铺", "qiang", "强A", "a".repeat(73),
                "shop-root", "Shop管理员", "SystemRoot!Pass#2026"));
    }

    @Test
    void helpFlagExitsZeroWithoutStartingSpringContext() {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int code = MerchantBootstrapApplication.run(
                new String[]{"--help"},
                null,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertThat(code).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8))
                .contains("--merchant-code")
                .contains("--system-admin-username")
                .contains("--system-admin-display-name");
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void forbiddenPasswordArgExitsTwoWithoutLeakingSecretToStderr() {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        String secret = "UltraSecret!Password#999";
        int code = MerchantBootstrapApplication.run(
                new String[]{
                        "--merchant-code=qiang-shop",
                        "--merchant-name=强A的店铺",
                        "--username=qiang",
                        "--display-name=强A",
                        "--system-admin-username=shop-root",
                        "--system-admin-display-name=Shop管理员",
                        "--system-admin-password=" + secret
                },
                null,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)
        );
        assertThat(code).isEqualTo(2);
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain(secret);
        assertThat(err.toString(StandardCharsets.UTF_8)).doesNotContain(secret).contains("INVALID_ARGUMENT");
    }

    private static void assertValidationFails(BootstrapRequest request) {
        assertThatThrownBy(request::validateAndNormalizeUsernames)
                .isInstanceOf(BootstrapException.class)
                .extracting(ex -> ((BootstrapException) ex).errorCode())
                .isEqualTo(BootstrapErrorCode.VALIDATION_FAILED);
    }
}
