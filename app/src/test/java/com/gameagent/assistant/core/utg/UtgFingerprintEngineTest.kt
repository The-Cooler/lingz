package com.gameagent.assistant.core.utg

import com.gameagent.assistant.service.accessibility.A11yBoundsRaw
import com.gameagent.assistant.service.accessibility.A11yNodeRaw
import com.gameagent.assistant.service.accessibility.A11ySnapshot
import com.gameagent.assistant.service.accessibility.A11yWindowRaw
import com.gameagent.assistant.service.accessibility.A11yWindowType
import com.gameagent.assistant.service.accessibility.AccessibilityTreeBuilder
import com.gameagent.assistant.service.accessibility.CompactUiElement
import com.gameagent.assistant.service.accessibility.PerceptionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UtgFingerprintEngineTest {

    @Test
    fun `a11y dual-level hash strips time date percent countdown and dynamic numbers while catching state changes`() {
        val baseSnapshot = A11ySnapshot(
            packageName = "com.example.shop",
            activityName = "com.example.shop.ui.HomeActivity",
            perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
            elements = listOf(
                CompactUiElement(
                    index = 0,
                    text = "12:34",
                    viewId = "tv_clock",
                    bounds = listOf(10, 10, 100, 50),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 1,
                    text = "2026-12-22 12:34:56",
                    viewId = "tv_date",
                    bounds = listOf(10, 60, 300, 100),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 2,
                    text = "下载进度 85%",
                    viewId = "tv_progress",
                    bounds = listOf(10, 110, 300, 150),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 3,
                    text = "剩余 45秒",
                    viewId = "tv_countdown",
                    bounds = listOf(10, 160, 300, 200),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 4,
                    text = "金币 1234",
                    viewId = "tv_coins",
                    bounds = listOf(10, 210, 300, 250),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 5,
                    text = "自动签到",
                    clickable = true,
                    viewId = "cb_auto_checkin",
                    bounds = listOf(10, 260, 400, 320),
                    className = "android.widget.CheckBox",
                    checkable = true,
                    checked = false
                )
            )
        )

        val noisySnapshot = A11ySnapshot(
            packageName = "com.example.shop",
            activityName = "com.example.shop.ui.HomeActivity",
            perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
            elements = listOf(
                CompactUiElement(
                    index = 0,
                    text = "12:35",
                    viewId = "tv_clock",
                    bounds = listOf(10, 10, 100, 50),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 1,
                    text = "12月23日 09:00:01",
                    viewId = "tv_date",
                    bounds = listOf(10, 60, 300, 100),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 2,
                    text = "下载进度 92.5%",
                    viewId = "tv_progress",
                    bounds = listOf(10, 110, 300, 150),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 3,
                    text = "剩余 00:10",
                    viewId = "tv_countdown",
                    bounds = listOf(10, 160, 300, 200),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 4,
                    text = "金币 99999",
                    viewId = "tv_coins",
                    bounds = listOf(10, 210, 300, 250),
                    className = "android.widget.TextView"
                ),
                CompactUiElement(
                    index = 5,
                    text = "自动签到",
                    clickable = true,
                    viewId = "cb_auto_checkin",
                    bounds = listOf(10, 260, 400, 320),
                    className = "android.widget.CheckBox",
                    checkable = true,
                    checked = false
                )
            )
        )

        val fpBase = UtgFingerprintEngine.fromA11ySnapshot(baseSnapshot)
        val fpNoisy = UtgFingerprintEngine.fromA11ySnapshot(noisySnapshot)

        assertEquals(UtgRenderMode.A11Y_TREE, fpBase.renderMode)
        assertEquals("Denoising must keep structureId identical", fpBase.structureId, fpNoisy.structureId)
        assertEquals("Denoising must keep stateId identical", fpBase.stateId, fpNoisy.stateId)
        assertTrue(UtgFingerprintEngine.isSameStateNoChange(fpBase, fpNoisy))

        // Changing checked state keeps structureId same but must change stateId
        val checkedSnapshot = baseSnapshot.copy(
            elements = baseSnapshot.elements.dropLast(1) + baseSnapshot.elements.last().copy(checked = true)
        )
        val fpChecked = UtgFingerprintEngine.fromA11ySnapshot(checkedSnapshot)
        assertEquals(fpBase.structureId, fpChecked.structureId)
        assertNotEquals("Checked state toggle must change stateId", fpBase.stateId, fpChecked.stateId)
        assertFalse(UtgFingerprintEngine.isSameStateNoChange(fpBase, fpChecked))

        // Adding a popup element must change both structureId and stateId
        val popupSnapshot = baseSnapshot.copy(
            elements = baseSnapshot.elements + CompactUiElement(
                index = 6,
                text = "确认领取",
                clickable = true,
                viewId = "btn_popup_confirm",
                bounds = listOf(200, 400, 800, 500),
                className = "android.widget.Button"
            )
        )
        val fpPopup = UtgFingerprintEngine.fromA11ySnapshot(popupSnapshot)
        assertNotEquals(fpBase.structureId, fpPopup.structureId)
        assertNotEquals(fpBase.stateId, fpPopup.stateId)
    }

    @Test
    fun `single SurfaceView or UnityPlayer routes automatically to GAME_CANVAS`() {
        val unityDirect = A11ySnapshot(
            packageName = "com.game.rpg",
            activityName = "com.unity3d.player.UnityPlayerActivity",
            perceptionMode = PerceptionMode.HYBRID_A11Y_AND_VISION,
            elements = listOf(
                CompactUiElement(
                    index = 0,
                    clickable = true,
                    bounds = listOf(0, 0, 1000, 1000),
                    className = "com.unity3d.player.UnityPlayer"
                )
            )
        )
        assertEquals(UtgRenderMode.GAME_CANVAS, UtgFingerprintEngine.resolveRenderMode(unityDirect))

        val surfaceSnapshot = AccessibilityTreeBuilder.build(
            windows = listOf(
                A11yWindowRaw(
                    windowId = 1,
                    type = A11yWindowType.APPLICATION,
                    layer = 10,
                    packageName = "com.game.cocos",
                    root = A11yNodeRaw(
                        className = "android.opengl.GLSurfaceView",
                        clickable = true,
                        boundsInScreen = A11yBoundsRaw(0, 0, 1080, 2400)
                    )
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(UtgRenderMode.GAME_CANVAS, UtgFingerprintEngine.resolveRenderMode(surfaceSnapshot))

        // Real app tree built by AccessibilityTreeBuilder preserves className/checked and routes to A11Y_TREE
        val regularSnapshot = AccessibilityTreeBuilder.build(
            windows = listOf(
                A11yWindowRaw(
                    windowId = 1,
                    type = A11yWindowType.APPLICATION,
                    layer = 10,
                    packageName = "com.example.mail",
                    root = A11yNodeRaw(
                        text = "一键领取",
                        className = "android.widget.Button",
                        viewId = "com.example.mail:id/btn_claim",
                        clickable = true,
                        checkable = true,
                        checked = true,
                        boundsInScreen = A11yBoundsRaw(100, 200, 500, 320)
                    )
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(UtgRenderMode.A11Y_TREE, UtgFingerprintEngine.resolveRenderMode(regularSnapshot))
        assertEquals("android.widget.Button", regularSnapshot.elements.first().className)
        assertTrue(regularSnapshot.elements.first().checked)
    }

    @Test
    fun `game canvas 64-bit dHash crops status and gesture bars and clusters minor perturbations`() {
        val w = 360
        val h = 640
        val base = createRichGradientBuffer(w, h, topBarColor = 0xFF000000.toInt(), bottomBarColor = 0xFF000000.toInt())
        val changedBars = createRichGradientBuffer(w, h, topBarColor = 0xFFFFFFFF.toInt(), bottomBarColor = 0xFF88CCFF.toInt())

        val fpBase = UtgFingerprintEngine.fromPixelBuffer(base, "com.game.test", "GameActivity")
        val fpBars = UtgFingerprintEngine.fromPixelBuffer(changedBars, "com.game.test", "GameActivity")

        assertEquals(UtgRenderMode.GAME_CANVAS, fpBase.renderMode)
        assertEquals("Top 10% and bottom 5% bar changes must not alter dHash", 0, GameCanvasDHash.hammingDistance(fpBase.dhashBits, fpBars.dhashBits))
        assertEquals(fpBase.gridDhashHex, fpBars.gridDhashHex)

        // Slight global perturbation (minor brightness shift / anti-aliasing jitter)
        val perturbedPixels = base.argbPixels.copyOf()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                val px = perturbedPixels[idx]
                val r = (((px ushr 16) and 0xFF) + if ((x + y) % 5 == 0) 6 else 0).coerceIn(0, 255)
                val g = (((px ushr 8) and 0xFF) + if ((x + y) % 7 == 0) 5 else 0).coerceIn(0, 255)
                val b = ((px and 0xFF) + 3).coerceIn(0, 255)
                perturbedPixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val fpPerturbed = UtgFingerprintEngine.fromPixelBuffer(PixelBuffer(w, h, perturbedPixels), "com.game.test", "GameActivity")
        val dist = GameCanvasDHash.hammingDistance(fpBase.dhashBits, fpPerturbed.dhashBits)
        assertTrue("Minor perturbation hamming distance must be <= 8, was $dist", dist <= 8)

        val baseNode = UtgNode(
            nodeId = "n_base",
            structureId = fpBase.structureId,
            stateId = fpBase.stateId,
            renderMode = UtgRenderMode.GAME_CANVAS,
            dhashHex = fpBase.dhashHex,
            gridDhashHex = fpBase.gridDhashHex
        )
        assertTrue(UtgFingerprintEngine.matchesExpectedNode(fpPerturbed, baseNode))
    }

    @Test
    fun `game canvas 3x3 grid dHash distinguishes activity popup panel on same main background`() {
        val w = 360
        val h = 640
        val mainScreen = createRichGradientBuffer(w, h)
        val popupA = overlayCenterPanel(mainScreen, w, h, stripeMode = 1)
        val popupB = overlayCenterPanel(mainScreen, w, h, stripeMode = 2)

        val fpMain = UtgFingerprintEngine.fromPixelBuffer(mainScreen, "com.game.test", "Main")
        val fpPopupA = UtgFingerprintEngine.fromPixelBuffer(popupA, "com.game.test", "Main")
        val fpPopupB = UtgFingerprintEngine.fromPixelBuffer(popupB, "com.game.test", "Main")

        assertTrue(
            "3x3 grid dHash must distinguish popup A from main screen",
            GameCanvasDHash.hasSignificantGridChange(fpMain.gridDhashBits, fpPopupA.gridDhashBits)
        )
        assertTrue(
            "3x3 grid dHash must distinguish popup B from popup A",
            GameCanvasDHash.hasSignificantGridChange(fpPopupA.gridDhashBits, fpPopupB.gridDhashBits)
        )

        val mainNode = UtgNode(
            nodeId = "n_main",
            structureId = fpMain.structureId,
            stateId = fpMain.stateId,
            renderMode = UtgRenderMode.GAME_CANVAS,
            dhashHex = fpMain.dhashHex,
            gridDhashHex = fpMain.gridDhashHex
        )
        assertFalse(
            "Popup overlay must NOT match main screen node when 3x3 grid changed",
            UtgFingerprintEngine.matchesExpectedNode(fpPopupA, mainNode)
        )

        // Local 8%x8% patch dHash distinguishes icon patches
        val patchMain = GameCanvasDHash.patchDhash(mainScreen, 0.5f, 0.5f, 0.08f)
        val patchPopupA = GameCanvasDHash.patchDhash(popupA, 0.5f, 0.5f, 0.08f)
        assertEquals(16, patchMain.length)
        assertNotEquals(patchMain, patchPopupA)
    }

    private fun createRichGradientBuffer(
        w: Int,
        h: Int,
        topBarColor: Int = 0xFF101010.toInt(),
        bottomBarColor: Int = 0xFF101010.toInt()
    ): PixelBuffer {
        val pixels = IntArray(w * h)
        val topRows = (h * 0.10f).toInt()
        val bottomStart = h - (h * 0.05f).toInt()
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] = when {
                    y < topRows -> topBarColor
                    y >= bottomStart -> bottomBarColor
                    else -> {
                        val r = ((x * 255) / w) and 0xFF
                        val g = ((y * 255) / h) and 0xFF
                        val b = (((x xor y) * 3) % 255) and 0xFF
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
        }
        return PixelBuffer(w, h, pixels)
    }

    private fun overlayCenterPanel(
        base: PixelBuffer,
        w: Int,
        h: Int,
        stripeMode: Int
    ): PixelBuffer {
        val pixels = base.argbPixels.copyOf()
        val x1 = (w * 0.34f).toInt()
        val x2 = (w * 0.66f).toInt()
        val y1 = (h * 0.34f).toInt()
        val y2 = (h * 0.66f).toInt()
        for (y in y1 until y2) {
            for (x in x1 until x2) {
                val c = if (stripeMode == 1) {
                    if ((x - x1) < (x2 - x1) / 2) 0xFFF5F5F5.toInt() else 0xFF151515.toInt()
                } else {
                    if ((y - y1) < (y2 - y1) / 2) 0xFF151515.toInt() else 0xFFF5F5F5.toInt()
                }
                pixels[y * w + x] = c
            }
        }
        return PixelBuffer(w, h, pixels)
    }
}
