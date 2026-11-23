package com.shoppilot.backend.agent.sse;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class B33WireFixture {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private B33WireFixture() { }

    public static ObjectNode done() {
        try {
            return (ObjectNode) JSON.readTree(Files.readString(Path.of("..", "docs", "fixtures", "b3-3-real-done.json")));
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    public static ObjectNode header(ObjectNode done, long seq) {
        var header = done.deepCopy();
        header.remove("execution_result");
        header.remove("status");
        return header.put("seq", seq);
    }

    public static ObjectNode status(ObjectNode done) {
        return header(done, 1).put("stage", "generating").put("message", "准备回复");
    }

    public static String wire(String event, ObjectNode payload) {
        return "event: " + event + "\ndata: " + JSON.writeValueAsString(payload) + "\n\n";
    }
}
