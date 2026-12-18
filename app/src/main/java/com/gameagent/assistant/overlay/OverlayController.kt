package com.gameagent.assistant.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.gameagent.assistant.BuildConfig
import com.gameagent.assistant.core.config.ThemeMode
import com.gameagent.assistant.core.config.VoiceMode
import com.gameagent.assistant.core.config.isSystemDarkMode
import com.gameagent.assistant.core.config.resolveIsDarkTheme
import com.gameagent.assistant.service.accessibility.GameAccessibilityService
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

enum class CapsuleLampState {
    IDLE,
    RUNNING,
    WAITING_HUMAN,
    ERROR
}

data class OverlayPipelineItem(
    val id: String,
    val displayName: String,
    val sceneLabel: String,
    val isRunning: Boolean = false
)

data class OverlayChatMessage(
    val id: Long,
    val role: String,
    val text: String,
    val badge: String = ""
)

/**
 * Dual-layer TYPE_ACCESSIBILITY_OVERLAY controller:
 * 1. Full-screen lightweight native [CanvasOverlayView] (default FLAG_NOT_TOUCHABLE)
 *    for 0.5s tap ripples, 0.5s swipe arrows, recognition boxes, top intent banner, and manual pinning.
 * 2. Skydive-style edge-docking [WebView] capsule (default collapsed) and minimalist expanded
 *    dialogue/task panel with landscape safe-area avoidance, drag edge-snapping, and ClearWay pass-through.
 */
class OverlayController(
    private val accessibilityContextProvider: () -> Context? = { GameAccessibilityService.instance },
    private val onToggleAnnotationMode: (Boolean) -> Unit,
    private val onAnnotationPointPicked: (NormalizedPoint) -> Unit,
    private val onToggleVoice: () -> Unit,
    private val onStartPushToTalk: () -> Unit,
    private val onStopPushToTalk: () -> Unit,
    private val onToggleRecording: () -> Unit,
    private val onSubmitCommand: (String) -> Unit,
    private val onStartSavedPipeline: (String) -> Unit = {},
    private val onStopSavedPipeline: () -> Unit = {},
    private val onConfirmHotPatch: () -> Unit,
    private val onDiscardHotPatch: () -> Unit = {},
    private val onRollbackHotPatch: () -> Unit,
    private val onRollbackSnapshot: (String) -> Unit = {},
    private val onEmergencyStop: () -> Unit,
    private val onRequestStopService: () -> Unit,
    private val onResumeAfterTakeOver: () -> Unit = {},
    private val onClearAnnotationHighlight: () -> Unit = {},
    private val onClearConversation: () -> Unit = {}
) : OverlayClearWayHost {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeWindowManager: WindowManager? = null
    private var canvasView: CanvasOverlayView? = null
    private var canvasParams: WindowManager.LayoutParams? = null
    private var webView: WebView? = null
    private var webParams: WindowManager.LayoutParams? = null

    private var isShown = false
    private var isAnnotationMode = false
    private var isCollapsed = true
    private var isHiddenForCapture = false
    private var isClearWayPassThrough = false
    private var savedFlagsBeforeClearWay: Int? = null
    private var savedAlphaBeforeClearWay: Float = 1.0f
    private var isDragging = false
    private var isPageLoaded = false

    private var lastScreenWidth = 0
    private var lastScreenHeight = 0
    private var lastInsets = ScreenInsets()

    // Cached state pushed atomically on page load and incrementally on updates.
    private var currentVoiceMode: VoiceMode = VoiceMode.TEXT_ONLY
    private var currentThemeMode: ThemeMode = ThemeMode.FOLLOW_SYSTEM
    private var currentIsDarkTheme: Boolean = false
    private var currentVoiceListening: Boolean = false
    private var currentLampState: CapsuleLampState = CapsuleLampState.IDLE
    private var currentPipelines: List<OverlayPipelineItem> = emptyList()
    private var currentStateBadge: String = "待命中"
    private var currentIntentText: String = "待命中"
    private var currentStatusText: String = "待命中"
    private var currentTranscriptText: String = ""
    private var currentErrorMessage: String? = null
    private var currentKillSwitchHint: String = ""
    private var currentIsRecording: Boolean = false
    private var currentRecordingStepCount: Int = 0
    private var currentManualPinReason: String? = null
    private var currentTakeOverReason: String? = null
    private var currentPendingPatchSummary: String? = null
    private var currentSnapshotPipelineId: String? = null
    private var currentSnapshots: List<String> = emptyList()
    private val currentChatMessages = ArrayDeque<OverlayChatMessage>()
    private var nextChatMessageId = 1L
    private var currentAnnotationHighlightLabel: String? = null

    private val clearWayCoordinator = ClearWayCoordinator(
        cardBoundsProvider = { currentControlCardScreenRect() },
        applyPassThrough = { passThrough, alpha ->
            applyCardPassThrough(passThrough, alpha)
        }
    )

    fun show() {
        if (isShown) return
        val a11yContext = accessibilityContextProvider()
            ?: throw IllegalStateException(
                "无障碍服务未连接，无法挂载悬浮控制层。请先开启「灵指触控」无障碍服务。"
            )
        val wm = a11yContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        isCollapsed = true
        isPageLoaded = false

        val (dims, insets) = queryScreenBoundsAndInsets(a11yContext)
        lastScreenWidth = dims.first
        lastScreenHeight = dims.second
        lastInsets = insets

        val (estW, estH) = estimateViewSize(a11yContext, collapsed = true)
        val initialPos = CapsuleDockingLayout.defaultPosition(
            screenWidth = lastScreenWidth,
            screenHeight = lastScreenHeight,
            viewWidth = estW,
            viewHeight = estH,
            insets = lastInsets
        )

        val canvas = CanvasOverlayView(a11yContext) { point ->
            onAnnotationPointPicked(point)
        }.apply {
            currentIsDarkTheme = resolveIsDarkTheme(
                themeMode = currentThemeMode,
                systemNightModeActive = isSystemDarkMode(a11yContext.resources.configuration)
            )
            setTheme(currentIsDarkTheme)
        }
        val cParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )

        val card = createFloatingWebView(a11yContext)
        val wParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialPos.x
            y = initialPos.y
        }

        attachDragSupport(card, wParams, wm, a11yContext)
        attachLayoutRefinement(card, wParams, wm, a11yContext)

        wm.addView(canvas, cParams)
        try {
            wm.addView(card, wParams)
        } catch (e: Throwable) {
            if (canvas.isAttachedToWindow) {
                wm.removeView(canvas)
            }
            card.destroy()
            throw e
        }

        activeWindowManager = wm
        canvasView = canvas
        canvasParams = cParams
        webView = card
        webParams = wParams
        isShown = true
        isHiddenForCapture = false
        isClearWayPassThrough = false
        savedFlagsBeforeClearWay = null
        savedAlphaBeforeClearWay = 1.0f
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createFloatingWebView(windowContext: Context): WebView {
        val bridge = OverlayJsBridge(
            onToggleAnnotation = {
                mainHandler.post { onToggleAnnotationMode(!isAnnotationMode) }
            },
            onToggleCollapse = {
                mainHandler.post { setCollapsedInternal(!isCollapsed) }
            },
            onOpenTextCommand = {
                mainHandler.post { openTextCommandPanel() }
            },
            onToggleVoice = { mainHandler.post(onToggleVoice) },
            onStartPushToTalk = { mainHandler.post(onStartPushToTalk) },
            onStopPushToTalk = { mainHandler.post(onStopPushToTalk) },
            onToggleRecording = { mainHandler.post(onToggleRecording) },
            onSubmitCommand = { text ->
                mainHandler.post {
                    setWebCardFocusable(false)
                    onSubmitCommand(text)
                }
            },
            onSetInputFocusable = { focusable ->
                mainHandler.post { setWebCardFocusable(focusable) }
            },
            onStartPipeline = { pipelineId ->
                mainHandler.post { onStartSavedPipeline(pipelineId) }
            },
            onStopPipeline = {
                mainHandler.post(onStopSavedPipeline)
            },
            onConfirmPatch = { mainHandler.post(onConfirmHotPatch) },
            onDiscardPatch = { mainHandler.post(onDiscardHotPatch) },
            onRollbackPatch = { mainHandler.post(onRollbackHotPatch) },
            onRollbackSnapshot = { snapId -> mainHandler.post { onRollbackSnapshot(snapId) } },
            onResumeTakeOver = { mainHandler.post(onResumeAfterTakeOver) },
            onClearAnnotationHighlight = {
                mainHandler.post {
                    clearAnnotationHighlightInternal()
                    onClearAnnotationHighlight()
                }
            },
            onClearConversation = {
                mainHandler.post {
                    clearChatHistoryInternal()
                    clearAnnotationHighlightInternal()
                    onClearConversation()
                }
            },
            onEmergencyStop = { mainHandler.post(onEmergencyStop) },
            onStopService = { mainHandler.post(onRequestStopService) }
        )
        return WebView(windowContext).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            addJavascriptInterface(bridge, "AndroidBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pushAllStateToWebView()
                }
            }
            loadUrl("file:///android_asset/overlay/index.html")
        }
    }

    private fun pushAllStateToWebView() {
        val card = webView ?: return
        if (!isShown) return
        isPageLoaded = true
        syncThemeWithSystemInternal(card.context.resources.configuration)
        card.evaluateJavascript("window.setCollapsed($isCollapsed)", null)
        card.evaluateJavascript("window.setVoiceMode(${JSONObject.quote(currentVoiceMode.name)})", null)
        card.evaluateJavascript("window.setVoiceListening($currentVoiceListening)", null)
        card.evaluateJavascript("window.setLampState(${JSONObject.quote(currentLampState.name)})", null)
        card.evaluateJavascript("window.setStateBadge(${JSONObject.quote(currentStateBadge)})", null)
        card.evaluateJavascript("window.setIntent(${JSONObject.quote(currentIntentText)})", null)
        card.evaluateJavascript("window.setStatus(${JSONObject.quote(currentStatusText)})", null)
        card.evaluateJavascript("window.setKillSwitchHint(${JSONObject.quote(currentKillSwitchHint)})", null)
        if (currentTranscriptText.isNotEmpty()) {
            card.evaluateJavascript("window.setTranscript(${JSONObject.quote(currentTranscriptText)})", null)
        }
        card.evaluateJavascript("window.setError(${JSONObject.quote(currentErrorMessage.orEmpty())})", null)
        card.evaluateJavascript("window.setRecordingState($currentIsRecording, $currentRecordingStepCount)", null)
        card.evaluateJavascript("window.setAnnotationMode($isAnnotationMode)", null)
        card.evaluateJavascript("window.setManualPinPrompt(${JSONObject.quote(currentManualPinReason.orEmpty())})", null)
        card.evaluateJavascript("window.setTakeOverPrompt(${JSONObject.quote(currentTakeOverReason.orEmpty())})", null)
        card.evaluateJavascript("window.setPatchPrompt(${JSONObject.quote(currentPendingPatchSummary.orEmpty())})", null)
        card.evaluateJavascript(
            "window.setAnnotationHighlight(${currentAnnotationHighlightLabel != null}, ${JSONObject.quote(currentAnnotationHighlightLabel.orEmpty())})",
            null
        )
        pushChatMessagesToJs(card)
        pushPipelinesToJs(card)
        pushSnapshotsToJs(card)
    }

    private fun attachLayoutRefinement(
        view: WebView,
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        windowContext: Context
    ) {
        view.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (newW <= 0 || newH <= 0) return@addOnLayoutChangeListener
            if (newW == oldW && newH == oldH) return@addOnLayoutChangeListener
            if (!isShown || isDragging || isHiddenForCapture || !view.isAttachedToWindow) {
                return@addOnLayoutChangeListener
            }

            val (dims, insets) = queryScreenBoundsAndInsets(windowContext)
            lastScreenWidth = dims.first
            lastScreenHeight = dims.second
            lastInsets = insets

            val target = if (isCollapsed) {
                CapsuleDockingLayout.snapToNearestSafeEdge(
                    currentX = params.x,
                    currentY = params.y,
                    screenWidth = dims.first,
                    screenHeight = dims.second,
                    viewWidth = newW,
                    viewHeight = newH,
                    insets = insets
                )
            } else {
                CapsuleDockingLayout.clampExpandedPosition(
                    currentX = params.x,
                    currentY = params.y,
                    screenWidth = dims.first,
                    screenHeight = dims.second,
                    viewWidth = newW,
                    viewHeight = newH,
                    insets = insets
                )
            }
            if (params.x != target.x || params.y != target.y) {
                params.x = target.x
                params.y = target.y
                view.post {
                    if (isShown && !isDragging && view.isAttachedToWindow) {
                        wm.updateViewLayout(view, params)
                    }
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragSupport(
        view: WebView,
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        windowContext: Context
    ) {
        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    moved = false
                    isDragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!moved && (abs(dx) > 10 || abs(dy) > 10)) {
                        moved = true
                        isDragging = true
                        val cancelEvent = MotionEvent.obtain(event).apply {
                            action = MotionEvent.ACTION_CANCEL
                        }
                        try {
                            view.onTouchEvent(cancelEvent)
                        } finally {
                            cancelEvent.recycle()
                        }
                    }
                    if (moved) {
                        val (dims, _) = queryScreenBoundsAndInsets(windowContext)
                        val maxX = (dims.first - view.width.coerceAtLeast(1)).coerceAtLeast(0)
                        val maxY = (dims.second - view.height.coerceAtLeast(1)).coerceAtLeast(0)
                        params.x = (startX + dx).coerceIn(0, maxX)
                        params.y = (startY + dy).coerceIn(0, maxY)
                        if (isShown && view.isAttachedToWindow) {
                            wm.updateViewLayout(view, params)
                        }
                    }
                    moved
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasMoved = moved
                    moved = false
                    isDragging = false
                    if (wasMoved && isShown && view.isAttachedToWindow) {
                        val (dims, insets) = queryScreenBoundsAndInsets(windowContext)
                        lastScreenWidth = dims.first
                        lastScreenHeight = dims.second
                        lastInsets = insets
                        val (viewW, viewH) = currentViewSize(view, windowContext, isCollapsed)
                        val docked = if (isCollapsed) {
                            CapsuleDockingLayout.snapToNearestSafeEdge(
                                currentX = params.x,
                                currentY = params.y,
                                screenWidth = dims.first,
                                screenHeight = dims.second,
                                viewWidth = viewW,
                                viewHeight = viewH,
                                insets = insets
                            )
                        } else {
                            CapsuleDockingLayout.clampExpandedPosition(
                                currentX = params.x,
                                currentY = params.y,
                                screenWidth = dims.first,
                                screenHeight = dims.second,
                                viewWidth = viewW,
                                viewHeight = viewH,
                                insets = insets
                            )
                        }
                        if (params.x != docked.x || params.y != docked.y) {
                            params.x = docked.x
                            params.y = docked.y
                            wm.updateViewLayout(view, params)
                        }
                    }
                    wasMoved
                }
                else -> moved
            }
        }
    }

    private fun setCollapsedInternal(collapsed: Boolean) {
        if (isCollapsed == collapsed) return
        isCollapsed = collapsed
        if (collapsed) {
            setWebCardFocusable(false)
        }
        val card = webView
        val params = webParams
        val wm = activeWindowManager
        if (card != null && params != null && wm != null && isShown && card.isAttachedToWindow) {
            val (dims, insets) = queryScreenBoundsAndInsets(card.context)
            lastScreenWidth = dims.first
            lastScreenHeight = dims.second
            lastInsets = insets
            val (estW, estH) = estimateViewSize(card.context, collapsed)
            val target = if (collapsed) {
                CapsuleDockingLayout.snapToNearestSafeEdge(
                    currentX = params.x,
                    currentY = params.y,
                    screenWidth = dims.first,
                    screenHeight = dims.second,
                    viewWidth = estW,
                    viewHeight = estH,
                    insets = insets
                )
            } else {
                CapsuleDockingLayout.clampExpandedPosition(
                    currentX = params.x,
                    currentY = params.y,
                    screenWidth = dims.first,
                    screenHeight = dims.second,
                    viewWidth = estW,
                    viewHeight = estH,
                    insets = insets
                )
            }
            if (params.x != target.x || params.y != target.y) {
                params.x = target.x
                params.y = target.y
                wm.updateViewLayout(card, params)
            }
        }
        card?.evaluateJavascript("window.setCollapsed($collapsed)", null)
    }

    private fun openTextCommandPanel() {
        if (!isShown) return
        if (isCollapsed) {
            setCollapsedInternal(false)
        }
        setWebCardFocusable(true)
        val card = webView ?: return
        card.post {
            card.evaluateJavascript("window.focusCommandInput()", null)
        }
    }

    /**
     * Flicker-free instantaneous hide before screen capture:
     * disables Canvas drawing via [CanvasOverlayView.isDrawingEnabled] + invalidate()
     * and hides the floating WebView card via visibility/alpha WITHOUT detaching windows.
     */
    suspend fun hideForCapture() = withContext(Dispatchers.Main.immediate) {
        if (!isShown) return@withContext
        isHiddenForCapture = true
        canvasView?.isDrawingEnabled = false
        webView?.let { card ->
            card.alpha = 0f
            card.visibility = View.INVISIBLE
            card.invalidate()
        }
        awaitNextUiPass(webView ?: canvasView)
    }

    suspend fun restoreAfterCapture() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        if (!isShown) return@withContext
        isHiddenForCapture = false
        canvasView?.isDrawingEnabled = true
        webView?.let { card ->
            card.visibility = View.VISIBLE
            card.alpha = if (isClearWayPassThrough) {
                ClearWayCoordinator.DEFAULT_DIMMED_ALPHA
            } else {
                savedAlphaBeforeClearWay
            }
            card.invalidate()
        }
    }

    override suspend fun <T> clearWay(
        target: GestureTarget,
        block: suspend () -> T
    ): T = clearWayCoordinator.clearWay(target, block)

    private fun currentControlCardScreenRect(): ScreenRect? {
        if (!isShown || isHiddenForCapture) return null
        val card = webView ?: return null
        val params = webParams ?: return null
        if (card.visibility != View.VISIBLE) return null
        val width = card.width
        val height = card.height
        if (width <= 0 || height <= 0) return null

        val loc = IntArray(2)
        card.getLocationOnScreen(loc)
        val left = if (loc[0] == 0 && loc[1] == 0) params.x.toFloat() else loc[0].toFloat()
        val top = if (loc[0] == 0 && loc[1] == 0) params.y.toFloat() else loc[1].toFloat()
        return ScreenRect(
            left = left,
            top = top,
            right = left + width.toFloat(),
            bottom = top + height.toFloat()
        )
    }

    private suspend fun applyCardPassThrough(
        passThrough: Boolean,
        alpha: Float
    ) = withContext(NonCancellable + Dispatchers.Main.immediate) {
        if (!isShown) return@withContext
        val card = webView ?: return@withContext
        val params = webParams ?: return@withContext
        val wm = activeWindowManager ?: return@withContext
        if (!card.isAttachedToWindow) return@withContext

        if (passThrough) {
            if (!isClearWayPassThrough) {
                savedFlagsBeforeClearWay = params.flags
                savedAlphaBeforeClearWay = if (isHiddenForCapture) 1.0f else card.alpha
                isClearWayPassThrough = true
            }
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            if (!isHiddenForCapture) {
                card.alpha = alpha
            }
            wm.updateViewLayout(card, params)
        } else {
            val restoreFlags = savedFlagsBeforeClearWay
                ?: (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv())
            params.flags = restoreFlags
            isClearWayPassThrough = false
            savedFlagsBeforeClearWay = null
            if (!isHiddenForCapture) {
                card.alpha = savedAlphaBeforeClearWay
            }
            wm.updateViewLayout(card, params)
        }
    }

    fun setAnnotationMode(enabled: Boolean) {
        isAnnotationMode = enabled
        val canvas = canvasView ?: return
        val params = canvasParams ?: return
        val wm = activeWindowManager ?: return
        canvas.setAnnotationMode(enabled)
        params.flags = if (enabled) {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (isShown && canvas.isAttachedToWindow) {
            wm.updateViewLayout(canvas, params)
        }
        if (isPageLoaded) {
            webView?.evaluateJavascript("window.setAnnotationMode($enabled)", null)
        }
    }

    fun setWebCardFocusable(focusable: Boolean) {
        val card = webView ?: return
        val params = webParams ?: return
        val wm = activeWindowManager ?: return
        val baseFlags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        params.flags = if (isClearWayPassThrough) {
            savedFlagsBeforeClearWay = baseFlags
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            baseFlags
        }
        if (isShown && card.isAttachedToWindow) {
            wm.updateViewLayout(card, params)
            if (focusable && !isClearWayPassThrough) {
                card.requestFocus()
            }
        }
    }

    fun onScreenConfigurationChanged(
        screenWidth: Int,
        screenHeight: Int,
        insets: ScreenInsets
    ) {
        mainHandler.post {
            if (!isShown || screenWidth <= 0 || screenHeight <= 0) return@post
            val card = webView ?: return@post
            val params = webParams ?: return@post
            val wm = activeWindowManager ?: return@post

            val prevW = if (lastScreenWidth > 0) lastScreenWidth else screenWidth
            val prevH = if (lastScreenHeight > 0) lastScreenHeight else screenHeight
            val (viewW, viewH) = currentViewSize(card, card.context, isCollapsed)

            val recomputed = CapsuleDockingLayout.recomputeOnScreenChange(
                prevX = params.x,
                prevY = params.y,
                prevWidth = prevW,
                prevHeight = prevH,
                newWidth = screenWidth,
                newHeight = screenHeight,
                viewWidth = viewW,
                viewHeight = viewH,
                insets = insets,
                isCollapsed = isCollapsed
            )
            lastScreenWidth = screenWidth
            lastScreenHeight = screenHeight
            lastInsets = insets

            if (params.x != recomputed.x || params.y != recomputed.y) {
                params.x = recomputed.x
                params.y = recomputed.y
                if (card.isAttachedToWindow) {
                    wm.updateViewLayout(card, params)
                }
            }
            canvasView?.invalidate()
        }
    }

    fun updateVoiceMode(voiceMode: VoiceMode) {
        runOnMain {
            currentVoiceMode = voiceMode
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setVoiceMode(${JSONObject.quote(voiceMode.name)})", null)
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        runOnMain {
            currentThemeMode = mode
            syncThemeWithSystemInternal()
        }
    }

    fun syncThemeWithSystem(configuration: Configuration? = null) {
        runOnMain {
            syncThemeWithSystemInternal(configuration)
        }
    }

    private fun syncThemeWithSystemInternal(explicitConfig: Configuration? = null) {
        val config = explicitConfig
            ?: webView?.context?.resources?.configuration
            ?: accessibilityContextProvider()?.resources?.configuration
        val resolvedDark = resolveIsDarkTheme(
            themeMode = currentThemeMode,
            systemNightModeActive = isSystemDarkMode(config)
        )
        currentIsDarkTheme = resolvedDark
        canvasView?.setTheme(resolvedDark)
        if (isPageLoaded) {
            webView?.evaluateJavascript("window.applyTheme($resolvedDark)", null)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun updateVoiceListening(listening: Boolean) {
        mainHandler.post {
            currentVoiceListening = listening
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setVoiceListening($listening)", null)
            }
        }
    }

    fun updateAvailablePipelines(items: List<OverlayPipelineItem>) {
        mainHandler.post {
            currentPipelines = items
            if (isPageLoaded) {
                webView?.let { pushPipelinesToJs(it) }
            }
        }
    }

    fun updateCapsuleLampState(lampState: CapsuleLampState) {
        mainHandler.post {
            currentLampState = lampState
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setLampState(${JSONObject.quote(lampState.name)})", null)
            }
        }
    }

    fun updateStateBadge(badge: String) {
        mainHandler.post {
            currentStateBadge = badge.ifBlank { "待命中" }
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setStateBadge(${JSONObject.quote(currentStateBadge)})", null)
            }
        }
    }

    fun updateRecordingStepCount(stepCount: Int) {
        mainHandler.post {
            currentRecordingStepCount = stepCount.coerceAtLeast(0)
            if (isPageLoaded) {
                webView?.evaluateJavascript(
                    "window.setRecordingState($currentIsRecording, $currentRecordingStepCount)",
                    null
                )
            }
        }
    }

    fun updateRecordingState(isRecording: Boolean, stepCount: Int) {
        mainHandler.post {
            currentIsRecording = isRecording
            currentRecordingStepCount = stepCount.coerceAtLeast(0)
            if (isPageLoaded) {
                webView?.evaluateJavascript(
                    "window.setRecordingState($currentIsRecording, $currentRecordingStepCount)",
                    null
                )
            }
        }
    }

    fun showBoxes(boxes: List<NormalizedBox>) {
        mainHandler.post { canvasView?.setBoxes(boxes) }
    }

    fun showTapRipple(point: NormalizedPoint) {
        mainHandler.post { canvasView?.showTapRipple(point) }
    }

    fun showSwipeArrow(start: NormalizedPoint, end: NormalizedPoint) {
        mainHandler.post { canvasView?.showSwipeArrow(start, end) }
    }

    fun showAnnotationHighlight(box: NormalizedBox, label: String = box.label) {
        mainHandler.post {
            val resolvedLabel = label.trim().ifEmpty { box.label.trim() }.ifEmpty { "目标位置" }
            currentAnnotationHighlightLabel = resolvedLabel
            canvasView?.showAnnotationHighlight(box, resolvedLabel)
            if (isPageLoaded) {
                webView?.evaluateJavascript(
                    "window.setAnnotationHighlight(true, ${JSONObject.quote(resolvedLabel)})",
                    null
                )
            }
        }
    }

    fun clearAnnotationHighlight() {
        mainHandler.post { clearAnnotationHighlightInternal() }
    }

    private fun clearAnnotationHighlightInternal() {
        currentAnnotationHighlightLabel = null
        canvasView?.clearAnnotationHighlight()
        if (isPageLoaded) {
            webView?.evaluateJavascript("window.setAnnotationHighlight(false, \"\")", null)
        }
    }

    fun appendUserMessage(text: String) {
        appendChatMessageInternal(role = "user", text = text)
    }

    fun appendAssistantReply(text: String, hasAnnotation: Boolean? = null) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        mainHandler.post {
            val annotated = hasAnnotation ?: (currentAnnotationHighlightLabel != null)
            appendChatMessageLocked(
                role = "assistant",
                text = clean,
                badge = if (annotated) "已标出目标" else ""
            )
        }
    }

    fun appendStepFeedback(text: String) {
        appendChatMessageInternal(role = "step", text = text)
    }

    fun clearChatHistory() {
        mainHandler.post { clearChatHistoryInternal() }
    }

    private fun appendChatMessageInternal(role: String, text: String, badge: String = "") {
        val clean = text.trim()
        if (clean.isEmpty()) return
        mainHandler.post {
            appendChatMessageLocked(role = role, text = clean, badge = badge)
        }
    }

    private fun appendChatMessageLocked(role: String, text: String, badge: String = "") {
        if (currentChatMessages.size >= MAX_CHAT_HISTORY_MESSAGES) {
            currentChatMessages.removeFirst()
        }
        val msg = OverlayChatMessage(
            id = nextChatMessageId++,
            role = role,
            text = text,
            badge = badge
        )
        currentChatMessages.addLast(msg)
        if (isPageLoaded) {
            webView?.let { pushChatMessagesToJs(it) }
        }
    }

    private fun clearChatHistoryInternal() {
        currentChatMessages.clear()
        if (isPageLoaded) {
            webView?.evaluateJavascript("window.clearChatHistory()", null)
        }
    }

    fun clearVisualEffects() {
        mainHandler.post {
            canvasView?.setBoxes(emptyList())
            canvasView?.clearTransientEffects()
            clearAnnotationHighlightInternal()
        }
    }

    fun updateIntentBanner(text: String, isError: Boolean = false) {
        mainHandler.post {
            currentIntentText = text.ifBlank { "待命中" }
            canvasView?.setIntentBanner(text, isError)
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setIntent(${JSONObject.quote(text)})", null)
            }
        }
    }

    fun updateStatus(text: String) {
        mainHandler.post {
            currentStatusText = text
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setStatus(${JSONObject.quote(text)})", null)
            }
        }
    }

    fun updateError(message: String?) {
        mainHandler.post {
            currentErrorMessage = message
            if (!message.isNullOrBlank()) {
                if (isCollapsed) {
                    setCollapsedInternal(false)
                }
            }
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setError(${JSONObject.quote(message.orEmpty())})", null)
            }
        }
    }

    fun updateKillSwitchHint(hint: String) {
        mainHandler.post {
            currentKillSwitchHint = hint
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setKillSwitchHint(${JSONObject.quote(hint)})", null)
            }
        }
    }

    fun updateTranscript(text: String) {
        mainHandler.post {
            currentTranscriptText = text
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setTranscript(${JSONObject.quote(text)})", null)
            }
        }
    }

    fun showManualPinPrompt(reason: String?) {
        mainHandler.post {
            currentManualPinReason = reason
            if (!reason.isNullOrBlank() && isCollapsed) {
                setCollapsedInternal(false)
            }
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setManualPinPrompt(${JSONObject.quote(reason.orEmpty())})", null)
            }
        }
    }

    fun showPendingPatch(summary: String?) {
        mainHandler.post {
            currentPendingPatchSummary = summary
            if (!summary.isNullOrBlank() && isCollapsed) {
                setCollapsedInternal(false)
            }
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setPatchPrompt(${JSONObject.quote(summary.orEmpty())})", null)
            }
        }
    }

    fun updateSnapshotList(pipelineId: String?, snapshotIds: List<String>) {
        mainHandler.post {
            currentSnapshotPipelineId = pipelineId
            currentSnapshots = snapshotIds
            if (isPageLoaded) {
                webView?.let { pushSnapshotsToJs(it) }
            }
        }
    }

    fun showTakeOverPrompt(reason: String?) {
        mainHandler.post {
            currentTakeOverReason = reason
            if (!reason.isNullOrBlank() && isCollapsed) {
                setCollapsedInternal(false)
            }
            if (isPageLoaded) {
                webView?.evaluateJavascript("window.setTakeOverPrompt(${JSONObject.quote(reason.orEmpty())})", null)
            }
        }
    }

    private fun pushChatMessagesToJs(card: WebView) {
        val arr = JSONArray()
        for (msg in currentChatMessages) {
            arr.put(
                JSONObject().apply {
                    put("id", msg.id)
                    put("role", msg.role)
                    put("text", msg.text)
                    put("badge", msg.badge)
                }
            )
        }
        card.evaluateJavascript("window.setChatMessages($arr)", null)
    }

    private fun pushPipelinesToJs(card: WebView) {
        val arr = JSONArray()
        for (item in currentPipelines) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("displayName", item.displayName)
                    put("sceneLabel", item.sceneLabel)
                    put("isRunning", item.isRunning)
                }
            )
        }
        card.evaluateJavascript("window.setPipelines($arr)", null)
    }

    private fun pushSnapshotsToJs(card: WebView) {
        val payload = JSONObject().apply {
            put("pipelineId", currentSnapshotPipelineId.orEmpty())
            put("snapshots", JSONArray(currentSnapshots))
        }
        card.evaluateJavascript("window.setSnapshots($payload)", null)
    }

    private fun queryScreenBoundsAndInsets(context: Context): Pair<Pair<Int, Int>, ScreenInsets> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val bounds = metrics.bounds
            val rawInsets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val insets = ScreenInsets(
                top = rawInsets.top.coerceAtLeast(0),
                bottom = rawInsets.bottom.coerceAtLeast(0),
                left = rawInsets.left.coerceAtLeast(0),
                right = rawInsets.right.coerceAtLeast(0)
            )
            return (bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)) to insets
        }
        val displayMetrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(displayMetrics)
        val statusBarResId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarHeight = if (statusBarResId > 0) {
            context.resources.getDimensionPixelSize(statusBarResId).coerceAtLeast(0)
        } else {
            0
        }
        return (displayMetrics.widthPixels.coerceAtLeast(1) to displayMetrics.heightPixels.coerceAtLeast(1)) to
            ScreenInsets(top = statusBarHeight)
    }

    private fun estimateViewSize(context: Context, collapsed: Boolean): Pair<Int, Int> {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        return if (collapsed) {
            (172f * density).roundToInt() to (44f * density).roundToInt()
        } else {
            (292f * density).roundToInt() to (420f * density).roundToInt()
        }
    }

    private fun currentViewSize(card: WebView, context: Context, collapsed: Boolean): Pair<Int, Int> {
        if (card.width > 0 && card.height > 0) {
            return card.width to card.height
        }
        return estimateViewSize(context, collapsed)
    }

    fun destroy() {
        if (!isShown) return
        val wm = activeWindowManager
        val canvas = canvasView
        val card = webView

        if (wm != null && canvas != null && canvas.isAttachedToWindow) {
            try {
                wm.removeView(canvas)
            } catch (e: IllegalArgumentException) {
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "Canvas overlay already detached by WindowManager: ${e.message}")
                }
            }
        }
        if (wm != null && card != null && card.isAttachedToWindow) {
            try {
                wm.removeView(card)
            } catch (e: IllegalArgumentException) {
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "WebView overlay already detached by WindowManager: ${e.message}")
                }
            }
        }
        card?.destroy()
        canvasView = null
        canvasParams = null
        webView = null
        webParams = null
        activeWindowManager = null
        isShown = false
        isAnnotationMode = false
        isHiddenForCapture = false
        isClearWayPassThrough = false
        savedFlagsBeforeClearWay = null
        isDragging = false
        isPageLoaded = false
    }

    private suspend fun awaitNextUiPass(view: View?) {
        if (view == null) return
        suspendCancellableCoroutine { cont ->
            view.post {
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    private companion object {
        const val TAG = "OverlayController"
        const val MAX_CHAT_HISTORY_MESSAGES = 60
    }
}
