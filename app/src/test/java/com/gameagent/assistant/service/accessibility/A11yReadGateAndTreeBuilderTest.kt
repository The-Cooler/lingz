package com.gameagent.assistant.service.accessibility

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class A11yReadGateAndTreeBuilderTest {

    private val gatesToShutdown = mutableListOf<A11yReadGate>()

    @After
    fun tearDown() {
        gatesToShutdown.forEach { it.shutdown() }
        gatesToShutdown.clear()
    }

    private fun createGate(
        defaultTimeoutMs: Long = A11yReadGate.DEFAULT_TIMEOUT_MS,
        isMainThread: () -> Boolean = { false }
    ): A11yReadGate {
        return A11yReadGate(
            defaultTimeoutMs = defaultTimeoutMs,
            isMainThread = isMainThread
        ).also { gatesToShutdown += it }
    }

    @Test
    fun `default timeout is 2000ms and stalled binder read returns degraded snapshot immediately without freezing`() =
        runBlocking {
            assertEquals(2_000L, A11yReadGate.DEFAULT_TIMEOUT_MS)
            val gate = createGate()
            val releaseHungReader = CountDownLatch(1)
            val readerEntered = CountDownLatch(1)

            try {
                val startNs = System.nanoTime()
                val snapshot = gate.readSnapshot(
                    screenWidth = 1080,
                    screenHeight = 2400,
                    foregroundPackageName = "com.example.shop",
                    foregroundActivityName = "MainActivity",
                    timeoutMs = 150L
                ) {
                    readerEntered.countDown()
                    // Simulate an uninterruptible native Binder deadlock until test cleanup releases it.
                    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500L)
                    while (releaseHungReader.count > 0 && System.nanoTime() < deadlineNs) {
                        try {
                            releaseHungReader.await(100L, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            // Native Binder transact ignores thread interruption while hung.
                        }
                    }
                    emptyList()
                }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

                assertTrue(readerEntered.await(500L, TimeUnit.MILLISECONDS))
                assertTrue(snapshot.degraded)
                assertEquals(PerceptionMode.PURE_VISION, snapshot.perceptionMode)
                assertTrue(snapshot.degradedReason.orEmpty().contains("超时"))
                assertEquals("", snapshot.toCompactPromptSummary())
                assertTrue("Expected fast timeout return (<800ms), took ${elapsedMs}ms", elapsedMs < 800L)

                // Re-entrancy guard: while first reader is still stuck, concurrent read fails fast as degraded.
                assertTrue(gate.isReadInFlight)
                val secondStartNs = System.nanoTime()
                val secondSnapshot = gate.readSnapshot(
                    screenWidth = 1080,
                    screenHeight = 2400,
                    timeoutMs = 2_000L
                ) {
                    error("Should not enqueue a new task while Binder read is still stuck")
                }
                val secondElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - secondStartNs)
                assertTrue(secondSnapshot.degraded)
                assertTrue(secondSnapshot.degradedReason.orEmpty().contains("阻塞中"))
                assertTrue("Expected instant re-entrancy short-circuit (<50ms), took ${secondElapsedMs}ms", secondElapsedMs < 50L)
            } finally {
                releaseHungReader.countDown()
            }
        }

    @Test
    fun `depth 128 cap prevents stack overflow on 160-level deep tree and sets truncatedByDepth`() {
        var root = A11yNodeRaw(
            text = "level_0",
            clickable = true,
            boundsInScreen = A11yBoundsRaw(0, 0, 540, 100)
        )
        var cursor = root
        for (depth in 1 until 160) {
            val child = A11yNodeRaw(
                text = "level_$depth",
                clickable = true,
                boundsInScreen = A11yBoundsRaw(0, 0, 540, 100)
            )
            cursor.children += child
            cursor = child
        }

        val window = A11yWindowRaw(
            windowId = 1,
            type = A11yWindowType.APPLICATION,
            layer = 10,
            packageName = "com.example.deep",
            isActive = true,
            isFocused = true,
            root = root
        )

        val snapshot = AccessibilityTreeBuilder.build(
            windows = listOf(window),
            screenWidth = 1080,
            screenHeight = 2400,
            maxElements = 200
        )

        assertTrue(snapshot.truncatedByDepth)
        assertEquals(AccessibilityTreeBuilder.MAX_DEPTH, snapshot.elements.size)
        assertEquals("level_0", snapshot.elements.first().text)
        assertEquals("level_127", snapshot.elements.last().text)
        assertFalse(snapshot.elements.any { it.text == "level_128" })
    }

    @Test
    fun `cycle protection terminates safely when child points back to ancestor`() {
        val root = A11yNodeRaw(
            text = "root_btn",
            clickable = true,
            boundsInScreen = A11yBoundsRaw(10, 10, 300, 100)
        )
        val child = A11yNodeRaw(
            text = "child_btn",
            clickable = true,
            boundsInScreen = A11yBoundsRaw(10, 120, 300, 220)
        )
        val grandChild = A11yNodeRaw(
            text = "grandchild_btn",
            clickable = true,
            boundsInScreen = A11yBoundsRaw(10, 240, 300, 340)
        )
        root.children += child
        child.children += grandChild
        // Create cyclic references back to root and self
        grandChild.children += root
        grandChild.children += child

        val snapshot = AccessibilityTreeBuilder.build(
            windows = listOf(
                A11yWindowRaw(
                    windowId = 1,
                    type = A11yWindowType.APPLICATION,
                    layer = 10,
                    packageName = "com.example.cycle",
                    root = root
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )

        assertEquals(3, snapshot.elements.size)
        assertEquals(listOf("root_btn", "child_btn", "grandchild_btn"), snapshot.elements.map { it.text })
    }

    @Test
    fun `multi-window resolver excludes self overlay and system bars while prioritizing high-layer popups`() {
        val selfOverlayWindow = A11yWindowRaw(
            windowId = 100,
            type = A11yWindowType.ACCESSIBILITY_OVERLAY,
            layer = 999,
            packageName = AccessibilityRootResolver.DEFAULT_SELF_PACKAGE,
            isActive = false,
            isFocused = false,
            root = A11yNodeRaw(
                text = "悬浮球",
                clickable = true,
                boundsInScreen = A11yBoundsRaw(900, 900, 1050, 1050)
            )
        )
        val statusBarWindow = A11yWindowRaw(
            windowId = 101,
            type = A11yWindowType.SYSTEM,
            layer = 500,
            packageName = "com.android.systemui",
            title = "StatusBar",
            isActive = false,
            isFocused = false,
            root = A11yNodeRaw(
                text = "12:00",
                boundsInScreen = A11yBoundsRaw(0, 0, 1080, 80)
            )
        )
        val imeWindow = A11yWindowRaw(
            windowId = 102,
            type = A11yWindowType.INPUT_METHOD,
            layer = 400,
            packageName = "com.sohu.inputmethod.sogou",
            root = A11yNodeRaw(
                text = "Enter",
                clickable = true,
                boundsInScreen = A11yBoundsRaw(0, 1500, 1080, 2400)
            )
        )
        val mainAppWindow = A11yWindowRaw(
            windowId = 10,
            type = A11yWindowType.APPLICATION,
            layer = 10,
            packageName = "com.example.app",
            isActive = true,
            isFocused = false,
            root = A11yNodeRaw(
                text = "首页按钮",
                clickable = true,
                boundsInScreen = A11yBoundsRaw(100, 200, 400, 320)
            )
        )
        val popupDialogWindow = A11yWindowRaw(
            windowId = 20,
            type = A11yWindowType.APPLICATION,
            layer = 30,
            packageName = "com.example.app",
            isActive = true,
            isFocused = true,
            root = A11yNodeRaw(
                text = "允许权限弹窗",
                clickable = true,
                boundsInScreen = A11yBoundsRaw(200, 900, 880, 1300)
            )
        )

        val resolved = AccessibilityRootResolver.resolve(
            listOf(selfOverlayWindow, statusBarWindow, imeWindow, mainAppWindow, popupDialogWindow)
        )
        assertEquals(listOf(20, 10), resolved.map { it.windowId })

        val snapshot = AccessibilityTreeBuilder.build(
            windows = resolved,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(PerceptionMode.HYBRID_A11Y_AND_VISION, snapshot.perceptionMode)
        assertEquals(2, snapshot.windowCount)
        assertEquals(listOf("允许权限弹窗", "首页按钮"), snapshot.elements.map { it.text })
    }

    @Test
    fun `main thread guard fails loudly as degraded snapshot if reader runs on main thread`() =
        runBlocking {
            val gate = createGate(isMainThread = { true })
            val snapshot = gate.readSnapshot(
                screenWidth = 1080,
                screenHeight = 2400,
                foregroundPackageName = "com.example.app"
            ) {
                emptyList()
            }
            assertTrue(snapshot.degraded)
            assertEquals(PerceptionMode.PURE_VISION, snapshot.perceptionMode)
            assertTrue(snapshot.degradedReason.orEmpty().contains("主线程"))
        }

    @Test
    fun `cancellation or timeout before task starts releases inFlightRead and subsequent read succeeds`() =
        runBlocking {
            val queuedTasks = mutableListOf<Runnable>()
            var executeImmediately = false
            val worker = Executors.newSingleThreadExecutor()
            val deferringExecutor = object : AbstractExecutorService() {
                override fun shutdown() = worker.shutdown()
                override fun shutdownNow() = worker.shutdownNow()
                override fun isShutdown() = worker.isShutdown
                override fun isTerminated() = worker.isTerminated
                override fun awaitTermination(timeout: Long, unit: TimeUnit) = worker.awaitTermination(timeout, unit)
                override fun execute(command: Runnable) {
                    if (executeImmediately) {
                        worker.execute(command)
                    } else {
                        queuedTasks += command
                    }
                }
            }

            val gate = A11yReadGate(executor = deferringExecutor)
            try {
                // 1. Timeout before queued task ever begins running
                val timedOut = gate.readSnapshot(
                    screenWidth = 1080,
                    screenHeight = 2400,
                    timeoutMs = 30L
                ) {
                    error("Unstarted task should not run after timeout cancellation")
                }
                assertTrue(timedOut.degraded)
                assertFalse("inFlightRead must reset when timed out before task start", gate.isReadInFlight)

                // Even if the stale queued runnable is later drained, it must bail out safely
                queuedTasks.forEach { it.run() }
                queuedTasks.clear()
                assertFalse(gate.isReadInFlight)

                // 2. Coroutine cancellation before queued task begins running
                val submitted = CompletableDeferred<Unit>()
                val cancellingExecutor = object : AbstractExecutorService() {
                    override fun shutdown() = worker.shutdown()
                    override fun shutdownNow() = worker.shutdownNow()
                    override fun isShutdown() = worker.isShutdown
                    override fun isTerminated() = worker.isTerminated
                    override fun awaitTermination(timeout: Long, unit: TimeUnit) = worker.awaitTermination(timeout, unit)
                    override fun execute(command: Runnable) {
                        if (executeImmediately) {
                            worker.execute(command)
                        } else {
                            queuedTasks += command
                            submitted.complete(Unit)
                        }
                    }
                }
                val cancelGate = A11yReadGate(executor = cancellingExecutor)
                val job = launch {
                    cancelGate.readSnapshot(screenWidth = 1080, screenHeight = 2400, timeoutMs = 5_000L) {
                        emptyList()
                    }
                }
                submitted.await()
                job.cancel(CancellationException("user barge-in"))
                job.join()
                assertFalse("inFlightRead must reset when cancelled before task start", cancelGate.isReadInFlight)

                // 3. Subsequent normal read succeeds without permanent degraded lockout
                executeImmediately = true
                val recovered = cancelGate.readSnapshot(
                    screenWidth = 1080,
                    screenHeight = 2400,
                    foregroundPackageName = "com.example.recovered"
                ) {
                    listOf(
                        A11yWindowRaw(
                            windowId = 7,
                            type = A11yWindowType.APPLICATION,
                            layer = 10,
                            packageName = "com.example.recovered",
                            isActive = true,
                            root = A11yNodeRaw(
                                text = "恢复按钮",
                                clickable = true,
                                boundsInScreen = A11yBoundsRaw(100, 100, 400, 220)
                            )
                        )
                    )
                }
                assertFalse(recovered.degraded)
                assertEquals(PerceptionMode.HYBRID_A11Y_AND_VISION, recovered.perceptionMode)
                assertEquals(listOf("恢复按钮"), recovered.elements.map { it.text })
                assertFalse(cancelGate.isReadInFlight)
            } finally {
                worker.shutdownNow()
            }
        }

    @Test
    fun `rejected executor submission resets inFlightRead and returns degraded snapshot`() =
        runBlocking {
            val gate = createGate()
            gate.shutdown()

            val snapshot = gate.readSnapshot(
                screenWidth = 1080,
                screenHeight = 2400,
                foregroundPackageName = "com.example.app"
            ) {
                emptyList()
            }

            assertTrue(snapshot.degraded)
            assertEquals(PerceptionMode.PURE_VISION, snapshot.perceptionMode)
            assertTrue(snapshot.degradedReason.orEmpty().contains("提交失败"))
            assertFalse("inFlightRead must reset when executor.submit rejects", gate.isReadInFlight)
        }

    @Test
    fun `prunes redundant containers, clamps bounds to 0-1000, caps summary, and switches games to PURE_VISION`() =
        runBlocking {
            val gate = createGate()

            // Regular app with nested empty FrameLayouts + offscreen + invisible nodes + real button
            val invisibleBtn = A11yNodeRaw(
                text = "隐藏按钮",
                clickable = true,
                visibleToUser = false,
                boundsInScreen = A11yBoundsRaw(100, 100, 300, 200)
            )
            val emptyContainer = A11yNodeRaw(
                className = "android.widget.FrameLayout",
                clickable = false,
                boundsInScreen = A11yBoundsRaw(0, 0, 1080, 2400)
            )
            val realButton = A11yNodeRaw(
                text = "立即登录",
                contentDesc = "登录按钮",
                viewId = "com.example.app:id/btn_login",
                className = "android.widget.Button",
                clickable = true,
                boundsInScreen = A11yBoundsRaw(-40, 1200, 1120, 1440)
            )
            emptyContainer.children += invisibleBtn
            emptyContainer.children += realButton

            val appSnapshot = gate.readSnapshot(
                screenWidth = 1080,
                screenHeight = 2400,
                foregroundPackageName = "com.example.app",
                foregroundActivityName = "LoginActivity"
            ) {
                listOf(
                    A11yWindowRaw(
                        windowId = 1,
                        type = A11yWindowType.APPLICATION,
                        layer = 10,
                        packageName = "com.example.app",
                        isActive = true,
                        root = emptyContainer
                    )
                )
            }

            assertFalse(appSnapshot.degraded)
            assertEquals(PerceptionMode.HYBRID_A11Y_AND_VISION, appSnapshot.perceptionMode)
            assertEquals(1, appSnapshot.elements.size)
            val el = appSnapshot.elements.single()
            assertEquals("立即登录", el.text)
            assertEquals("btn_login", el.viewId)
            assertEquals(listOf(0, 500, 1000, 600), el.bounds)
            val summary = appSnapshot.toCompactPromptSummary(maxChars = 200)
            assertTrue(summary.length <= 200)
            assertTrue(summary.contains("立即登录"))
            val tightSummary = appSnapshot.toCompactPromptSummary(maxChars = 80)
            assertTrue(tightSummary.length <= 80)

            // Mobile game with only SurfaceView shell -> automatically switches to PURE_VISION
            val gameRoot = A11yNodeRaw(
                className = "android.widget.FrameLayout",
                boundsInScreen = A11yBoundsRaw(0, 0, 2400, 1080),
                children = mutableListOf(
                    A11yNodeRaw(
                        className = "android.view.SurfaceView",
                        clickable = true,
                        boundsInScreen = A11yBoundsRaw(0, 0, 2400, 1080)
                    )
                )
            )
            val gameSnapshot = gate.readSnapshot(
                screenWidth = 2400,
                screenHeight = 1080,
                foregroundPackageName = "com.miHoYo.Yuanshen"
            ) {
                listOf(
                    A11yWindowRaw(
                        windowId = 2,
                        type = A11yWindowType.APPLICATION,
                        layer = 10,
                        packageName = "com.miHoYo.Yuanshen",
                        isActive = true,
                        root = gameRoot
                    )
                )
            }

            assertFalse(gameSnapshot.degraded)
            assertEquals(PerceptionMode.PURE_VISION, gameSnapshot.perceptionMode)
            assertTrue(gameSnapshot.elements.isEmpty())
            assertEquals("", gameSnapshot.toCompactPromptSummary())
        }
}
