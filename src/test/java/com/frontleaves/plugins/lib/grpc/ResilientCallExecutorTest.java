package com.frontleaves.plugins.lib.grpc;

import com.frontleaves.plugins.lib.config.GrpcConfig;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ResilientCallExecutorTest {

    @Mock
    private JavaPlugin plugin;

    @Mock
    private Logger logger;

    // 快速配置：initialIntervalSecs=0 避免真实 sleep
    private GrpcConfig fastConfig;

    // 退避累积配置：initialIntervalSecs=1 用于验证退避时间计算
    private GrpcConfig backoffConfig;

    // 禁用重试配置
    private GrpcConfig noRetryConfig;

    private ResilientCallExecutor executor;

    @BeforeEach
    void setUp() {
        lenient().when(plugin.getName()).thenReturn("TestPlugin");
        lenient().when(plugin.getLogger()).thenReturn(logger);

        fastConfig = new GrpcConfig("localhost", 50051, "key", 30, 10, true,
                300, 10, true, 3, 0, 60, 2.0, 5);
        backoffConfig = new GrpcConfig("localhost", 50051, "key", 30, 10, true,
                300, 10, true, 3, 1, 60, 2.0, 5);
        noRetryConfig = new GrpcConfig("localhost", 50051, "key", 30, 10, true,
                300, 10, false, 3, 0, 60, 2.0, 5);

        executor = new ResilientCallExecutor(plugin, fastConfig, "test");
    }

    @Test
    @DisplayName("成功调用不触发退避")
    void testSuccessNoBackoff() {
        String result = executor.executeWithResult("testRPC", () -> "success");

        assertEquals("success", result);
        assertEquals(0, executor.getConsecutiveFailures());
        assertFalse(executor.isInBackoff());
    }

    @Test
    @DisplayName("单次失败后重试成功")
    void testSingleFailureThenSuccess() {
        AtomicInteger callCount = new AtomicInteger(0);

        String result = executor.executeWithResult("testRPC", () -> {
            if (callCount.incrementAndGet() == 1) {
                throw new StatusRuntimeException(Status.UNAVAILABLE);
            }
            return "recovered";
        });

        assertEquals("recovered", result);
        assertEquals(0, executor.getConsecutiveFailures());
        assertFalse(executor.isInBackoff());
        assertEquals(2, callCount.get());
    }

    @Test
    @DisplayName("全部重试耗尽后进入退避状态")
    void testRetryExhaustion() {
        // 使用非零退避配置以验证退避累积
        ResilientCallExecutor backoffExecutor = new ResilientCallExecutor(plugin, backoffConfig, "test");

        String result = backoffExecutor.executeWithResult("testRPC", () -> {
            throw new StatusRuntimeException(Status.UNAVAILABLE);
        });

        assertNull(result);
        // logFailure 只在重试耗尽后调用一次，consecutiveFailures 递增 1
        assertEquals(1, backoffExecutor.getConsecutiveFailures());
    }

    @Test
    @DisplayName("退避期内快速失败且不调用 action")
    void testFastFailDuringBackoff() throws InterruptedException {
        // 使用非零退避配置：initialIntervalSecs=1，确保退避期足够长
        ResilientCallExecutor backoffExecutor = new ResilientCallExecutor(plugin, backoffConfig, "test");
        backoffExecutor.executeWithResult("testRPC", () -> {
            throw new StatusRuntimeException(Status.UNAVAILABLE);
        });

        // 重试耗尽后 localBackoff 累积：1→2→4，currentBackoffSecs=4
        assertTrue(backoffExecutor.isInBackoff());

        // 退避期内再次调用，action 不应被执行
        AtomicInteger actionCount = new AtomicInteger(0);
        String result = backoffExecutor.executeWithResult("testRPC", () -> {
            actionCount.incrementAndGet();
            return "should not reach";
        });

        assertNull(result);
        assertEquals(0, actionCount.get());
    }

    @Test
    @DisplayName("退避期过期后恢复重试")
    void testRecoveryAfterBackoffExpiry() throws InterruptedException {
        // 使用 initialIntervalSecs=0 的配置，退避期为 0 秒
        executor.executeWithResult("testRPC", () -> {
            throw new StatusRuntimeException(Status.UNAVAILABLE);
        });
        // logFailure 只调用一次
        assertEquals(1, executor.getConsecutiveFailures());

        // 退避期为 0 秒（fastConfig initialIntervalSecs=0），等待极短时间让 nanoTime 推进
        Thread.sleep(10);

        // 退避期已过期，action 应该被调用并成功
        String result = executor.executeWithResult("testRPC", () -> "recovered");
        assertEquals("recovered", result);
        assertEquals(0, executor.getConsecutiveFailures());
        assertFalse(executor.isInBackoff());
    }

    @Test
    @DisplayName("不可恢复错误立即返回且不重试")
    void testUnrecoverableError() {
        AtomicInteger callCount = new AtomicInteger(0);

        String result = executor.executeWithResult("testRPC", () -> {
            callCount.incrementAndGet();
            throw new StatusRuntimeException(Status.PERMISSION_DENIED);
        });

        assertNull(result);
        assertEquals(1, callCount.get());
        // 不可恢复错误不更新 currentBackoffSecs，但 consecutiveFailures 递增
        // 由于 fastConfig 的 currentBackoffSecs 初始值为 0，isInBackoff() 为 false
        assertFalse(executor.isInBackoff());
    }

    @Test
    @DisplayName("线程中断时传播并返回 null")
    void testInterruptionPropagation() {
        Thread.currentThread().interrupt();

        try {
            String result = executor.executeWithResult("testRPC", () -> "should not reach");
            assertNull(result);
        } finally {
            // 清除中断标志以避免影响后续测试
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("retryEnabled=false 时不重试直接返回")
    void testRetryDisabled() {
        ResilientCallExecutor noRetryExecutor = new ResilientCallExecutor(plugin, noRetryConfig, "test");
        AtomicInteger callCount = new AtomicInteger(0);

        String result = noRetryExecutor.executeWithResult("testRPC", () -> {
            callCount.incrementAndGet();
            throw new StatusRuntimeException(Status.UNAVAILABLE);
        });

        assertNull(result);
        assertEquals(1, callCount.get());
    }
}
