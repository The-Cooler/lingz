package com.gameagent.assistant.service.accessibility

/**
 * Resolves multi-window accessibility snapshots by:
 * 1. Filtering out our own floating overlay windows (`selfPackageName`) and system bars / IME / split dividers.
 * 2. Retaining active application windows and higher-layer popups / system dialogs.
 * 3. Deduplicating by `windowId` and sorting descending by window `layer` so high-layer dialogs
 *    always take precedence and are never dropped.
 */
object AccessibilityRootResolver {

    const val DEFAULT_SELF_PACKAGE = "com.gameagent.assistant"
    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    private val SYSTEM_DECORATION_TITLES = listOf(
        "statusbar",
        "navigationbar",
        "status_bar",
        "navigation_bar",
        "notificationshade",
        "screendecor",
        "状态栏",
        "导航栏"
    )

    fun resolve(
        windows: List<A11yWindowRaw>,
        selfPackageName: String = DEFAULT_SELF_PACKAGE
    ): List<A11yWindowRaw> {
        if (windows.isEmpty()) return emptyList()

        val retainedById = LinkedHashMap<Int, A11yWindowRaw>()
        for (window in windows) {
            val root = window.root ?: continue
            val pkg = window.packageName.ifBlank { root.packageName }

            if (selfPackageName.isNotBlank() && pkg == selfPackageName) {
                continue
            }
            if (isExcludedWindowType(window, pkg)) {
                continue
            }

            val existing = retainedById[window.windowId]
            if (existing == null || windowPriorityComparator.compare(window, existing) < 0) {
                retainedById[window.windowId] = window
            }
        }

        return retainedById.values.sortedWith(windowPriorityComparator)
    }

    private fun isExcludedWindowType(window: A11yWindowRaw, effectivePackage: String): Boolean {
        return when (window.type) {
            A11yWindowType.ACCESSIBILITY_OVERLAY,
            A11yWindowType.INPUT_METHOD,
            A11yWindowType.SPLIT_SCREEN_DIVIDER -> true
            A11yWindowType.SYSTEM -> isSystemBarDecoration(window, effectivePackage)
            A11yWindowType.APPLICATION,
            A11yWindowType.UNKNOWN -> false
        }
    }

    private fun isSystemBarDecoration(window: A11yWindowRaw, effectivePackage: String): Boolean {
        val lowerTitle = window.title.lowercase()
        if (SYSTEM_DECORATION_TITLES.any { lowerTitle.contains(it) }) {
            return true
        }
        if (effectivePackage == SYSTEM_UI_PACKAGE && !window.isFocused && !window.isActive) {
            return true
        }
        return false
    }

    private val windowPriorityComparator = Comparator<A11yWindowRaw> { a, b ->
        val layerCmp = b.layer.compareTo(a.layer)
        if (layerCmp != 0) return@Comparator layerCmp

        val focusedCmp = b.isFocused.compareTo(a.isFocused)
        if (focusedCmp != 0) return@Comparator focusedCmp

        b.isActive.compareTo(a.isActive)
    }
}
