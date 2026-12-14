package com.uncv.ide.editor

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.VisualPosition
import com.intellij.openapi.editor.markup.CustomHighlighterRenderer
import com.intellij.openapi.editor.markup.LineMarkerRendererEx
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.uncv.engine.model.Confidence
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region
import com.uncv.ide.settings.StripPosition
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import java.awt.event.MouseEvent
import com.intellij.openapi.project.DumbAware
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.util.Objects
import javax.swing.Icon
import java.awt.Graphics2D
import java.awt.Rectangle

object NetColors {
    val SERVER: Color = JBColor(Color(0x2F6FDB), Color(0x4A8CFF))
    val CLIENT: Color = JBColor(Color(0x23964A), Color(0x4CC46E))
    val BOTH: Color = JBColor(Color(0x8A4FD8), Color(0xA77BF0))
    val UNKNOWN: Color = JBColor(Color(0x9AA0A6), Color(0x6E7378))

    fun of(context: NetContext): Color = when (context) {
        NetContext.SERVER -> SERVER
        NetContext.CLIENT -> CLIENT
        NetContext.BOTH -> BOTH
        NetContext.UNKNOWN -> UNKNOWN
    }

    fun hex(c: Color) = String.format("#%02x%02x%02x", c.red, c.green, c.blue)
}

/** Paints one bar; the style encodes confidence: solid = high, dashed = medium, outline = low. */
object BarPainter {
    /**
     * Dashes are aligned to absolute y (multiples of the dash period), so a bar painted in per-line pieces
     * (gutter icons) shows one continuous dash pattern.
     */
    fun paint(g: Graphics, x: Int, y: Int, w: Int, h: Int, region: Region) = paint(g, x, y, w, h, region.context, region.confidence)

    fun paint(
        g: Graphics, x: Int, y: Int, w: Int, h: Int, context: NetContext, confidence: Confidence,
        openTop: Boolean = false, openBottom: Boolean = false,
    ) {
        if (h <= 0 || w <= 0) return
        val g2 = g.create() as Graphics2D
        try {
            g2.color = NetColors.of(context)
            when (confidence) {
                Confidence.HIGH -> g2.fillRect(x, y, w, h)
                Confidence.MEDIUM -> {
                    g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.35f)
                    g2.fillRect(x, y, w, h)
                    g2.composite = AlphaComposite.SrcOver
                    val dash = JBUI.scale(4)
                    val period = dash + JBUI.scale(3)
                    g2.clipRect(x, y, w, h)
                    var yy = y - Math.floorMod(y, period)
                    while (yy < y + h) {
                        g2.fillRect(x, yy, w, dash)
                        yy += period
                    }
                }
                Confidence.LOW -> {
                    g2.fillRect(x, y, 1, h)
                    g2.fillRect(x + w - 1, y, 1, h)
                    if (!openTop) g2.fillRect(x, y, w, 1)
                    if (!openBottom) g2.fillRect(x, y + h - 1, w, 1)
                }
            }
        } finally {
            g2.dispose()
        }
    }
}

/**
 * One line of a bar, shown as a gutter icon. [first]/[last] mark the segment ends, which get a 1px gap so adjacent
 * regions stay distinguishable; inner lines touch their neighbours so the bar looks continuous.
 */
class BarIcon(
    private val context: NetContext,
    private val confidence: Confidence,
    private val width: Int,
    private val height: Int,
    /** First line of its segment (1px gap on top). */
    val first: Boolean,
    /** Last line of its segment (1px gap at the bottom). */
    val last: Boolean,
) : Icon {
    override fun getIconWidth() = width
    override fun getIconHeight() = height

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val top = if (first) 1 else 0
        val bottom = if (last) 1 else 0
        BarPainter.paint(g, x, y + top, width, height - top - bottom, context, confidence, openTop = !first, openBottom = !last)
    }

    override fun equals(other: Any?) = other is BarIcon && other.context == context && other.confidence == confidence &&
        other.width == width && other.height == height && other.first == first && other.last == last

    override fun hashCode() = Objects.hash(context, confidence, width, height, first, last)
}

/**
 * Default placement: a right-aligned gutter icon per line. The platform places RIGHT-aligned icons at the right end
 * of the icon column (just before the folding and VCS change-marker columns), lays every row out so icons never
 * overlap breakpoints or other gutter icons, keeps them aligned while scrolling / folding / toggling line numbers,
 * and shows [getTooltipText] natively. Only public API (`GutterIconRenderer`) is used.
 *
 * Equality is visual only (the icon), so a re-analysis that changes just the evidence (e.g. shifted line numbers)
 * keeps the highlighter and swaps [region].
 */
class NetGutterBarRenderer(region: Region, private val icon: BarIcon) : GutterIconRenderer(), DumbAware {
    @Volatile
    var region: Region = region

    override fun getIcon(): Icon = icon
    val barIcon: BarIcon get() = icon
    override fun getAlignment() = Alignment.RIGHT
    override fun getTooltipText(): String = TooltipFormatter.compactHtml(region)
    override fun getAccessibleName(): String = "Network context: ${region.context.label} (${region.confidence.label} confidence)"
    override fun isNavigateAction() = true

    /** Clicking the marker opens the detail popup. */
    override fun getClickAction(): AnAction = object : AnAction("Show Network Context Details"), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            val editor = e.getData(CommonDataKeys.EDITOR) ?: return
            val project = e.project ?: editor.project ?: return
            val mouse = e.inputEvent as? MouseEvent
            val where = if (mouse != null) RelativePoint(mouse) else JBPopupFactory.getInstance().guessBestPopupLocation(editor)
            NetContextDetailPopup.show(project, editor, region, where)
        }
    }
    override fun equals(other: Any?) = other is NetGutterBarRenderer && other.icon == icon
    override fun hashCode() = icon.hashCode()
}

object StripGeometry {
    private val rightPad get() = JBUI.scale(2)

    /** X coordinate (editor content coordinates) of the bar for text-area positions. */
    fun stripX(editor: Editor, position: StripPosition, width: Int): Int {
        val area = editor.scrollingModel.visibleArea
        val rightEdge = area.x + area.width - width - rightPad
        return when (position) {
            StripPosition.RIGHT_MARGIN -> {
                val column = editor.settings.getRightMargin(editor.project)
                val marginX = editor.visualPositionToXY(VisualPosition(0, column)).x + JBUI.scale(4)
                minOf(maxOf(marginX, area.x), rightEdge)
            }
            else -> rightEdge
        }
    }

    /** Vertical extent of a highlighter, honoring folding and soft wraps. */
    fun yRange(editor: Editor, highlighter: RangeHighlighter): IntRange {
        val y1 = editor.visualLineToY(editor.offsetToVisualLine(highlighter.startOffset, false))
        val y2 = editor.visualLineToY(editor.offsetToVisualLine(highlighter.endOffset, true)) + editor.lineHeight
        return y1 until y2
    }
}

/** Paints the bar inside the text area (right edge or right-margin guide), independent of gutter and error stripe. */
class TextAreaStripRenderer(
    val region: Region,
    private val position: StripPosition,
    private val width: Int,
) : CustomHighlighterRenderer {
    override fun paint(editor: Editor, highlighter: RangeHighlighter, g: Graphics) {
        if (!highlighter.isValid) return
        val ys = StripGeometry.yRange(editor, highlighter)
        val x = StripGeometry.stripX(editor, position, width)
        // 1px gap at both ends visually separates adjacent regions.
        BarPainter.paint(g, x, ys.first + 1, width, ys.last - ys.first - 1, region)
    }
}

/**
 * Fallback: paints in the gutter's left free-painters area (left of line numbers), which the platform keeps separate
 * from the area used by VCS change markers.
 */
class GutterStripRenderer(val region: Region, private val width: Int) : LineMarkerRendererEx {
    @Volatile
    var lastPaintedX: IntRange = IntRange.EMPTY
        private set

    override fun paint(editor: Editor, g: Graphics, r: Rectangle) {
        val w = minOf(width, r.width.coerceAtLeast(width))
        lastPaintedX = r.x until r.x + w
        BarPainter.paint(g, r.x, r.y + 1, w, r.height - 2, region)
    }

    override fun getPosition(): LineMarkerRendererEx.Position = LineMarkerRendererEx.Position.LEFT
}
