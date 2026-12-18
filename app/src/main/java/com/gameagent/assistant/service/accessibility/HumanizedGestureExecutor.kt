package com.gameagent.assistant.service.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import com.gameagent.assistant.core.config.HumanizedTouchProfile
import com.gameagent.assistant.overlay.GestureTarget
import com.gameagent.assistant.overlay.OverlayClearWayHost
import com.gameagent.assistant.overlay.ScreenPoint
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

data class JitterConfig(
    val maxOffsetPx: Float = 6f,
    val minTapDurationMs: Long = 45L,
    val maxTapDurationMs: Long = 115L,
    val minSwipeDurationMs: Long = 220L,
    val maxSwipeDurationMs: Long = 380L,
    val edgeSafeMarginPx: Float = GestureTrajectoryPlanner.DEFAULT_EDGE_SAFE_MARGIN_PX,
    val settleDurationMs: Long = GestureTrajectoryPlanner.SETTLE_DURATION_MS
) {
    companion object {
        fun fromProfile(profile: HumanizedTouchProfile): JitterConfig = when (profile) {
            HumanizedTouchProfile.STANDARD -> JitterConfig()
            HumanizedTouchProfile.CONSERVATIVE -> JitterConfig(
                maxOffsetPx = 9f,
                minTapDurationMs = 70L,
                maxTapDurationMs = 155L,
                minSwipeDurationMs = 320L,
                maxSwipeDurationMs = 540L
            )
        }
    }
}

/**
 * Abstracts low-level gesture dispatch so [HumanizedGestureExecutor] uses real
 * [AccessibilityService.dispatchGesture] on Android while remaining JVM-testable.
 */
fun interface GestureDispatchBackend {
    suspend fun dispatch(
        request: GestureDispatchRequest,
        onRegisterCancellation: (CancellableContinuation<Boolean>) -> Unit,
        isStillValid: () -> Boolean
    ): Boolean
}

sealed class GestureDispatchRequest {
    data class Tap(val x: Float, val y: Float, val durationMs: Long) : GestureDispatchRequest()
    data class Swipe(
        val startX: Float,
        val startY: Float,
        val controlX: Float,
        val controlY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long,
        val settleDurationMs: Long = GestureTrajectoryPlanner.SETTLE_DURATION_MS
    ) : GestureDispatchRequest()
    data object Back : GestureDispatchRequest()
}

/**
 * Pure-Kotlin abstraction of AOSP two-stage continued swipe dispatch:
 * 1. First `dispatchGesture` dispatches ONLY `mainStroke` with `willContinue = true`.
 * 2. Only after `mainStroke` completes (and while not cancelled), a second `dispatchGesture`
 *    dispatches `mainStroke.continueStroke(settlePath, 0L, settleDurationMs, false)`.
 */
internal interface TwoStageSwipeDriver<StrokeT> {
    fun createMainStroke(request: GestureDispatchRequest.Swipe): StrokeT
    fun createContinueSettleStroke(mainStroke: StrokeT, request: GestureDispatchRequest.Swipe): StrokeT
    suspend fun dispatchStroke(
        stroke: StrokeT,
        onRegisterCancellation: (CancellableContinuation<Boolean>) -> Unit,
        isStillValid: () -> Boolean
    ): Boolean
}

internal suspend fun <StrokeT> executeTwoStageSwipe(
    driver: TwoStageSwipeDriver<StrokeT>,
    request: GestureDispatchRequest.Swipe,
    onRegisterCancellation: (CancellableContinuation<Boolean>) -> Unit,
    isStillValid: () -> Boolean
): Boolean {
    if (!isStillValid() || !currentCoroutineContext().isActive) return false
    val mainStroke = driver.createMainStroke(request)
    val mainCompleted = driver.dispatchStroke(mainStroke, onRegisterCancellation, isStillValid)
    if (!mainCompleted || !isStillValid() || !currentCoroutineContext().isActive) {
        return false
    }
    val settleStroke = driver.createContinueSettleStroke(mainStroke, request)
    return driver.dispatchStroke(settleStroke, onRegisterCancellation, isStillValid)
}

class HumanizedGestureExecutor internal constructor(
    private val backend: GestureDispatchBackend,
    jitter: JitterConfig = JitterConfig(),
    clearWayHost: OverlayClearWayHost? = null,
    onTapVisual: ((NormalizedPoint) -> Unit)? = null,
    onSwipeVisual: ((NormalizedPoint, NormalizedPoint) -> Unit)? = null,
    private val planner: GestureTrajectoryPlanner = GestureTrajectoryPlanner()
) {
    @Volatile
    var jitter: JitterConfig = jitter
        private set

    fun updateTouchProfile(profile: HumanizedTouchProfile) {
        jitter = JitterConfig.fromProfile(profile)
    }
    constructor(
        service: AccessibilityService,
        jitter: JitterConfig = JitterConfig()
    ) : this(
        backend = AndroidAccessibilityGestureBackend(service),
        jitter = jitter
    )

    private val dispatchMutex = Mutex()
    private val cancelGeneration = AtomicLong(0L)
    private val pendingContinuations = ConcurrentLinkedQueue<CancellableContinuation<Boolean>>()

    internal val pendingContinuationCount: Int
        get() = pendingContinuations.size

    @Volatile
    var clearWayHost: OverlayClearWayHost? = clearWayHost

    @Volatile
    var onTapVisual: ((NormalizedPoint) -> Unit)? = onTapVisual

    @Volatile
    var onSwipeVisual: ((NormalizedPoint, NormalizedPoint) -> Unit)? = onSwipeVisual

    fun cancelPendingGestures() {
        cancelGeneration.incrementAndGet()
        while (true) {
            val cont = pendingContinuations.poll() ?: break
            if (cont.isActive) {
                cont.resume(false)
            }
        }
    }

    suspend fun tap(
        point: NormalizedPoint,
        viewport: ViewportRect,
        applyJitter: Boolean = true,
        jitterPxOverride: Float? = null,
        dwellMsRange: LongRange? = null,
        targetClampBox: NormalizedBox? = null
    ): Boolean {
        val effectiveJitter = jitterPxOverride ?: jitter.maxOffsetPx
        val effectiveDwell = dwellMsRange ?: (jitter.minTapDurationMs..jitter.maxTapDurationMs)
        val planned = planner.planTap(
            point = point,
            viewport = viewport,
            jitterPx = effectiveJitter,
            dwellMsRange = effectiveDwell,
            applyJitter = applyJitter,
            targetClampBox = targetClampBox
        )

        val request = GestureDispatchRequest.Tap(planned.x, planned.y, planned.dwellMs)
        val target = GestureTarget.PointTarget(ScreenPoint(planned.x, planned.y))
        return executeGuarded(target = target, request = request) {
            onTapVisual?.invoke(point)
        }
    }

    suspend fun swipe(
        start: NormalizedPoint,
        end: NormalizedPoint,
        viewport: ViewportRect,
        durationMsRangeOverride: LongRange? = null
    ): Boolean {
        val effectiveRange = durationMsRangeOverride ?: (jitter.minSwipeDurationMs..jitter.maxSwipeDurationMs)
        val planned = planner.planSwipe(
            start = start,
            end = end,
            viewport = viewport,
            jitterPx = jitter.maxOffsetPx,
            durationMsRange = effectiveRange,
            minEdgeMarginPx = jitter.edgeSafeMarginPx,
            settleDurationMs = jitter.settleDurationMs
        )

        val request = GestureDispatchRequest.Swipe(
            startX = planned.startX,
            startY = planned.startY,
            controlX = planned.controlX,
            controlY = planned.controlY,
            endX = planned.endX,
            endY = planned.endY,
            durationMs = planned.moveDurationMs,
            settleDurationMs = planned.settleDurationMs
        )
        val target = GestureTarget.SegmentTarget(
            start = ScreenPoint(planned.startX, planned.startY),
            end = ScreenPoint(planned.endX, planned.endY)
        )
        return executeGuarded(target = target, request = request) {
            onSwipeVisual?.invoke(start, end)
        }
    }

    suspend fun back(): Boolean {
        val generationAtEnqueue = cancelGeneration.get()
        return dispatchMutex.withLock {
            if (cancelGeneration.get() != generationAtEnqueue) {
                return@withLock false
            }
            val registeredConts = mutableListOf<CancellableContinuation<Boolean>>()
            try {
                backend.dispatch(
                    request = GestureDispatchRequest.Back,
                    onRegisterCancellation = { cont ->
                        registeredConts += cont
                        pendingContinuations.add(cont)
                        cont.invokeOnCancellation { pendingContinuations.remove(cont) }
                    },
                    isStillValid = { cancelGeneration.get() == generationAtEnqueue }
                )
            } finally {
                registeredConts.forEach { pendingContinuations.remove(it) }
            }
        }
    }

    private suspend fun executeGuarded(
        target: GestureTarget,
        request: GestureDispatchRequest,
        notifyVisual: () -> Unit
    ): Boolean {
        val generationAtEnqueue = cancelGeneration.get()
        return dispatchMutex.withLock {
            if (cancelGeneration.get() != generationAtEnqueue) {
                return@withLock false
            }
            notifyVisual()
            val registeredConts = mutableListOf<CancellableContinuation<Boolean>>()
            val runDispatch: suspend () -> Boolean = {
                try {
                    backend.dispatch(
                        request = request,
                        onRegisterCancellation = { cont ->
                            registeredConts += cont
                            pendingContinuations.add(cont)
                            cont.invokeOnCancellation { pendingContinuations.remove(cont) }
                        },
                        isStillValid = { cancelGeneration.get() == generationAtEnqueue }
                    )
                } finally {
                    registeredConts.forEach { pendingContinuations.remove(it) }
                }
            }
            val host = clearWayHost
            if (host != null) {
                host.clearWay(target, runDispatch)
            } else {
                runDispatch()
            }
        }
    }

    private class AndroidAccessibilityGestureBackend(
        private val service: AccessibilityService
    ) : GestureDispatchBackend {

        private val swipeDriver = object : TwoStageSwipeDriver<GestureDescription.StrokeDescription> {
            override fun createMainStroke(request: GestureDispatchRequest.Swipe): GestureDescription.StrokeDescription {
                val mainPath = Path().apply {
                    moveTo(request.startX, request.startY)
                    quadTo(request.controlX, request.controlY, request.endX, request.endY)
                }
                return GestureDescription.StrokeDescription(
                    mainPath,
                    0L,
                    request.durationMs,
                    true
                )
            }

            override fun createContinueSettleStroke(
                mainStroke: GestureDescription.StrokeDescription,
                request: GestureDispatchRequest.Swipe
            ): GestureDescription.StrokeDescription {
                val settlePath = Path().apply {
                    moveTo(request.endX, request.endY)
                    lineTo(request.endX, request.endY)
                }
                return mainStroke.continueStroke(
                    settlePath,
                    0L,
                    request.settleDurationMs,
                    false
                )
            }

            override suspend fun dispatchStroke(
                stroke: GestureDescription.StrokeDescription,
                onRegisterCancellation: (CancellableContinuation<Boolean>) -> Unit,
                isStillValid: () -> Boolean
            ): Boolean {
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                return dispatchSingleGesture(gesture, onRegisterCancellation, isStillValid)
            }
        }

        override suspend fun dispatch(
            request: GestureDispatchRequest,
            onRegisterCancellation: (CancellableContinuation<Boolean>) -> Unit,
            isStillValid: () -> Boolean
        ): Boolean {
            return when (request) {
                is GestureDispatchRequest.Tap -> {
                    val path = Path().apply { moveTo(request.x, request.y) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, request.durationMs)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    dispatchSingleGesture(gesture, onRegisterCancellation, isStillValid)
                }
                is GestureDispatchRequest.Swipe -> {
                    executeTwoStageSwipe(
                        driver = swipeDriver,
                        request = request,
                        onRegisterCancellation = onRegisterCancellation,
                        isStillValid = isStillValid
                    )
                }
                GestureDispatchRequest.Back -> {
                    if (!isStillValid()) {
                        false
                    } else {
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    }
                }
            }
        }

        private suspend fun dispatchSingleGesture(
            gesture: GestureDescription,
            onRegisterCancellation: (CancellableContinuation<Boolean>) -> Unit,
            isStillValid: () -> Boolean
        ): Boolean {
            return suspendCancellableCoroutine { cont ->
                if (!isStillValid()) {
                    cont.resume(false)
                    return@suspendCancellableCoroutine
                }
                onRegisterCancellation(cont)

                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) {
                            cont.resume(isStillValid())
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }

                val accepted = service.dispatchGesture(gesture, callback, null)
                if (!accepted && cont.isActive) {
                    cont.resume(false)
                }
            }
        }
    }
}
