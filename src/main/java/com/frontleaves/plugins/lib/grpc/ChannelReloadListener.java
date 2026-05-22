package com.frontleaves.plugins.lib.grpc;

import io.grpc.ManagedChannel;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;

/**
 * gRPC 通道重载回调接口，在 lib 执行 reload 重建 channel 后通知业务插件。
 * <p>
 * 业务插件在 onEnable 时通过 {@code FrontleavesLib.registerPlugin()} 注册此回调，
 * 当 {@code /frontleaves-lib reload} 触发时，lib 会为每个已注册插件创建新通道并调用此接口。
 *
 * @author xiao_lfeng
 * @version 1.0.0
 */
@FunctionalInterface
public interface ChannelReloadListener {

    /**
     * 当 gRPC 通道被重建后回调。
     *
     * @param newChannel 新创建的 ManagedChannel 实例
     */
    @Contract(pure = false)
    void onChannelReloaded(@NotNull ManagedChannel newChannel);
}
