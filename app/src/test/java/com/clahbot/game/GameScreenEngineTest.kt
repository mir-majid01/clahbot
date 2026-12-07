package com.clahbot.game

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.OcrPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * State-engine fixtures in the same shape the real screens produce: an
 * OCR page whose boxes share the captured-frame pixel space plus a frame with
 * the colour anchors drawn in. Synthetic, so the accuracy numbers reported in
 * BATCH3_REPORT.md come from the device pass, not from these fixtures.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GameScreenEngineTest {

    private val frameW = 1000
    private val frameH = 500
    private val engine = GameScreenEngine()

    private fun line(text: String, left: Float, top: Float, right: Float, bottom: Float) =
        OcrLine(
            text = text,
            box = OcrBox(
                left = (left * frameW).toInt(),
                top = (top * frameH).toInt(),
                right = (right * frameW).toInt(),
                bottom = (bottom * frameH).toInt()
            ),
            elements = emptyList()
        )

    private fun page(vararg lines: OcrLine) = OcrPage(frameW, frameH, lines.toList())

    private fun frame(
        background: Int = Color.rgb(110, 110, 110),
        draw: (Canvas) -> Unit = {}
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(frameW, frameH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(background)
        draw(canvas)
        return bitmap
    }

    private fun drawRedX(canvas: Canvas) {
        val paint = Paint().apply { color = Color.rgb(220, 30, 30) }
        canvas.drawRect(860f, 90f, 900f, 130f, paint)
    }

    private fun drawGem(canvas: Canvas) {
        val paint = Paint().apply { color = Color.rgb(40, 220, 60) }
        canvas.drawRect(760f, 300f, 780f, 322f, paint)
    }

    private fun drawConfirm(canvas: Canvas) {
        val paint = Paint().apply { color = Color.rgb(40, 200, 60) }
        canvas.drawRect(400f, 380f, 600f, 440f, paint)
    }

    private fun drawRing(canvas: Canvas) {
        val paint = Paint().apply { color = Color.rgb(60, 140, 220) }
        canvas.drawRect(600f, 300f, 740f, 400f, paint)
    }

    @Test
    fun `home needs battle bottom-left and build bottom-right`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("Battle", 0.04f, 0.86f, 0.14f, 0.93f),
                line("Build", 0.84f, 0.86f, 0.93f, 0.93f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.HOME, observation.state)
    }

    @Test
    fun `attack menu needs find a match`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("Find a Match 1600", 0.10f, 0.50f, 0.35f, 0.56f),
                line("Multiplayer", 0.05f, 0.30f, 0.16f, 0.36f),
                line("Shop", 0.84f, 0.40f, 0.92f, 0.46f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.ATTACK_MENU, observation.state)
    }

    @Test
    fun `battle anchors outrank everything except dialogs`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("Battle ends in 2:59", 0.42f, 0.04f, 0.58f, 0.09f),
                line("Available Loot", 0.05f, 0.20f, 0.20f, 0.26f),
                line("Surrender", 0.02f, 0.86f, 0.10f, 0.92f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.BATTLE, observation.state)
    }

    @Test
    fun `results anchors classify the result screen`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("VICTORY", 0.42f, 0.08f, 0.58f, 0.15f),
                line("You got", 0.06f, 0.30f, 0.16f, 0.36f),
                line("Total Destruction 100%", 0.06f, 0.80f, 0.30f, 0.86f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.RESULTS, observation.state)
    }

    @Test
    fun `searching needs the caption or a white screen`() {
        val withText = engine.inspect(
            frame(background = Color.WHITE),
            page(line("Searching for opponent", 0.35f, 0.46f, 0.65f, 0.54f)),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.SEARCHING, withText.state)
    }

    @Test
    fun `a black frame is loading`() {
        val observation = engine.inspect(frame(background = Color.BLACK), null, null)
        assertEquals(GameState.LOADING, observation.state)
    }

    @Test
    fun `another app is not clash no matter the frame`() {
        val observation = engine.inspect(
            frame(),
            page(line("Battle", 0.04f, 0.86f, 0.14f, 0.93f)),
            "com.android.settings"
        )
        assertEquals(GameState.NOT_CLASH, observation.state)
        assertEquals(1f, observation.confidence)
    }

    @Test
    fun `connection lost is a popup with a red close X`() {
        val observation = engine.inspect(
            frame(draw = { drawRedX(it) }),
            page(
                line("Connection lost", 0.35f, 0.40f, 0.65f, 0.48f),
                line("Reload", 0.45f, 0.62f, 0.55f, 0.68f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.POPUP, observation.state)
        assertEquals(PopupKind.CONNECTION_LOST, observation.popupKind)
        assertNotNull(observation.closeButton)
        assertTrue(observation.safeTargets.isNotEmpty())
    }

    @Test
    fun `gem dialog forbids the buy caption`() {
        val buy = line("Buy", 0.72f, 0.60f, 0.78f, 0.66f)
        val observation = engine.inspect(
            frame(draw = {
                drawRedX(it)
                drawGem(it)
            }),
            page(line("You need more gems", 0.35f, 0.30f, 0.65f, 0.38f), buy),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.POPUP, observation.state)
        assertEquals(PopupKind.GEM_SPEND, observation.popupKind)
        assertTrue("the gem dialog must forbid the buy/gems caption", observation.forbidden.isNotEmpty())
        val buyBox = buy.box
        assertNotNull(buyBox)
        val buyScreenBox = ScreenBox(
            left = buyBox!!.left,
            top = buyBox.top,
            right = buyBox.right,
            bottom = buyBox.bottom
        )
        assertTrue(
            "the Buy caption must sit on a forbidden box",
            observation.forbidden.any { it.intersects(buyScreenBox) }
        )
        assertTrue(
            "safe targets must never intersect forbidden boxes",
            observation.safeTargets.none { target ->
                observation.forbidden.any { it.intersects(target) }
            }
        )
    }

    @Test
    fun `colour only popup needs a scrim or buttons, not just grass`() {
        val plain = engine.inspect(
            frame(background = Color.rgb(60, 140, 60)),
            null,
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UNKNOWN, plain.state)
        val popup = engine.inspect(
            frame(draw = {
                drawRedX(it)
                drawConfirm(it)
            }),
            null,
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.POPUP, popup.state)
        assertEquals(PopupKind.GENERIC, popup.popupKind)
        assertNotNull(popup.closeButton)
        assertNotNull(popup.confirmButton)
    }

    @Test
    fun `empty ocr and mid grey is unknown`() {
        val observation = engine.inspect(frame(), null, "com.supercell.clashofclans")
        assertEquals(GameState.UNKNOWN, observation.state)
        assertNull(observation.popupKind)
    }

    @Test
    fun `a wall upgrade dialog is not a colour popup`() {
        val observation = engine.inspect(
            frame(draw = {
                drawRedX(it)
                drawConfirm(it)
            }),
            page(
                line("Wall Level 8", 0.06f, 0.10f, 0.24f, 0.15f),
                line("Upgrade More", 0.62f, 0.78f, 0.80f, 0.84f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UPGRADE_PANEL, observation.state)
    }

    // ---- Round 3.4 Stage A: offer words vs the open menu --------------------

    @Test
    fun `offer words inside the open buildings and heroes menu do not make a popup`() {
        // The Goblin Builder Offer card is an ordinary caption of the list, so
        // offer/deal anchors on a menu-anchored frame must stay the upgrade
        // panel, not close it as a popup.
        val observation = engine.inspect(
            frame(),
            page(
                line("Buildings & Heroes", 0.05f, 0.06f, 0.28f, 0.11f),
                line("Wall x 254", 0.05f, 0.14f, 0.30f, 0.19f),
                line("Goblin Builder Offer", 0.40f, 0.30f, 0.65f, 0.36f),
                line("Limited time deal", 0.40f, 0.40f, 0.60f, 0.46f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UPGRADE_PANEL, observation.state)
        assertNull(observation.popupKind)
    }

    @Test
    fun `a genuine shop offer popup away from the menu is still a popup`() {
        // Same offer words, but no Buildings & Heroes / Wall x N anchor
        // anywhere: the frame is a real offer dialog.
        val observation = engine.inspect(
            frame(draw = { drawRedX(it) }),
            page(
                line("Goblin Builder Offer", 0.35f, 0.30f, 0.65f, 0.38f),
                line("Limited time deal", 0.35f, 0.42f, 0.60f, 0.50f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.POPUP, observation.state)
        assertEquals(PopupKind.SHOP_OR_OFFER, observation.popupKind)
    }

    @Test
    fun `the build panel caption alone identifies the upgrade panel`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("Buildings & Heroes", 0.05f, 0.06f, 0.28f, 0.11f),
                line("Filtered", 0.05f, 0.14f, 0.15f, 0.19f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UPGRADE_PANEL, observation.state)
    }

    @Test
    fun `an ordinary village Upgrade button keeps the screen at home`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("Battle", 0.04f, 0.86f, 0.14f, 0.93f),
                line("Build", 0.84f, 0.86f, 0.93f, 0.93f),
                line("Upgrade", 0.40f, 0.50f, 0.52f, 0.56f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.HOME, observation.state)
    }

    @Test
    fun `the gem wall ring is forbidden even while the village looks normal`() {
        val observation = engine.inspect(
            frame(draw = { drawRing(it) }),
            page(
                line("Battle", 0.04f, 0.86f, 0.14f, 0.93f),
                line("Build", 0.84f, 0.86f, 0.93f, 0.93f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.HOME, observation.state)
        val ring = ScreenBox(600, 300, 740, 400)
        assertTrue(
            "the Wall Ring button must sit on a forbidden box, got ${observation.forbidden}",
            observation.forbidden.any { it.intersects(ring) }
        )
    }

    @Test
    fun `forbidden boxes travel with every state, not only popups`() {
        val observation = engine.inspect(
            frame(draw = { drawGem(it) }),
            page(
                line("Buy", 0.72f, 0.60f, 0.78f, 0.66f),
                line("Wall Level 8", 0.06f, 0.10f, 0.24f, 0.15f),
                line("Upgrade More", 0.62f, 0.78f, 0.80f, 0.84f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UPGRADE_PANEL, observation.state)
        assertTrue(
            "a non-popup state still has to carry the forbidden boxes",
            observation.forbidden.isNotEmpty()
        )
    }

    @Test
    fun `village grass and foliage are not forbidden gem boxes`() {
        // Gem colour detection is removed, so olive-green terrain never becomes
        // a never-press box that refuses an ordinary wall tap.
        val grass = Color.rgb(114, 145, 70)
        val observation = engine.inspect(
            frame(draw = { canvas ->
                val paint = Paint().apply { color = grass }
                canvas.drawRect(430f, 230f, 470f, 270f, paint)
                canvas.drawRect(560f, 300f, 600f, 340f, paint)
                canvas.drawRect(640f, 380f, 680f, 420f, paint)
                canvas.drawRect(300f, 150f, 336f, 186f, paint)
            }),
            page(
                line("Battle", 0.04f, 0.86f, 0.14f, 0.93f),
                line("Build", 0.84f, 0.86f, 0.93f, 0.93f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.HOME, observation.state)
        assertTrue(
            "grass must not produce forbidden gem boxes, got ${observation.forbidden}",
            observation.forbidden.none { it.kind == "gem" }
        )
    }

    @Test
    fun `gem safety removed so a vivid gem icon is not forbidden in the open village`() {
        val observation = engine.inspect(
            frame(draw = { drawGem(it) }),
            page(
                line("Battle", 0.04f, 0.86f, 0.14f, 0.93f),
                line("Build", 0.84f, 0.86f, 0.93f, 0.93f)
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.HOME, observation.state)
        assertTrue(
            "gem safety is removed: no gem never-press box, got ${observation.forbidden}",
            observation.forbidden.none { it.kind == "gem" }
        )
    }

    // ---- Round 4.7 Issue P0 #2: corroborated HOME HUD anchors --------------

    @Test
    fun `battle only plus shop reaches corroborated HOME confidence`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("Battle", 0.04f, 0.86f, 0.14f, 0.93f),
                line("SHOP", 0.88f, 0.56f, 0.96f, 0.62f),
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.HOME, observation.state)
        assertTrue(
            "expected >= 0.60 confidence, got ${observation.confidence}",
            observation.confidence >= 0.60f
        )
    }

    @Test
    fun `build only plus builder fraction reaches corroborated HOME confidence`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("Build", 0.86f, 0.88f, 0.96f, 0.94f),
                line("6/6", 0.87f, 0.72f, 0.92f, 0.77f),
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.HOME, observation.state)
        assertTrue(
            "expected >= 0.60 confidence, got ${observation.confidence}",
            observation.confidence >= 0.60f
        )
    }

    @Test
    fun `auxiliary anchors without battle or build never classify as HOME`() {
        val observation = engine.inspect(
            frame(),
            page(
                line("SHOP", 0.88f, 0.56f, 0.96f, 0.62f),
                line("6/6", 0.87f, 0.72f, 0.92f, 0.77f),
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UNKNOWN, observation.state)
        assertTrue(observation.confidence < 0.45f)
    }

    @Test
    fun `popup with shop text still classifies as POPUP, never HOME`() {
        val observation = engine.inspect(
            frame(draw = { drawRedX(it) }),
            page(
                line("Special Shop Offer", 0.32f, 0.34f, 0.68f, 0.42f),
                line("Limited time deal", 0.35f, 0.46f, 0.65f, 0.54f),
                line("SHOP", 0.88f, 0.56f, 0.96f, 0.62f),
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.POPUP, observation.state)
    }

    @Test
    fun `battle and menu states keep precedence over home anchors`() {
        val battle = engine.inspect(
            frame(),
            page(
                line("Surrender", 0.02f, 0.86f, 0.12f, 0.92f),
                line("Battle ends in 2:10", 0.40f, 0.04f, 0.60f, 0.09f),
                line("Build", 0.86f, 0.88f, 0.96f, 0.94f),
                line("6/6", 0.87f, 0.72f, 0.92f, 0.77f),
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.BATTLE, battle.state)

        val panel = engine.inspect(
            frame(),
            page(
                line("Buildings & Heroes", 0.72f, 0.04f, 0.94f, 0.09f),
                line("6/6", 0.72f, 0.88f, 0.78f, 0.94f),
                line("Battle", 0.04f, 0.86f, 0.14f, 0.93f),
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UPGRADE_PANEL, panel.state)
    }

    @Test
    fun `uncorroborated single battle anchor stays below 0_60 confidence`() {
        val observation = engine.inspect(
            frame(),
            page(line("Battle", 0.04f, 0.86f, 0.14f, 0.93f)),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.HOME, observation.state)
        assertEquals(0.45f, observation.confidence, 0.001f)
    }

    @Test
    fun `tolerant Buildings and Heroes header with red close X stays UPGRADE_PANEL instead of generic POPUP`() {
        val observation = engine.inspect(
            frame(draw = { drawRedX(it) }),
            page(
                line("Buildigs & Heroes", 0.72f, 0.04f, 0.94f, 0.09f),
                line("Wall x 240", 0.72f, 0.34f, 0.85f, 0.40f),
                line("4 000 000", 0.84f, 0.38f, 0.95f, 0.43f),
                line("3/6", 0.72f, 0.88f, 0.78f, 0.94f),
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UPGRADE_PANEL, observation.state)
    }

    @Test
    fun `selected Wall stacked dock with red close X stays UPGRADE_PANEL`() {
        val observation = engine.inspect(
            frame(draw = { drawRedX(it) }),
            page(
                line("Wall", 0.32f, 0.52f, 0.38f, 0.56f),
                line("Level 15", 0.30f, 0.56f, 0.40f, 0.60f),
                line("Info", 0.25f, 0.74f, 0.30f, 0.78f),
                line("Select ROW", 0.32f, 0.73f, 0.39f, 0.78f),
                line("Upgrade MORE", 0.40f, 0.72f, 0.48f, 0.78f),
                line("Upgrade", 0.24f, 0.88f, 0.30f, 0.92f),
            ),
            "com.supercell.clashofclans"
        )
        assertEquals(GameState.UPGRADE_PANEL, observation.state)
    }
}
