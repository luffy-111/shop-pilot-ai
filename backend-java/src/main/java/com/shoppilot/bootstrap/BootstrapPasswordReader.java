package com.shoppilot.bootstrap;

import java.io.ByteArrayOutputStream;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * 双管理员安全密码读取器：支持交互式无回显终端（两次确认）和成对受保护密码文件。
 * 绝不 trim 空白字符，仅剥离密码文件末尾至多一个换行符（\r\n 或 \n），并在 finally 清零临时数组。
 */
public final class BootstrapPasswordReader {
    private static final int MAX_RAW_READ_BYTES = 1024;

    public record DualPasswords(String merchantAdminPassword, String systemAdminPassword) {
        @Override
        public String toString() {
            return "DualPasswords[merchantAdminPassword=[已脱敏], systemAdminPassword=[已脱敏]]";
        }
    }

    private BootstrapPasswordReader() {
    }

    public static DualPasswords readPasswords(BootstrapCliArgs args) {
        return readPasswords(args, System.console());
    }

    static DualPasswords readPasswords(BootstrapCliArgs args, Console console) {
        return switch (args.passwordSource()) {
            case FILES -> new DualPasswords(
                    readFromFile(args.merchantAdminPasswordFile(), "商户管理员密码文件"),
                    readFromFile(args.systemAdminPasswordFile(), "平台超级管理员密码文件")
            );
            case CONSOLE -> readDualFromConsole(console);
        };
    }

    private static String readFromFile(Path path, String sourceLabel) {
        if (path == null || !Files.exists(path) || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    sourceLabel + "不存在、不是普通文件或不可读");
        }
        try (InputStream in = Files.newInputStream(path)) {
            return readFromStream(in, sourceLabel);
        } catch (IOException ex) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "读取" + sourceLabel + "失败", ex);
        }
    }

    private static String readFromStream(InputStream in, String sourceLabel) {
        if (in == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, sourceLabel + "不可用");
        }
        byte[] chunk = new byte[256];
        byte[] bytes = null;
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            int total = 0;
            int read;
            while ((read = in.read(chunk)) != -1) {
                total += read;
                if (total > MAX_RAW_READ_BYTES) {
                    throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                            "从" + sourceLabel + "读取的密码数据超出允许大小（最多 72 个 UTF-8 字节）");
                }
                buffer.write(chunk, 0, read);
            }
            bytes = buffer.toByteArray();
            String decoded = decodeStrictUtf8(bytes, sourceLabel);
            return stripSingleTrailingNewline(decoded);
        } catch (IOException ex) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "从" + sourceLabel + "读取密码失败", ex);
        } finally {
            Arrays.fill(chunk, (byte) 0);
            if (bytes != null) {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }

    private static DualPasswords readDualFromConsole(Console console) {
        if (console == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "当前无交互式终端，无法安全读取密码；请使用交互式 TTY（-it），或改用 --password-file 与 --system-admin-password-file");
        }
        String merchantPassword = promptConfirmedPassword(console, "商户管理员（MERCHANT_ADMIN）");
        String systemPassword = promptConfirmedPassword(console, "平台超级管理员（SYSTEM_ADMIN）");
        return new DualPasswords(merchantPassword, systemPassword);
    }

    private static String promptConfirmedPassword(Console console, String roleLabel) {
        char[] first = null;
        char[] confirm = null;
        try {
            first = console.readPassword("请输入" + roleLabel + "初始密码（不会回显）: ");
            if (first == null) {
                throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "未输入" + roleLabel + "初始密码");
            }
            confirm = console.readPassword("请再次输入" + roleLabel + "初始密码以确认: ");
            if (confirm == null || !Arrays.equals(first, confirm)) {
                throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                        "两次输入的" + roleLabel + "密码不一致");
            }
            return new String(first);
        } finally {
            if (first != null) {
                Arrays.fill(first, '\0');
            }
            if (confirm != null) {
                Arrays.fill(confirm, '\0');
            }
        }
    }

    private static String decodeStrictUtf8(byte[] bytes, String sourceLabel) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    sourceLabel + "中的密码不是合法的 UTF-8 文本");
        }
    }

    static String stripSingleTrailingNewline(String value) {
        if (value.endsWith("\r\n")) {
            return value.substring(0, value.length() - 2);
        }
        if (value.endsWith("\n")) {
            return value.substring(0, value.length() - 1);
        }
        return value;
    }
}
