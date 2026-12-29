package com.shoppilot.backend.persistence;

import io.lettuce.core.ConnectionBuilder;
import io.lettuce.core.ConnectionFuture;
import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.StatefulRedisConnectionImpl;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.protocol.AsyncCommand;
import io.lettuce.core.protocol.Command;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.ConnectionInitializer;
import io.netty.channel.Channel;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.util.Arrays;
import java.util.Objects;

/** 在 Lettuce 认证、选库之后，向业务处理器传播 channelActive 之前验证同一通道。 */
final class IdentityRedisClient extends RedisClient {
    private final String runId;
    private final String user;

    IdentityRedisClient(RedisURI uri, String runId, String user) {
        super(null, uri);
        this.runId = Objects.requireNonNull(runId);
        this.user = Objects.requireNonNull(user);
    }

    static LettuceConnectionFactory factory(RedisStandaloneConfiguration target,
                                             LettuceClientConfiguration options, String runId) {
        String user = Objects.requireNonNull(target.getUsername());
        return new LettuceConnectionFactory(target, options) {
            @Override public org.springframework.data.redis.connection.RedisConnection getConnection() {
                return RedisFencedConnection.wrap(super.getConnection());
            }

            @Override protected RedisClient createClient() {
                var uri = RedisURI.Builder.redis(target.getHostName(), target.getPort())
                        .withAuthentication(user, target.getPassword().get())
                        .withDatabase(target.getDatabase()).withTimeout(options.getCommandTimeout()).build();
                var client = new IdentityRedisClient(uri, runId, user);
                options.getClientOptions().ifPresent(client::setOptions);
                return client;
            }
        };
    }

    @Override
    protected <K, V, T extends RedisChannelHandler<K, V>> ConnectionFuture<T> initializeChannelAsync(
            ConnectionBuilder builder) {
        if (!(builder.connection() instanceof StatefulRedisConnectionImpl<?, ?> connection)) {
            throw new IllegalStateException("仅允许测试用独立 Redis 连接");
        }
        ConnectionInitializer handshake = createHandshake(connection.getConnectionState());
        builder.connectionInitializer(guard(handshake, runId, user));
        return super.initializeChannelAsync(builder);
    }

    // 同一个初始化器会被重连复用。每次都从新通道取证，失败由 RedisHandshakeHandler 关闭通道。
    static ConnectionInitializer guard(ConnectionInitializer handshake, String runId, String user) {
        return channel -> handshake.initialize(channel).thenCompose(ignored ->
                request(channel, CommandType.INFO, "server")).thenCompose(info -> {
            IntegrationEndpoint.check(info != null && info.lines().filter(s -> s.startsWith("run_id:"))
                    .toList().equals(java.util.List.of("run_id:" + runId)), "Redis run_id");
            return request(channel, CommandType.CLIENT, "INFO");
        }).thenAccept(client -> {
            var fields = Arrays.asList(client.trim().split(" +"));
            IntegrationEndpoint.check(fields.contains("db=15") && fields.contains("user=" + user),
                    "Redis CLIENT INFO");
        });
    }

    private static AsyncCommand<String, String, String> request(Channel channel, CommandType type, String arg) {
        var codec = StringCodec.UTF8;
        var command = new AsyncCommand<>(new Command<>(type, new StatusOutput<>(codec),
                new CommandArgs<>(codec).add(arg)));
        channel.writeAndFlush(command).addListener(write -> {
            if (!write.isSuccess()) command.completeExceptionally(write.cause());
        });
        return command;
    }
}
