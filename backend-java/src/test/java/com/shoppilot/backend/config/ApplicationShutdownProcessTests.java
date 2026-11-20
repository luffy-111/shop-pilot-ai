package com.shoppilot.backend.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class ApplicationShutdownProcessTests {
    @ParameterizedTest @ValueSource(strings = {"hook", "jvm", "concurrent", "spring-hook", "web", "web-request",
            "web-final-hook", "web-final-jvm"})
    void actualBootHookAndJvmExitWaitForOperationsAndActualContextDestruction(String mode) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-Djdk.httpclient.disableRetryConnect=true", "-cp", System.getProperty("java.class.path"),
                ShutdownProcessFixture.class.getName(), mode).redirectErrorStream(true).start();
        var output = new LinkedBlockingQueue<String>();
        var reader = new Thread(() -> {
            try (var lines = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line; while ((line = lines.readLine()) != null) output.add(line);
            } catch (Exception failure) { output.add("READER_FAILED:" + failure.getClass().getSimpleName()); }
        }, "shutdown-fixture-output");
        reader.setDaemon(true); reader.start();
        try {
            marker(output, "READY");
            if (mode.startsWith("web-final-")) {
                marker(output, "DESTROY_ENTERED");
                marker(output, "DESTROYED:1");
                marker(output, "FINAL_DESTROY_INACTIVE:true");
                process.getOutputStream().write('q'); process.getOutputStream().flush();
                marker(output, "HOOK_WAITING:true");
                assertThat(process.isAlive()).isTrue();
                process.getOutputStream().write('d'); process.getOutputStream().flush();
                marker(output, "FINAL_DESTROY_FINISHED");
                marker(output, "HOOK_RETURNED");
                if (mode.equals("web-final-hook")) marker(output, "DIRECT_HOOK_RETURNED");
                assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).isZero();
                return;
            }
            marker(output, "UNCONFIRMED:STOPPING_UNCONFIRMED");
            assertThat(process.isAlive()).isTrue();
            process.getOutputStream().write('q'); process.getOutputStream().flush();
            marker(output, "HELD:true");
            process.getOutputStream().write('r'); process.getOutputStream().flush();
            marker(output, "OPERATION_EXIT"); marker(output, "DESTROY_ENTERED");
            if (mode.equals("concurrent")) {
                assertThat(process.isAlive()).isTrue();
                process.getOutputStream().write('q'); process.getOutputStream().flush();
                marker(output, "HELD:true");
                process.getOutputStream().write('d'); process.getOutputStream().flush();
            }
            marker(output, "DESTROYED:1");
            if (!mode.equals("jvm") && !mode.equals("spring-hook")) marker(output, "HOOK_RETURNED");
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
            reader.join(2000);
            assertThat(output).noneMatch(line -> line.contains("DESTROYED:2") || line.contains("AssertionError"));
        } finally {
            if (process.isAlive()) {
                process.getOutputStream().write(new byte[]{'r', 'd'}); process.getOutputStream().flush();
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
            }
            reader.join(2000);
        }
    }

    private static void marker(LinkedBlockingQueue<String> output, String expected) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        var seen = new StringBuilder();
        while (true) {
            var line = output.poll(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS);
            assertThat(line).withFailMessage("Missing %s; output: %s", expected, seen).isNotNull();
            seen.append(line).append('\n');
            if (line.equals("SHUTDOWN_FIXTURE:" + expected)) return;
            assertThat(line).doesNotContain("SHUTDOWN_FIXTURE:DESTROYED", "SHUTDOWN_FIXTURE:HOOK_RETURNED", "AssertionError");
        }
    }
}
