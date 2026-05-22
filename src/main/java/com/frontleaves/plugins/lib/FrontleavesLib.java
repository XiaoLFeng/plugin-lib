package com.frontleaves.plugins.lib;

import com.frontleaves.plugins.lib.command.FrontleavesLibCommand;
import com.frontleaves.plugins.lib.config.GrpcConfig;
import com.frontleaves.plugins.lib.grpc.ChannelReloadListener;
import com.frontleaves.plugins.lib.grpc.ClientAuthInterceptor;
import com.frontleaves.plugins.lib.grpc.ConnectivityMonitor;
import com.frontleaves.plugins.lib.grpc.ResilientCallExecutor;
import com.frontleaves.plugins.lib.message.Message;
import com.frontleaves.plugins.lib.message.MessageBuilder;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.channel.EventLoopGroup;
import io.grpc.netty.shaded.io.netty.channel.nio.NioEventLoopGroup;
import io.grpc.netty.shaded.io.netty.channel.socket.nio.NioSocketChannel;
import io.grpc.netty.shaded.io.netty.util.concurrent.Future;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.ConfigurateException;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Frontleaves 通用库主类，为插件提供 gRPC 客户端基础设施。
 *
 * @author xiao_lfeng
 * @version 1.0.0
 */
public final class FrontleavesLib extends JavaPlugin {

    private static FrontleavesLib instance;
    private final List<ManagedChannel> activeChannels = new ArrayList<>();
    private final EventLoopGroup sharedEventLoopGroup = new NioEventLoopGroup();
    private final Map<String, ChannelReloadListener> registeredPlugins = new ConcurrentHashMap<>();
    private GrpcConfig grpcConfig;

    public static Optional<FrontleavesLib> getInstance() {
        return Optional.ofNullable(instance);
    }

    @Override
    public void onEnable() {
        mergeConfigDefaults();
        grpcConfig = GrpcConfig.fromConfig(getConfig());
        instance = this;

        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            Commands registrar = event.registrar();
            registrar.register("frontleaves-lib", new FrontleavesLibCommand(this));
        });

        Message.of(this, "前置").console().info("Frontleaves 通用库已加载，gRPC 客户端基础设施就绪");
    }

    @Override
    public void onDisable() {
        for (ManagedChannel channel : activeChannels) {
            if (!channel.isShutdown()) {
                channel.shutdown();
                try {
                    if (!channel.awaitTermination(3, TimeUnit.SECONDS)) {
                        channel.shutdownNow();
                        channel.awaitTermination(2, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException e) {
                    channel.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
        }
        activeChannels.clear();

        // 关闭共享 EventLoopGroup 并阻塞等待所有 Netty 线程终止，
        // 防止线程在 ClassLoader 销毁后仍尝试加载匿名内部类
        Future<?> shutdownFuture = sharedEventLoopGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS);
        try {
            shutdownFuture.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        instance = null;
        Message.of(this, "前置").console().info("Frontleaves 通用库已卸载");
    }

    public @NotNull GrpcConfig getGrpcConfig() {
        return grpcConfig;
    }

    /**
     * 合并默认配置：仅在配置文件不存在时生成默认配置；已存在时补充缺失的键。
     * <p>
     * 已有的用户修改不会被覆盖，仅补充 JAR 内默认配置中有但磁盘文件中缺失的键。
     * 仅当存在新增键时才回写磁盘，减少不必要的文件写入。
     */
    private void mergeConfigDefaults() {
        File configFile = new File(getDataFolder(), "config.yml");
        if (!configFile.exists()) {
            saveDefaultConfig();
            return;
        }

        try {
            YamlConfigurationLoader diskLoader = YamlConfigurationLoader.builder()
                    .path(configFile.toPath())
                    .build();
            CommentedConfigurationNode existing = diskLoader.load();

            InputStream defaultStream = getResource("config.yml");
            if (defaultStream == null) {
                return;
            }
            YamlConfigurationLoader defaultLoader = YamlConfigurationLoader.builder()
                    .source(() -> new BufferedReader(new InputStreamReader(defaultStream, StandardCharsets.UTF_8)))
                    .build();
            CommentedConfigurationNode defaults = defaultLoader.load();

            long before = countLeafNodes(existing);
            existing.mergeFrom(defaults);
            long after = countLeafNodes(existing);

            if (after > before) {
                diskLoader.save(existing);
                getLogger().info("已补充新增的配置项到 config.yml");
            }
        } catch (ConfigurateException e) {
            getLogger().log(Level.WARNING, "合并默认配置时出错", e);
        }

        reloadConfig();
    }

    private long countLeafNodes(CommentedConfigurationNode node) {
        if (node.isMap()) {
            return node.childrenMap().values().stream()
                    .mapToLong(child -> countLeafNodes((CommentedConfigurationNode) child))
                    .sum();
        } else if (node.isList()) {
            return node.childrenList().stream()
                    .mapToLong(child -> countLeafNodes((CommentedConfigurationNode) child))
                    .sum();
        }
        return 1;
    }

    /**
     * 重新加载 config.yml 并刷新 gRPC 配置。
     * 已创建的通道不会自动重建，需调用方重新创建。
     */
    public void reloadGrpcConfig() {
        reloadConfig();
        grpcConfig = GrpcConfig.fromConfig(getConfig());
        Message.of(this, "前置").console().info("gRPC 配置已重新加载");
    }

    /**
     * 创建一个配置好的 gRPC ManagedChannel，自动追踪生命周期。
     * <p>
     * 已内置 HTTP/2 keepalive、空闲超时等连接保活配置，
     * 可通过 config.yml 动态调整参数。
     *
     * @param host       Go 后端地址
     * @param port       Go 后端端口
     * @param pluginName 插件名称
     * @param secretKey  插件密钥
     * @return 已配置的 ManagedChannel
     */
    @Deprecated(since = "2.0.0", forRemoval = false)
    public @NotNull ManagedChannel createChannel(
            @NotNull String host, int port,
            @NotNull String pluginName,
            @NotNull String secretKey
    ) {
        NettyChannelBuilder builder = NettyChannelBuilder.forAddress(host, port)
                .eventLoopGroup(sharedEventLoopGroup)
                .channelType(NioSocketChannel.class)
                .intercept(new ClientAuthInterceptor(pluginName, secretKey))
                .usePlaintext()
                .keepAliveTime(grpcConfig.keepAliveTimeSeconds(), TimeUnit.SECONDS)
                .keepAliveTimeout(grpcConfig.keepAliveTimeoutSeconds(), TimeUnit.SECONDS)
                .keepAliveWithoutCalls(grpcConfig.keepAliveWithoutCalls());

        if (grpcConfig.idleTimeoutSeconds() > 0) {
            builder.idleTimeout(grpcConfig.idleTimeoutSeconds(), TimeUnit.SECONDS);
        }

        ManagedChannel channel = builder.build();
        activeChannels.add(channel);
        return channel;
    }

    /**
     * 创建一个配置好的 gRPC ManagedChannel，使用 lib 集中管理的连接参数。
     * <p>
     * 从 config.yml 读取 host、port 和 secretKey，自动追踪生命周期。
     * 当 secretKey 为空时抛出 {@link IllegalStateException}。
     *
     * @param pluginName 插件名称
     * @return 已配置的 ManagedChannel
     * @throws IllegalStateException 当 secretKey 为空时
     */
    public @NotNull ManagedChannel createChannel(@NotNull String pluginName) {
        if (grpcConfig.secretKey().isBlank()) {
            throw new IllegalStateException("auth.plugin-secret-key 不能为空，请先在 frontleaves-lib 配置文件中设置有效的密钥");
        }
        return createChannel(grpcConfig.host(), grpcConfig.port(), pluginName, grpcConfig.secretKey());
    }

    /**
     * 为指定插件创建带退避策略的 gRPC 调用执行器。
     *
     * @param plugin 业务插件实例
     * @param tag    日志标识（通常为插件名）
     * @return 配置好的 {@link ResilientCallExecutor}
     */
    public @NotNull ResilientCallExecutor createCallExecutor(@NotNull JavaPlugin plugin, @NotNull String tag) {
        return new ResilientCallExecutor(plugin, grpcConfig, tag);
    }

    /**
     * 为指定通道创建连接状态监控器。
     *
     * @param plugin  业务插件实例
     * @param channel 已创建的 ManagedChannel
     * @param tag     日志标识（通常为插件名）
     * @return 配置好的 {@link ConnectivityMonitor}（需调用 {@code startMonitoring()} 启动）
     */
    public @NotNull ConnectivityMonitor createConnectivityMonitor(
            @NotNull JavaPlugin plugin,
            @NotNull ManagedChannel channel,
            @NotNull String tag
    ) {
        return new ConnectivityMonitor(plugin, channel, tag);
    }

    /**
     * 为指定插件创建消息构建器，用于发送 MiniMessage 格式化消息。
     * <p>
     * 等价于 {@code Message.of(plugin)}，提供与 gRPC 工厂方法一致的调用风格。
     *
     * @param plugin 业务插件实例
     * @return 配置好的 {@link MessageBuilder}
     */
    public @NotNull MessageBuilder createMessageBuilder(@NotNull JavaPlugin plugin) {
        return Message.of(plugin);
    }

    /**
     * 注册插件通道重载回调。
     * <p>
     * 当 {@code /frontleaves-lib reload} 触发时，lib 会为已注册的插件创建新通道并调用回调。
     * 建议在插件 onEnable 时调用。
     *
     * @param pluginName 插件名称
     * @param listener   通道重载回调
     */
    public void registerPlugin(@NotNull String pluginName, @NotNull ChannelReloadListener listener) {
        registeredPlugins.put(pluginName, listener);
    }

    /**
     * 取消注册插件通道重载回调。
     * <p>
     * 建议在插件 onDisable 时调用。
     *
     * @param pluginName 插件名称
     */
    public void unregisterPlugin(@NotNull String pluginName) {
        registeredPlugins.remove(pluginName);
    }

    /**
     * 重载配置并重建所有 gRPC 通道，通知已注册的插件。
     * <p>
     * 执行流程：重载配置 → graceful 关闭旧通道 → 创建新通道 → 通知插件。
     * 不在主线程执行 channel 关闭操作。
     */
    public void reloadAllChannels() {
        reloadGrpcConfig();
        getLogger().info("开始重建 gRPC 通道...");

        List<ManagedChannel> oldChannels = new ArrayList<>(activeChannels);
        activeChannels.clear();

        oldChannels.forEach(channel -> {
            if (!channel.isShutdown()) {
                channel.shutdown();
                try {
                    if (!channel.awaitTermination(3, TimeUnit.SECONDS)) {
                        channel.shutdownNow();
                        channel.awaitTermination(2, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException e) {
                    channel.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
        });

        for (var entry : registeredPlugins.entrySet()) {
            try {
                ManagedChannel newChannel = createChannel(entry.getKey());
                entry.getValue().onChannelReloaded(newChannel);
                getLogger().info("插件 " + entry.getKey() + " 的 gRPC 通道已重建");
            } catch (Exception e) {
                getLogger().log(Level.SEVERE, "重建插件 " + entry.getKey() + " 的 gRPC 通道失败", e);
            }
        }

        getLogger().info("gRPC 通道重建完成，共处理 " + registeredPlugins.size() + " 个插件");
    }
}
