package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class RedisNamespaceTests {
    final String prefix = "shop-pilot:test:execution:" + UUID.randomUUID() + ":";
    final RedisTestRun run = new RedisTestRun(prefix);
    final String key = prefix + "lost";
    final Map<String,String> data = new HashMap<>();
    long ttl = 122;
    boolean fail;
    Object call(String... a) {
        return switch (a[0]) {
            case "GET" -> data.get(a[1]);
            case "SET" -> data.putIfAbsent(a[1],a[2]) == null ? "OK" : null;
            case "TYPE" -> "string";
            case "PTTL" -> ttl;
            case "SCAN" -> List.of(a[1].equals("0") ? "9" : "0", List.copyOf(data.keySet()));
            case "EVAL" -> fail ? 0L : (data.remove(a[3],a[5]) ? 1L : 0L);
            default -> throw new AssertionError(a[0]);
        };
    }

    @Test void duplicatePagesAndNaturalExpiry() {
        data.put(key,"state");
        var first = RedisTestRun.snapshot(this::call, () -> {});
        assertThat(first).hasSize(1);
        assertThat(first.get(key).pttl()).isEqualTo(122);
        ttl = 91;
        assertThat(RedisTestRun.snapshot(this::call, () -> {}).get(key).digest()).isEqualTo(first.get(key).digest());
        ttl = -2;
        assertThat(RedisTestRun.snapshot(this::call, () -> {})).isEmpty();
    }

    @Test void lostReplyAndAsyncCompletion() throws Exception {
        run.acquire(this::call);
        run.register(key);
        java.util.concurrent.CompletableFuture.runAsync(() -> data.put(key,"written")).get();
        run.reconcile(this::call,this::call);
        assertThat(data).containsOnlyKeys(RedisTestRun.LOCK);
    }

    @Test void unownedKeyPreserved() {
        run.acquire(this::call);
        data.put(key,"unknown");
        assertThatThrownBy(() -> run.reconcile(this::call,this::call)).isInstanceOf(IllegalStateException.class);
        assertThat(data).containsKey(key);
    }

    @Test void failedDeleteReported() {
        run.acquire(this::call);
        run.register(key);
        data.put(key,"test");
        fail = true;
        assertThatThrownBy(() -> run.reconcile(this::call,this::call)).isInstanceOf(IllegalStateException.class);
    }

    @Test void contentionAndLostLease() {
        run.acquire(this::call);
        var second = new RedisTestRun(prefix);
        assertThatThrownBy(() -> second.acquire(this::call)).isInstanceOf(IllegalStateException.class);
        data.clear();
        second.acquire(this::call);
        assertThatThrownBy(() -> run.reconcile(this::call,this::call)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> run.register("outside")).isInstanceOf(IllegalStateException.class);
    }

    @Test void lateUnknownKeyAfterCleanupFailsFinalScan() {
        run.acquire(this::call);
        run.register(key);
        data.put(key,"test");
        assertThatThrownBy(() -> run.reconcile(this::call,a -> {
            Object result = call(a);
            if (a[0].equals("EVAL")) data.put(prefix + "other","late");
            return result;
        })).isInstanceOf(IllegalStateException.class);
    }
}
