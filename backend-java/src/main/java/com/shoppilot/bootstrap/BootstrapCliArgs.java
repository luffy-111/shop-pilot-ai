package com.shoppilot.bootstrap;

import java.nio.file.Path;
import java.util.Locale;

/**
 * 一次性初始化 CLI 参数解析器；严格拒绝任何通过命令行参数传入密码的行为。
 */
public record BootstrapCliArgs(
        boolean helpRequested,
        String merchantCode,
        String merchantName,
        String username,
        String displayName,
        PasswordSource passwordSource,
        Path passwordFile
) {
    public enum PasswordSource {
        CONSOLE,
        FILE,
        STDIN
    }

    public static BootstrapCliArgs parse(String[] args) {
        if (args == null || args.length == 0) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "缺少必需参数，请使用 --help 查看用法");
        }

        boolean help = false;
        String merchantCode = null;
        String merchantName = null;
        String username = null;
        String displayName = null;
        Path passwordFile = null;
        boolean passwordStdin = false;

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
                        "禁止通过命令行参数传递密码或密码哈希，请改用交互式输入、--password-file 或 --password-stdin");
            }
            if ("--password-stdin".equals(rawArg)) {
                if (passwordStdin) {
                    throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                            "参数重复：--password-stdin");
                }
                passwordStdin = true;
                continue;
            }

            OptionPair pair = parseOptionWithValue(args, i);
            i = pair.nextIndex();
            switch (pair.name()) {
                case "--merchant-code" -> merchantCode = assignOnce("--merchant-code", merchantCode, pair.value());
                case "--merchant-name" -> merchantName = assignOnce("--merchant-name", merchantName, pair.value());
                case "--username" -> username = assignOnce("--username", username, pair.value());
                case "--display-name" -> displayName = assignOnce("--display-name", displayName, pair.value());
                case "--password-file" -> {
                    String pathText = assignOnce("--password-file",
                            passwordFile == null ? null : passwordFile.toString(), pair.value());
                    if (pathText.isBlank()) {
                        throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                                "--password-file 路径不能为空");
                    }
                    passwordFile = Path.of(pathText);
                }
                default -> throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                        "不支持的参数：" + pair.name());
            }
        }

        if (help) {
            return new BootstrapCliArgs(true, null, null, null, null, PasswordSource.CONSOLE, null);
        }
        if (passwordFile != null && passwordStdin) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "--password-file 与 --password-stdin 不能同时使用");
        }
        if (merchantCode == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--merchant-code");
        }
        if (merchantName == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--merchant-name");
        }
        if (username == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--username");
        }
        if (displayName == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "缺少必需参数：--display-name");
        }

        PasswordSource source = passwordFile != null
                ? PasswordSource.FILE
                : (passwordStdin ? PasswordSource.STDIN : PasswordSource.CONSOLE);
        return new BootstrapCliArgs(false, merchantCode, merchantName, username, displayName, source, passwordFile);
    }

    public static String usageText() {
        return """
                ShopPilot AI 生产一次性初始商家与管理员账号初始化工具

                用法：
                  java -Dloader.main=com.shoppilot.bootstrap.MerchantBootstrapApplication -jar /app/app.jar \\
                    --merchant-code <CODE> \\
                    --merchant-name <NAME> \\
                    --username <USERNAME> \\
                    --display-name <DISPLAY_NAME> \\
                    [--password-file <PATH> | --password-stdin]

                密码安全输入方式（三选一，禁止通过命令行参数传递密码）：
                  1. 默认交互式终端输入（不回显，需输入两次确认）
                  2. --password-file <PATH>  从只读受保护文件读取密码（仅剥离末尾单个换行符）
                  3. --password-stdin        从标准输入读取密码（仅剥离末尾单个换行符）
                """;
    }

    private static boolean isForbiddenPasswordOption(String arg) {
        String lower = arg.toLowerCase(Locale.ROOT);
        return lower.equals("-p")
                || lower.startsWith("-p=")
                || lower.equals("--password")
                || lower.startsWith("--password=")
                || lower.equals("--admin-password")
                || lower.startsWith("--admin-password=")
                || lower.equals("--password-hash")
                || lower.startsWith("--password-hash=");
    }

    private static OptionPair parseOptionWithValue(String[] args, int index) {
        String raw = args[index];
        if (!raw.startsWith("--")) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "非法参数格式：" + raw);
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
