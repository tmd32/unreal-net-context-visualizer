package com.uncv.ide

import com.intellij.icons.AllIcons
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diff.LineStatusMarkerDrawUtil
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.LineMarkerRendererEx
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.ExperimentalUI
import com.intellij.util.ui.JBUI
import com.uncv.engine.model.NetContext
import com.uncv.ide.editor.EditorController
import com.uncv.ide.editor.NetGutterBarRenderer
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.StripPosition
import java.awt.Color
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.Icon

/**
 * Default placement: bars as right-aligned gutter icons, between the gutter icons (breakpoints...) and the
 * folding / VCS change-marker columns. Uses only the public gutter geometry for assertions where possible; the VCS
 * area is taken from the platform's own LineStatusMarkerDrawUtil.getGutterArea (what VCS markers use to paint).
 */
class GutterIconPlacementTest : BasePlatformTestCase() {

    private val source = """
        UCLASS()
        class AMyActor : public AActor
        {
            GENERATED_BODY()
            UFUNCTION(Server, Reliable)
            void ServerFire();
        };

        void AMyActor::ServerFire_Implementation()
        {
            SpawnProjectile();
            PlaySound();
        }

        void AMyActor::Tick(float DeltaTime)
        {
            Prepare();
            if (GetNetMode() == NM_Client)
            {
                UpdateHud();
            }
        }
    """.trimIndent()

    override fun setUp() {
        super.setUp()
        val s = NcvSettings.get().state
        s.position = StripPosition.GUTTER_ICONS
        s.stripWidth = 4
    }

    private fun open(): EditorEx {
        myFixture.configureByText("MyActor.cpp", source)
        val editor = myFixture.editor as EditorEx
        editor.settings.isLineNumbersShown = true
        waitFor { bars(editor).size == 6 }
        return editor
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }

    private fun bars(editor: Editor): List<RangeHighlighter> =
        editor.markupModel.allHighlighters.filter { it.gutterIconRenderer is NetGutterBarRenderer }

    private fun relayout(editor: EditorEx) {
        editor.gutterComponentEx.revalidateMarkup()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun rectOf(editor: EditorEx, logicalLine: Int, predicate: (GutterIconRenderer) -> Boolean): Rectangle? {
        val visual = editor.offsetToVisualLine(editor.document.getLineStartOffset(logicalLine), false)
        return editor.gutterComponentEx.getGutterRenderersAndRectangles(visual)
            .firstOrNull { p -> p.first.let { it is GutterIconRenderer && predicate(it) } }?.second
    }

    private class BreakpointLike : GutterIconRenderer() {
        override fun getIcon(): Icon = AllIcons.Debugger.Db_set_breakpoint
        override fun equals(other: Any?) = other is BreakpointLike
        override fun hashCode() = 1
    }

    /** Paints like a VCS change marker, at exactly the area VCS markers use. */
    private class FakeVcsMarker : LineMarkerRendererEx {
        override fun paint(editor: Editor, g: Graphics, r: Rectangle) {
            val area = LineStatusMarkerDrawUtil.getGutterArea(editor)
            g.color = Color(0x5FAF5F)
            g.fillRect(area.first, r.y, area.second - area.first, r.height)
        }
        override fun getPosition() = LineMarkerRendererEx.Position.CUSTOM
    }

    fun testOneBarPerLineWithTooltipAndNoErrorStripe() {
        val editor = open()
        val lines = bars(editor).map { editor.document.getLineNumber(it.startOffset) }.sorted()
        assertEquals(listOf(8, 9, 10, 11, 12, 19), lines)
        for (h in bars(editor)) {
            assertNull(h.getErrorStripeMarkColor(editor.colorsScheme))
            assertNull(h.errorStripeTooltip)
            assertEquals(GutterIconRenderer.Alignment.RIGHT, h.gutterIconRenderer!!.alignment)
        }
        val server = bars(editor).first { editor.document.getLineNumber(it.startOffset) == 10 }.gutterIconRenderer!!
        // Hover: compact. Click: detail popup via the renderer's click action.
        assertTrue(server.tooltipText!!, server.tooltipText!!.contains("UFUNCTION(Server) RPC implementation"))
        assertFalse(server.tooltipText!!, server.tooltipText!!.contains("Possible worlds"))
        assertNotNull(server.clickAction)
        assertTrue(server.isNavigateAction)
        assertTrue(server.accessibleName, server.accessibleName.contains("Server"))
        assertEquals(JBUI.scale(4), server.icon.iconWidth)
        assertEquals(editor.lineHeight, server.icon.iconHeight)
    }

    fun testPlacementBetweenIconsAndFoldAndVcsColumns() {
        val editor = open()
        val markup = editor.markupModel
        val doc = editor.document
        // A breakpoint-like icon on a server line, a fake VCS change on lines 9..11 and a fold region.
        markup.addRangeHighlighter(doc.getLineStartOffset(10), doc.getLineStartOffset(10), HighlighterLayer.ERROR, null, HighlighterTargetArea.EXACT_RANGE)
            .gutterIconRenderer = BreakpointLike()
        markup.addRangeHighlighter(doc.getLineStartOffset(9), doc.getLineEndOffset(11), HighlighterLayer.FIRST, null, HighlighterTargetArea.LINES_IN_RANGE)
            .lineMarkerRenderer = FakeVcsMarker()
        editor.foldingModel.runBatchFoldingOperation {
            editor.foldingModel.addFoldRegion(doc.getLineEndOffset(15), doc.getLineStartOffset(21) + 1, "{...}")
        }
        relayout(editor)

        for (lineNumbersShown in listOf(true, false)) {
            editor.settings.isLineNumbersShown = lineNumbersShown
            relayout(editor)
            val gutter = editor.gutterComponentEx
            val bar = rectOf(editor, 10) { it is NetGutterBarRenderer }!!
            val bp = rectOf(editor, 10) { it is BreakpointLike }!!
            val vcs = LineStatusMarkerDrawUtil.getGutterArea(editor)
            println(
                "GEOMETRY newUI=${ExperimentalUI.isNewUI()} lineNumbers=$lineNumbersShown breakpoint=${bp.x}..${bp.x + bp.width} " +
                    "bar=${bar.x}..${bar.x + bar.width} folding@${gutter.foldingAreaOffset} vcs=${vcs.first}..${vcs.second} gutterWidth=${gutter.width}"
            )
            assertFalse("bar overlaps breakpoint", bar.intersects(bp))
            assertTrue("bar must be right of the breakpoint icon", bar.x >= bp.x + bp.width)
            assertTrue("bar must end before the folding column", bar.x + bar.width <= gutter.foldingAreaOffset)
            assertTrue("bar must be left of the VCS marker", bar.x + bar.width < vcs.first)
            assertEquals(editor.visualLineToY(editor.offsetToVisualLine(doc.getLineStartOffset(10), false)), bar.y)
            // Same column on every line, regardless of other icons.
            assertEquals(bar.x, rectOf(editor, 8) { it is NetGutterBarRenderer }!!.x)
        }
        editor.settings.isLineNumbersShown = true
        relayout(editor)
        render(editor, "gutter-icons.png")
    }

    fun testCollapsedFoldingKeepsAlignment() {
        val editor = open()
        val doc = editor.document
        editor.foldingModel.runBatchFoldingOperation {
            val region = editor.foldingModel.addFoldRegion(doc.getLineEndOffset(9), doc.getLineEndOffset(11), "...")!!
            region.isExpanded = false
        }
        relayout(editor)
        // Line 12 moved up two visual lines; its bar must follow.
        val bar = rectOf(editor, 12) { it is NetGutterBarRenderer }!!
        assertEquals(editor.visualLineToY(editor.offsetToVisualLine(doc.getLineStartOffset(12), false)), bar.y)
    }

    fun testReanalysisKeepsUnchangedBars() {
        val editor = open()
        val before = bars(editor).associateBy { editor.document.getLineNumber(it.startOffset) }
        WriteCommandAction.runWriteCommandAction(project) {
            // Insert a line above everything: all regions shift, evidence line numbers change.
            editor.document.insertString(0, "// header comment\n")
        }
        waitFor {
            val controller = EditorController.of(editor)!!
            controller.currentSegments().any { it.startLine == 9 } && bars(editor).size == 6
        }
        val after = bars(editor).associateBy { editor.document.getLineNumber(it.startOffset) }
        assertEquals((before.keys.map { it + 1 }).toSet(), after.keys)
        // Same highlighter instances (only the tooltip region was refreshed).
        for ((line, h) in before) assertSame(h, after[line + 1])
        val renderer = after[11]!!.gutterIconRenderer as NetGutterBarRenderer
        assertEquals(NetContext.SERVER, renderer.region.context)
        assertTrue(renderer.region.evidence.any { it.line == 9 }) // function now starts on (0-based) line 9
    }

    private fun render(editor: EditorEx, name: String) {
        val gutter = editor.gutterComponentEx
        val height = editor.visualLineToY(editor.document.lineCount)
        gutter.setSize(gutter.preferredSize.width, height)
        val raw = BufferedImage(gutter.width, height, BufferedImage.TYPE_INT_ARGB)
        val g = raw.createGraphics()
        g.color = editor.colorsScheme.defaultBackground
        g.fillRect(0, 0, raw.width, raw.height)
        gutter.paint(g)
        g.dispose()
        val zoom = 3
        val big = BufferedImage(raw.width * zoom, raw.height * zoom, BufferedImage.TYPE_INT_ARGB)
        val bg = big.createGraphics()
        bg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
        bg.drawImage(raw, 0, 0, big.width, big.height, null)
        bg.dispose()
        val out = File(System.getProperty("user.dir"), "build/reports/$name")
        out.parentFile.mkdirs()
        ImageIO.write(big, "png", out)
    }
}
