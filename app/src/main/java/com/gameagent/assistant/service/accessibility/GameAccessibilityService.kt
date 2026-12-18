package com.gameagent.assistant.service.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.gameagent.assistant.BuildConfig
import com.gameagent.assistant.core.config.AppConfigStore
import com.gameagent.assistant.core.config.HumanizedTouchProfile
import com.gameagent.assistant.core.config.KillSwitchTriggerMode
import com.gameagent.assistant.overlay.OverlayClearWayHost

class GameAccessibilityService : AccessibilityService() {

    lateinit var gestureExecutor: HumanizedGestureExecutor
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val longPressTimeoutRunnable = object : Runnable {
        override fun run() {
            if (!killSwitchDetector.checkLongPressTimeout()) {
                val remainingMs = killSwitchDetector.remainingLongPressMs()
                if (remainingMs != null) {
                    mainHandler.postDelayed(this, remainingMs)
                }
            }
        }
    }

    private val killSwitchDetector = VolumeKeyKillSwitchDetector(
        initialMode = configuredKillSwitchMode,
        onKillSwitchTriggered = { mode ->
            dispatchKillSwitch(mode)
        }
    )

    private lateinit var a11yReadGate: A11yReadGate

    @Volatile
    var currentPackageName: String = ""
        private set

    @Volatile
    var currentActivityName: String = ""
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        a11yReadGate = A11yReadGate(
            selfPackageName = packageName,
            isMainThread = { Looper.myLooper() == Looper.getMainLooper() }
        )
        gestureExecutor = HumanizedGestureExecutor(this).apply {
            clearWayHost = registeredClearWayHost
            onTapVisual = registeredTapVisual
            onSwipeVisual = registeredSwipeVisual
        }

        val persistedConfig = try {
            AppConfigStore(this).load()
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "Failed to read persisted config, keeping active defaults: ${e.message}")
            }
            null
        }
        val persistedMode = persistedConfig?.killSwitchTriggerMode ?: configuredKillSwitchMode
        val persistedProfile = persistedConfig?.humanizedTouchProfile ?: configuredTouchProfile
        configuredKillSwitchMode = persistedMode
        configuredTouchProfile = persistedProfile
        killSwitchDetector.setTriggerMode(persistedMode)
        gestureExecutor.updateTouchProfile(persistedProfile)

        instance = this
        isRunning = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == packageName) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val prevPkg = currentPackageName
                currentPackageName = pkg
                val cls = event.className?.toString()?.trim().orEmpty()
                if (cls.isNotEmpty() &&
                    !cls.startsWith("android.widget.") &&
                    !cls.startsWith("android.view.")
                ) {
                    currentActivityName = cls
                }
                if (prevPkg.isNotBlank() && prevPkg != pkg) {
                    foregroundPackageListener?.invoke(pkg)
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (currentPackageName.isBlank()) {
                    currentPackageName = pkg
                }
            }
        }
    }

    fun performBackAction(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    suspend fun captureA11ySnapshot(
        screenWidth: Int,
        screenHeight: Int,
        timeoutMs: Long = A11yReadGate.DEFAULT_TIMEOUT_MS
    ): A11ySnapshot {
        if (!::a11yReadGate.isInitialized) {
            return A11ySnapshot.degraded(
                reason = "A11yReadGate 尚未初始化，降级为纯视觉模式",
                packageName = currentPackageName,
                activityName = currentActivityName
            )
        }
        return a11yReadGate.readSnapshot(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            foregroundPackageName = currentPackageName,
            foregroundActivityName = currentActivityName,
            timeoutMs = timeoutMs,
            windowsProvider = { snapshotRawWindows() }
        )
    }

    private fun snapshotRawWindows(): List<A11yWindowRaw> {
        val nodesToRecycle = mutableListOf<AccessibilityNodeInfo>()
        val windowsToRecycle = mutableListOf<AccessibilityWindowInfo>()
        try {
            val activeWindows = windows.orEmpty()
            if (activeWindows.isNotEmpty()) {
                return activeWindows.map { win ->
                    windowsToRecycle += win
                    val rootNode = win.root
                    val rootRaw = rootNode?.let { snapshotNodeToRaw(it, nodesToRecycle) }
                    A11yWindowRaw(
                        windowId = win.id,
                        type = mapWindowType(win.type),
                        layer = win.layer,
                        packageName = rootRaw?.packageName.orEmpty(),
                        title = win.title?.toString().orEmpty(),
                        isActive = win.isActive,
                        isFocused = win.isFocused,
                        root = rootRaw
                    )
                }
            }

            val fallbackRoot = rootInActiveWindow ?: return emptyList()
            val rootRaw = snapshotNodeToRaw(fallbackRoot, nodesToRecycle)
            return listOf(
                A11yWindowRaw(
                    windowId = fallbackRoot.windowId,
                    type = A11yWindowType.APPLICATION,
                    layer = 0,
                    packageName = rootRaw.packageName,
                    isActive = true,
                    isFocused = true,
                    root = rootRaw
                )
            )
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                nodesToRecycle.forEach { node ->
                    try {
                        node.recycle()
                    } catch (_: IllegalStateException) {
                        // Already recycled by framework.
                    }
                }
                @Suppress("DEPRECATION")
                windowsToRecycle.forEach { win ->
                    try {
                        win.recycle()
                    } catch (_: IllegalStateException) {
                        // Already recycled by framework.
                    }
                }
            }
        }
    }

    private fun snapshotNodeToRaw(
        root: AccessibilityNodeInfo,
        nodesToRecycle: MutableList<AccessibilityNodeInfo>
    ): A11yNodeRaw {
        val visited = HashSet<AccessibilityNodeInfo>()
        val rect = Rect()

        fun buildNode(node: AccessibilityNodeInfo, depth: Int): A11yNodeRaw {
            nodesToRecycle += node
            node.getBoundsInScreen(rect)
            val childList = mutableListOf<A11yNodeRaw>()
            val raw = A11yNodeRaw(
                text = node.text?.toString().orEmpty(),
                contentDesc = node.contentDescription?.toString().orEmpty(),
                className = node.className?.toString().orEmpty(),
                viewId = node.viewIdResourceName.orEmpty(),
                packageName = node.packageName?.toString().orEmpty(),
                clickable = node.isClickable,
                checkable = node.isCheckable,
                checked = node.isChecked,
                scrollable = node.isScrollable,
                editable = node.isEditable,
                enabled = node.isEnabled,
                visibleToUser = node.isVisibleToUser,
                boundsInScreen = A11yBoundsRaw(rect.left, rect.top, rect.right, rect.bottom),
                identityKey = "${node.windowId}:${node.hashCode()}",
                children = childList
            )

            if (depth < AccessibilityTreeBuilder.MAX_DEPTH && visited.add(node)) {
                val count = node.childCount
                for (i in 0 until count) {
                    val child = node.getChild(i) ?: continue
                    if (visited.contains(child)) {
                        nodesToRecycle += child
                        continue
                    }
                    childList += buildNode(child, depth + 1)
                }
            }
            return raw
        }

        return buildNode(root, 0)
    }

    private fun mapWindowType(type: Int): A11yWindowType {
        return when (type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> A11yWindowType.APPLICATION
            AccessibilityWindowInfo.TYPE_SYSTEM -> A11yWindowType.SYSTEM
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> A11yWindowType.ACCESSIBILITY_OVERLAY
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> A11yWindowType.INPUT_METHOD
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> A11yWindowType.SPLIT_SCREEN_DIVIDER
            else -> A11yWindowType.UNKNOWN
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(event)
        }

        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> HardwareKeyAction.DOWN
            KeyEvent.ACTION_UP -> HardwareKeyAction.UP
            else -> return super.onKeyEvent(event)
        }

        val consumed = killSwitchDetector.onKeyEvent(
            keyCode = event.keyCode,
            action = action,
            repeatCount = event.repeatCount
        )

        if (killSwitchDetector.triggerMode == KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS) {
            if (action == HardwareKeyAction.DOWN && event.repeatCount == 0 && !consumed) {
                mainHandler.removeCallbacks(longPressTimeoutRunnable)
                val delayMs = killSwitchDetector.remainingLongPressMs()
                    ?: killSwitchDetector.longPressThresholdMs
                mainHandler.postDelayed(longPressTimeoutRunnable, delayMs)
            } else if (action == HardwareKeyAction.UP || consumed) {
                mainHandler.removeCallbacks(longPressTimeoutRunnable)
            }
        } else {
            mainHandler.removeCallbacks(longPressTimeoutRunnable)
        }

        return if (consumed) true else super.onKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        screenConfigurationListener?.invoke(newConfig)
    }

    override fun onInterrupt() {
        mainHandler.removeCallbacks(longPressTimeoutRunnable)
        killSwitchDetector.resetState()
        if (::gestureExecutor.isInitialized) {
            gestureExecutor.cancelPendingGestures()
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        mainHandler.removeCallbacks(longPressTimeoutRunnable)
        killSwitchDetector.resetState()
        isRunning = false
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(longPressTimeoutRunnable)
        killSwitchDetector.resetState()
        if (::a11yReadGate.isInitialized) {
            a11yReadGate.shutdown()
        }
        isRunning = false
        instance = null
        super.onDestroy()
    }

    private fun dispatchKillSwitch(mode: KillSwitchTriggerMode) {
        if (::gestureExecutor.isInitialized) {
            gestureExecutor.cancelPendingGestures()
        }
        killSwitchHandler?.invoke(mode)
    }

    private fun applyKillSwitchMode(mode: KillSwitchTriggerMode) {
        mainHandler.removeCallbacks(longPressTimeoutRunnable)
        killSwitchDetector.setTriggerMode(mode)
    }

    private fun applyTouchProfile(profile: HumanizedTouchProfile) {
        if (::gestureExecutor.isInitialized) {
            gestureExecutor.updateTouchProfile(profile)
        }
    }

    private fun applyOverlayBindings() {
        if (::gestureExecutor.isInitialized) {
            gestureExecutor.clearWayHost = registeredClearWayHost
            gestureExecutor.onTapVisual = registeredTapVisual
            gestureExecutor.onSwipeVisual = registeredSwipeVisual
        }
    }

    companion object {
        private const val TAG = "GameAccessibilityService"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var instance: GameAccessibilityService? = null
            private set

        @Volatile
        private var configuredKillSwitchMode: KillSwitchTriggerMode =
            KillSwitchTriggerMode.VOLUME_DOWN_LONG_PRESS

        @Volatile
        private var configuredTouchProfile: HumanizedTouchProfile =
            HumanizedTouchProfile.STANDARD

        @Volatile
        private var killSwitchHandler: ((KillSwitchTriggerMode) -> Unit)? = null

        @Volatile
        private var registeredClearWayHost: OverlayClearWayHost? = null

        @Volatile
        private var registeredTapVisual: ((NormalizedPoint) -> Unit)? = null

        @Volatile
        private var registeredSwipeVisual: ((NormalizedPoint, NormalizedPoint) -> Unit)? = null

        @Volatile
        private var screenConfigurationListener: ((Configuration) -> Unit)? = null

        @Volatile
        private var foregroundPackageListener: ((String) -> Unit)? = null

        fun updateKillSwitchTriggerMode(mode: KillSwitchTriggerMode) {
            configuredKillSwitchMode = mode
            instance?.applyKillSwitchMode(mode)
        }

        fun updateHumanizedTouchProfile(profile: HumanizedTouchProfile) {
            configuredTouchProfile = profile
            instance?.applyTouchProfile(profile)
        }

        fun registerKillSwitchHandler(handler: ((KillSwitchTriggerMode) -> Unit)?) {
            killSwitchHandler = handler
        }

        fun registerScreenConfigurationListener(listener: ((Configuration) -> Unit)?) {
            screenConfigurationListener = listener
        }

        fun registerForegroundPackageListener(listener: ((String) -> Unit)?) {
            foregroundPackageListener = listener
        }

        fun registerOverlayHost(
            clearWayHost: OverlayClearWayHost?,
            onTapVisual: ((NormalizedPoint) -> Unit)? = null,
            onSwipeVisual: ((NormalizedPoint, NormalizedPoint) -> Unit)? = null
        ) {
            registeredClearWayHost = clearWayHost
            registeredTapVisual = onTapVisual
            registeredSwipeVisual = onSwipeVisual
            instance?.applyOverlayBindings()
        }

        fun isServiceEnabled(context: Context): Boolean {
            if (isRunning) return true

            val component = ComponentName(context, GameAccessibilityService::class.java)
            val fullId = "${component.packageName}/${component.className}"
            val shortId = component.flattenToShortString()

            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val enabledByManager = am
                ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { info ->
                    info.id == fullId || info.id == shortId
                } == true
            if (enabledByManager) return true

            val enabledSetting = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()

            return enabledSetting.split(':').any { entry ->
                entry.equals(fullId, ignoreCase = true) ||
                    entry.equals(shortId, ignoreCase = true)
            }
        }

        fun openAccessibilitySettings(context: Context) {
            val component = ComponentName(context, GameAccessibilityService::class.java)
            val deepLinkIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val args = Bundle().apply {
                    putString(":settings:fragment_args_key", component.flattenToString())
                }
                putExtra(":settings:fragment_args_key", component.flattenToString())
                putExtra(":settings:show_fragment_args", args)
            }
            try {
                context.startActivity(deepLinkIntent)
            } catch (_: ActivityNotFoundException) {
                val fallback = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
            }
        }
    }
}
