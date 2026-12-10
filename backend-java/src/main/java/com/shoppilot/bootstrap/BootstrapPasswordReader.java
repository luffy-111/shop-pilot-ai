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
 * 安全密码读取器：支持交互式无回显终端、受保护密码文件和标准输入。
 * 绝不 trim 空白字符，仅剥离文件/标准输入末尾至多一个换行符（\r\n 或 \n）。
 */
public final class BootstrapPasswordReader {
    private static final int MAX_RAW_READ_BYTES = 1024;

    private BootstrapPasswordReader() {
    }

    public static String readPassword(BootstrapCliArgs args) {
        return readPassword(args, System.console(), System.in);
    }

    static String readPassword(BootstrapCliArgs args, Console console, InputStream stdin) {
        return switch (args.passwordSource()) {
            case FILE -> readFromFile(args.passwordFile());
            case STDIN -> readFromStream(stdin, "标准输入");
            case CONSOLE -> readFromConsole(console);
        };
    }

    private static String readFromFile(Path path) {
        if (path == null || !Files.exists(path) || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "密码文件不存在、不是普通文件或不可读");
        }
        try (InputStream in = Files.newInputStream(path)) {
            return readFromStream(in, "密码文件");
        } catch (IOException ex) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "读取密码文件失败", ex);
        }
    }

    private static String readFromStream(InputStream in, String sourceLabel) {
        if (in == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, sourceLabel + " 不可用");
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

    private static String readFromConsole(Console console) {
        if (console == null) {
            throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT,
                    "当前无交互式终端，无法安全读取密码；请使用交互式 TTY（-it），或改用 --password-file / --password-stdin");
        }
        char[] first = null;
        char[] confirm = null;
        try {
            first = console.readPassword("请输入管理员初始密码（不会回显）: ");
            if (first == null) {
                throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "未输入管理员初始密码");
            }
            confirm = console.readPassword("请再次输入管理员初始密码以确认: ");
            if (confirm == null || !Arrays.equals(first, confirm)) {
                throw new BootstrapException(BootstrapErrorCode.INVALID_ARGUMENT, "两次输入的管理员密码不一致");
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
                    sourceLabel + " 中的密码不是合法的 UTF-8 文本");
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
