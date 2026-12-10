package com.shoppilot.bootstrap;

import java.nio.file.Path;
import java.util.Locale;

/**
 * 生产一次性双管理员初始化 CLI 参数解析器；严格拒绝任何通过命令行参数传入密码的行为。
 */
public record BootstrapCliArgs(
        boolean helpRequested,
        String merchantCode,
        String merchantName,
        String merchantAdminUsername,
        String merchantAdminDisplayName,
        String systemAdminUsername,
        String systemAdminDisplayName,
        PasswordSource passwordSource,
        Path merchantAdminPasswordFile,
        Path systemAdminPasswordFile
) {
    public enum PasswordSource {
        CONSOLE,
        FILES
    }

    public static BootstrapCliArgs parse(String[] args) {
        if (args == null || args.length == 0) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "缺少必需参数，请使用 --help 查看用法");
        }

        boolean help = false;
        String merchantCode = null;
        String merchantName = null;
        String merchantAdminUsername = null;
        String merchantAdminDisplayName = null;
        String systemAdminUsername = null;
        String systemAdminDisplayName = null;
        Path merchantAdminPasswordFile = null;
        Path systemAdminPasswordFile = null;

        for (int i = 0; i < args.length; i++) {
            String rawArg = args[i];
            if (rawArg == null || rawArg.isEmpty()) {
                throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "存在空命令行参数");
            }
            if ("--help".equals(rawArg) || "-h".equals(rawArg)) {
                help = true;
                continue;
            }
            if (isForbiddenPasswordOption(rawArg)) {
                // 严禁在异常或日志中回显参数值。
                throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                        "禁止通过命令行参数传递密码或密码哈希，请改用交互式终端输入或受保护密码文件");
            }

            OptionPair pair = parseOptionWithValue(args, i);
            i = pair.nextIndex();
            switch (pair.name()) {
                case "--merchant-code" -> merchantCode = assignOnce("--merchant-code", merchantCode, pair.value());
                case "--merchant-name" -> merchantName = assignOnce("--merchant-name", merchantName, pair.value());
                case "--username" -> merchantAdminUsername = assignOnce("--username", merchantAdminUsername, pair.value());
                case "--display-name" -> merchantAdminDisplayName = assignOnce("--display-name", merchantAdminDisplayName, pair.value());
                case "--system-admin-username" -> systemAdminUsername = assignOnce("--system-admin-username", systemAdminUsername, pair.value());
                case "--system-admin-display-name" -> systemAdminDisplayName = assignOnce("--system-admin-display-name", systemAdminDisplayName, pair.value());
                case "--password-file" -> {
                    String pathText = assignOnce("--password-file",
                            merchantAdminPasswordFile == null ? null : merchantAdminPasswordFile.toString(), pair.value());
                    if (pathText.isBlank()) {
                        throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "--password-file 路径不能为空");
                    }
                    merchantAdminPasswordFile = Path.of(pathText);
                }
                case "--system-admin-password-file" -> {
                    String pathText = assignOnce("--system-admin-password-file",
                            systemAdminPasswordFile == null ? null : systemAdminPasswordFile.toString(), pair.value());
                    if (pathText.isBlank()) {
                        throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                                "--system-admin-password-file 路径不能为空");
                    }
                    systemAdminPasswordFile = Path.of(pathText);
                }
                default -> throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                        "不支持的参数：" + pair.name());
            }
        }

        if (help) {
            return new BootstrapCliArgs(true, null, null, null, null, null, null,
                    PasswordSource.CONSOLE, null, null);
        }
        if ((merchantAdminPasswordFile == null) != (systemAdminPasswordFile == null)) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "--password-file 与 --system-admin-password-file 必须成对同时指定，或全部省略以使用交互式输入");
        }
        if (merchantAdminPasswordFile != null
                && merchantAdminPasswordFile.toAbsolutePath().normalize()
                .equals(systemAdminPasswordFile.toAbsolutePath().normalize())) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "商户管理员与平台超级管理员不能共用同一个密码文件");
        }
        if (merchantCode == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--merchant-code");
        }
        if (merchantName == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--merchant-name");
        }
        if (merchantAdminUsername == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--username");
        }
        if (merchantAdminDisplayName == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--display-name");
        }
        if (systemAdminUsername == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--system-admin-username");
        }
        if (systemAdminDisplayName == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--system-admin-display-name");
        }

        PasswordSource source = merchantAdminPasswordFile != null ? PasswordSource.FILES : PasswordSource.CONSOLE;
        return new BootstrapCliArgs(false, merchantCode, merchantName,
                merchantAdminUsername, merchantAdminDisplayName,
                systemAdminUsername, systemAdminDisplayName,
                source, merchantAdminPasswordFile, systemAdminPasswordFile);
    }

    public static String usageText() {
        return """
                ShopPilot AI 生产一次性双管理员初始化工具（Merchant + MERCHANT_ADMIN + SYSTEM_ADMIN）

                用法：
                  java -Dloader.main=com.shoppilot.bootstrap.MerchantBootstrapApplication -jar /app/app.jar \\
                    --merchant-code <CODE> \\
                    --merchant-name <NAME> \\
                    --username <MERCHANT_ADMIN_USERNAME> \\
                    --display-name <MERCHANT_ADMIN_DISPLAY_NAME> \\
                    --system-admin-username <SYSTEM_ADMIN_USERNAME> \\
                    --system-admin-display-name <SYSTEM_ADMIN_DISPLAY_NAME> \\
                    [--password-file <MERCHANT_ADMIN_PW_PATH> --system-admin-password-file <SYSTEM_ADMIN_PW_PATH>]

                密码安全输入方式（二选一，两个账号须使用不同密码，禁止通过命令行参数传递密码）：
                  1. 默认交互式终端输入（推荐，不回显，两个账号各自输入两次确认）
                  2. 成对指定 --password-file 与 --system-admin-password-file（两个独立的 0600 只读受保护文件）
                """;
    }

    private static boolean isForbiddenPasswordOption(String arg) {
        String lower = arg.toLowerCase(Locale.ROOT);
        return lower.startsWith("-p")
                || lower.equals("--password")
                || lower.startsWith("--password=")
                || lower.equals("--admin-password")
                || lower.startsWith("--admin-password=")
                || lower.equals("--merchant-admin-password")
                || lower.startsWith("--merchant-admin-password=")
                || lower.equals("--system-admin-password")
                || lower.startsWith("--system-admin-password=")
                || lower.equals("--password-hash")
                || lower.startsWith("--password-hash=");
    }

    private static OptionPair parseOptionWithValue(String[] args, int index) {
        String raw = args[index];
        if (!raw.startsWith("--")) {
            // 禁止回显非 --option 形式的原始参数，防止误传的密码或位置参数进入异常、stderr 与日志。
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "非法参数格式，请使用 --option 形式且禁止通过命令行传递密码或位置参数");
        }
        int eq = raw.indexOf('=');
        if (eq > 0) {
            String name = raw.substring(0, eq);
            String value = raw.substring(eq + 1);
            return new OptionPair(name, value, index);
        }
        if (index + 1 >= args.length) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "参数缺少取值：" + raw);
        }
        return new OptionPair(raw, args[index + 1], index + 1);
    }

    private static String assignOnce(String optionName, String existing, String incoming) {
        if (existing != null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "参数重复：" + optionName);
        }
        return incoming;
    }

    private record OptionPair(String name, String value, int nextIndex) {
    }
}
