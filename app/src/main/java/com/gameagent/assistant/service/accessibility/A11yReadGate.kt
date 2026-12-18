package com.gameagent.assistant.service.accessibility

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Guarded asynchronous accessibility tree reader:
 * - Always runs Binder tree extraction & pruning on a dedicated daemon worker thread
 *   (never blocks the Android main thread).
 * - Enforces a strict timeout (default `2000ms`), returning a `degraded = true` snapshot
 *   immediately rather than freezing/ANR when Binder stalls.
 * - Uses an `AtomicBoolean` re-entrancy gate so a hung Binder thread cannot pile up
 *   unbounded worker requests while stalled.
 */
class A11yReadGate(
    val defaultTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val selfPackageName: String = AccessibilityRootResolver.DEFAULT_SELF_PACKAGE,
    private val isMainThread: () -> Boolean = { false },
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "a11y-read-gate").apply { isDaemon = true }
    }
) {
    init {
        require(defaultTimeoutMs > 0L) {
            "defaultTimeoutMs must be positive, got $defaultTimeoutMs"
        }
    }

    private val inFlightRead = AtomicBoolean(false)

    val isReadInFlight: Boolean
        get() = inFlightRead.get()

    suspend fun readSnapshot(
        screenWidth: Int,
        screenHeight: Int,
        foregroundPackageName: String = "",
        foregroundActivityName: String = "",
        timeoutMs: Long = defaultTimeoutMs,
        windowsProvider: () -> List<A11yWindowRaw>
    ): A11ySnapshot {
        require(timeoutMs > 0L) { "timeoutMs must be positive, got $timeoutMs" }

        if (!inFlightRead.compareAndSet(false, true)) {
            return A11ySnapshot.degraded(
                reason = "无障碍 Binder 读取仍在阻塞中，已跳过并发读取并降级为纯视觉模式",
                packageName = foregroundPackageName,
                activityName = foregroundActivityName
            )
        }

        val deferred = CompletableDeferred<Result<A11ySnapshot>>()
        val taskStarted = AtomicBoolean(false)
        val future = try {
            executor.submit {
                if (!taskStarted.compareAndSet(false, true)) {
                    return@submit
                }
                try {
                    check(!isMainThread()) {
                        "禁止在主线程执行无障碍控件树遍历，必须运行在后台工作线程"
                    }
                    val rawWindows = windowsProvider()
                    val resolvedWindows = AccessibilityRootResolver.resolve(
                        windows = rawWindows,
                        selfPackageName = selfPackageName
                    )
                    val snapshot = AccessibilityTreeBuilder.build(
                        windows = resolvedWindows,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight,
                        foregroundPackageName = foregroundPackageName,
                        foregroundActivityName = foregroundActivityName
                    )
                    deferred.complete(Result.success(snapshot))
                } catch (err: Throwable) {
                    deferred.complete(Result.failure(err))
                } finally {
                    inFlightRead.set(false)
                }
            }
        } catch (err: Throwable) {
            inFlightRead.set(false)
            return A11ySnapshot.degraded(
                reason = "无障碍读取任务提交失败: ${err.message ?: err::class.java.simpleName}",
                packageName = foregroundPackageName,
                activityName = foregroundActivityName
            )
        }

        val completed = try {
            withTimeoutOrNull(timeoutMs) {
                deferred.await()
            }
        } catch (e: CancellationException) {
            future.cancel(true)
            if (taskStarted.compareAndSet(false, true)) {
                inFlightRead.set(false)
            }
            throw e
        }

        if (completed == null) {
            future.cancel(true)
            if (taskStarted.compareAndSet(false, true)) {
                inFlightRead.set(false)
            }
            return A11ySnapshot.degraded(
                reason = "无障碍树读取超过 ${timeoutMs}ms 超时，降级为纯视觉模式",
                packageName = foregroundPackageName,
                activityName = foregroundActivityName
            )
        }

        return completed.fold(
            onSuccess = { it },
            onFailure = { err ->
                A11ySnapshot.degraded(
                    reason = "无障碍树读取异常: ${err.message ?: err::class.java.simpleName}",
                    packageName = foregroundPackageName,
                    activityName = foregroundActivityName
                )
            }
        )
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_000L
    }
}
