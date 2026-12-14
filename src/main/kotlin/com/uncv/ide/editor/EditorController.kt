package com.uncv.ide.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.uncv.engine.analysis.FileAnalyzer
import com.uncv.engine.analysis.HeaderSummary
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.LineSegment
import com.uncv.engine.analysis.RegionLayout
import com.uncv.engine.model.Region
import com.uncv.engine.parse.CppStructureParser
import com.uncv.ide.blueprint.BlueprintPolicyService
import com.uncv.ide.index.NcvIndexListener
import com.uncv.ide.index.UnrealHeaderIndexService
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.NcvSettingsListener
import com.uncv.ide.settings.StripPosition
import java.awt.Point
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Timer

/**
 * Owns the net-context bars of one editor.
 *
 * Analysis runs on a background thread over an immutable snapshot of the document text (no read lock needed);
 * results are applied on the EDT only if the document has not changed since the snapshot. Bars are editor-local
 * range highlighters, so they follow edits between analyses and never touch the document markup model, the error
 * stripe or the VCS gutter area.
 */
class EditorController(
    private val editor: Editor,
    private val project: Project,
    private val file: VirtualFile,
) : Disposable {

    private val log = logger<EditorController>()
    private val settings = NcvSettings.get()
    private val generation = AtomicInteger()
    private val isHeader = UnrealHeaderIndexService.isHeader(file.path)
    private val nioPath: Path? = try { file.toNioPath() } catch (_: Exception) { null }

    private val highlighters = ArrayList<RangeHighlighter>()
    private var appliedPosition: StripPosition? = null
    private var segments: List<LineSegment> = emptyList()
    @Volatile private var disposed = false

    private val debounce = Timer(DEBOUNCE_MS) { requestAnalysis() }.apply { isRepeats = false }

    // tooltip state
    private var balloon: Balloon? = null
    private var balloonRegion: Region? = null
    private var pendingHover: Pair<Region, RelativePoint>? = null
    private val hoverTimer = Timer(HOVER_DELAY_MS) { showPendingBalloon() }.apply { isRepeats = false }

    init {
        editor.putUserData(KEY, this)
        editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = debounce.restart()
        }, this)
        editor.scrollingModel.addVisibleAreaListener(VisibleAreaListener { e ->
            val old = e.oldRectangle
            val new = e.newRectangle
            // Text-area bars are anchored to the viewport's right edge: repaint when it moves horizontally.
            if (old == null || old.x != new.x || old.width != new.width) editor.contentComponent.repaint()
        }, this)
        editor.addEditorMouseMotionListener(object : EditorMouseMotionListener {
            override fun mouseMoved(e: EditorMouseEvent) = onMouseMoved(e)
        }, this)
        // Gutter-icon bars are sized to the line height; refresh them when the editor font size changes.
        (editor as? EditorEx)?.addPropertyChangeListener({ e ->
            if (e.propertyName == EditorEx.PROP_FONT_SIZE) debounce.restart()
        }, this)
        editor.addEditorMouseListener(object : EditorMouseListener {
            override fun mouseExited(event: EditorMouseEvent) = hideBalloon()

            // Text-area / left-gutter bars: click opens the detail popup (gutter icons use their own click action).
            override fun mouseClicked(event: EditorMouseEvent) {
                val region = regionUnderMouse(event) ?: return
                event.consume()
                hideBalloon()
                NetContextDetailPopup.show(project, editor, region, RelativePoint(event.mouseEvent))
            }
        }, this)

        val app = ApplicationManager.getApplication()
        app.messageBus.connect(this).subscribe(NcvSettingsListener.TOPIC, NcvSettingsListener {
            // Display filters are render-only: re-draw the cached analysis immediately, then refresh the analysis
            // for settings that do affect it (header indexing, call graph).
            if (settings.state.enabled && segments.isNotEmpty()) apply(segments)
            requestAnalysis()
        })
        project.messageBus.connect(this).subscribe(NcvIndexListener.TOPIC, NcvIndexListener {
            // Header facts changed elsewhere: re-analyze, coalesced through the debounce timer.
            app.invokeLater({ if (!disposed) debounce.restart() }, ModalityState.any())
        })
        requestAnalysis()
    }

    /** Snapshots the document on the EDT and analyzes it in the background. */
    fun requestAnalysis() {
        if (disposed) return
        if (!settings.state.enabled) {
            generation.incrementAndGet()
            clearHighlighters()
            return
        }
        val document = editor.document
        val stamp = document.modificationStamp
        val text = document.immutableCharSequence
        val gen = generation.incrementAndGet()
        EXECUTOR.execute {
            val result = try {
                analyze(text)
            } catch (e: Exception) {
                if (e is com.intellij.openapi.progress.ProcessCanceledException) throw e
                log.warn("Net context analysis failed for ${file.path}", e)
                null
            } ?: return@execute
            ApplicationManager.getApplication().invokeLater({
                if (!disposed && gen == generation.get() && document.modificationStamp == stamp) apply(result)
            }, ModalityState.any())
        }
    }

    private fun analyze(text: CharSequence): List<LineSegment> {
        val indexService = UnrealHeaderIndexService.getInstance(project)
        val parsed = CppStructureParser.parse(text)
        val own = HeaderSummary.from(file.name, text, parsed, file.path)
        val hasOwnFacts = own.rpcs.isNotEmpty() || own.repNotifies.isNotEmpty() || own.classBases.isNotEmpty()
        val index = if (nioPath != null) {
            val base = indexService.indexFor(nioPath)
            if (isHeader) indexService.updateOverlay(nioPath, own)
            if (hasOwnFacts) indexService.indexWith(nioPath, own) else base
        } else {
            com.uncv.engine.analysis.HeaderIndex(listOf(own))
        }
        // Pass 1: conditions, call sites and GAS policy assignments of this file (independent of project results).
        val first = FileAnalyzer(text, index, file.path)
        first.analyze(parsed)
        val state = settings.state
        val ownCalls = first.summary()
        if (nioPath != null) indexService.updateCallOverlay(nioPath, ownCalls)
        // Pass 2: with GAS policies and (optionally) contexts inferred from call sites across the project.
        // Cached by index generation + this file's summary.
        // Blueprint CDO policies extracted in the Unreal Editor (null when not extracted or disabled).
        val blueprints = nioPath?.let { indexService.projectRootFor(it) }?.let { BlueprintPolicyService.getInstance(project).snapshotFor(it) }
        val ctx = indexService.contextFor(nioPath, ownCalls, state.callGraphMaxDepth.coerceIn(1, 5), index, state.callGraphEnabled, blueprints)
        val regions = FileAnalyzer(text, index, file.path, ctx.inferred, ctx.gas).analyze(parsed)
        return RegionLayout.flatten(regions, LineIndex(text))
    }

    private fun apply(newSegments: List<LineSegment>) {
        segments = newSegments
        val state = settings.state
        if (state.position == StripPosition.GUTTER_ICONS) {
            if (appliedPosition != StripPosition.GUTTER_ICONS) clearHighlighters()
            appliedPosition = StripPosition.GUTTER_ICONS
            applyGutterIcons(newSegments)
            return
        }
        clearHighlighters()
        appliedPosition = state.position
        val document = editor.document
        val width = JBUI.scale(state.stripWidth.coerceIn(2, 12))
        val markup = editor.markupModel
        for (seg in newSegments) {
            if (!settings.isVisible(seg.region)) continue
            if (seg.endLine >= document.lineCount) continue
            val start = document.getLineStartOffset(seg.startLine)
            val end = document.getLineEndOffset(seg.endLine)
            val hl = markup.addRangeHighlighter(start, end, HighlighterLayer.ADDITIONAL_SYNTAX, null, HighlighterTargetArea.LINES_IN_RANGE)
            hl.putUserData(REGION_KEY, seg.region)
            when (state.position) {
                StripPosition.GUTTER -> hl.lineMarkerRenderer = GutterStripRenderer(seg.region, width)
                else -> hl.setCustomRenderer(TextAreaStripRenderer(seg.region, state.position, width))
            }
            highlighters += hl
        }
        editor.contentComponent.repaint()
    }

    /**
     * One zero-length highlighter per line carrying a [NetGutterBarRenderer]. Existing highlighters whose line and
     * renderer are unchanged are kept, so re-analysis after an edit only touches lines that actually changed.
     */
    private fun applyGutterIcons(newSegments: List<LineSegment>) {
        val document = editor.document
        val width = JBUI.scale(settings.state.stripWidth.coerceIn(3, 5))
        val height = editor.lineHeight
        val desired = HashMap<Int, NetGutterBarRenderer>()
        for (seg in newSegments) {
            if (!settings.isVisible(seg.region) || seg.endLine >= document.lineCount) continue
            for (line in seg.startLine..seg.endLine) {
                val icon = BarIcon(seg.region.context, seg.region.confidence, width, height, line == seg.startLine, line == seg.endLine)
                desired[line] = NetGutterBarRenderer(seg.region, icon)
            }
        }
        val markup = editor.markupModel
        val kept = ArrayList<RangeHighlighter>()
        for (h in highlighters) {
            val line = if (h.isValid) document.getLineNumber(h.startOffset) else -1
            val want = desired[line]
            val current = h.gutterIconRenderer as? NetGutterBarRenderer
            if (want != null && current == want) {
                // Same look: keep the highlighter, refresh the evidence shown in the tooltip.
                current.region = want.region
                h.putUserData(REGION_KEY, want.region)
                desired.remove(line)
                kept += h
            } else if (h.isValid) {
                markup.removeHighlighter(h)
            }
        }
        highlighters.clear()
        highlighters += kept
        for ((line, renderer) in desired) {
            val start = document.getLineStartOffset(line)
            val hl = markup.addRangeHighlighter(start, start, HighlighterLayer.ADDITIONAL_SYNTAX, null, HighlighterTargetArea.EXACT_RANGE)
            hl.putUserData(REGION_KEY, renderer.region)
            hl.gutterIconRenderer = renderer
            highlighters += hl
        }
    }

    private fun clearHighlighters() {
        if (highlighters.isEmpty()) return
        val markup = editor.markupModel
        highlighters.forEach { if (it.isValid) markup.removeHighlighter(it) }
        highlighters.clear()
    }

    // -----------------------------------------------------------------------------------------------------------
    // Tooltip
    // -----------------------------------------------------------------------------------------------------------

    private fun onMouseMoved(e: EditorMouseEvent) {
        val region = regionUnderMouse(e)
        if (region == null) {
            pendingHover = null
            hoverTimer.stop()
            hideBalloon()
            return
        }
        if (region === balloonRegion && balloon?.isDisposed == false) return
        hideBalloon()
        pendingHover = region to RelativePoint(e.mouseEvent)
        hoverTimer.restart()
    }

    private fun regionUnderMouse(e: EditorMouseEvent): Region? {
        if (highlighters.isEmpty()) return null
        val point = e.mouseEvent.point
        val position = settings.state.position
        val width = JBUI.scale(settings.state.stripWidth.coerceIn(2, 12))
        val slack = JBUI.scale(3)
        val inStrip = when (position) {
            // Gutter icons get the platform's native tooltip (GutterIconRenderer.getTooltipText).
            StripPosition.GUTTER_ICONS -> return null
            StripPosition.GUTTER -> {
                if (e.area != EditorMouseEventArea.LINE_MARKERS_AREA && e.area != EditorMouseEventArea.ANNOTATIONS_AREA &&
                    e.area != EditorMouseEventArea.LINE_NUMBERS_AREA && e.area != EditorMouseEventArea.FOLDING_OUTLINE_AREA
                ) return null
                highlighters.any { h -> (h.lineMarkerRenderer as? GutterStripRenderer)?.lastPaintedX?.let { point.x in (it.first - slack)..(it.last + slack) } == true }
            }
            else -> {
                if (e.area != EditorMouseEventArea.EDITING_AREA) return null
                val x = StripGeometry.stripX(editor, position, width)
                point.x in (x - slack)..(x + width + slack)
            }
        }
        if (!inStrip) return null
        // Gutter and content share the vertical coordinate space.
        return highlighters.firstOrNull { h -> h.isValid && point.y in StripGeometry.yRange(editor, h) }?.getUserData(REGION_KEY)
    }

    private fun showPendingBalloon() {
        val (region, where) = pendingHover ?: return
        pendingHover = null
        if (disposed || !editor.component.isShowing) return
        val b = JBPopupFactory.getInstance()
            .createHtmlTextBalloonBuilder(TooltipFormatter.compactHtml(region), null, UIUtil.getToolTipBackground(), null)
            .setFadeoutTime(0)
            .setAnimationCycle(0)
            .setHideOnClickOutside(true)
            .setHideOnKeyOutside(true)
            .createBalloon()
        balloon = b
        balloonRegion = region
        val anchor = Point(where.point.x - JBUI.scale(6), where.point.y)
        b.show(RelativePoint(where.component, anchor), if (settings.state.position == StripPosition.GUTTER) Balloon.Position.atRight else Balloon.Position.atLeft)
    }

    private fun hideBalloon() {
        balloon?.hide()
        balloon = null
        balloonRegion = null
    }

    /** Regions currently shown (for actions / diagnostics). */
    fun currentSegments(): List<LineSegment> = segments

    override fun dispose() {
        disposed = true
        debounce.stop()
        hoverTimer.stop()
        hideBalloon()
        clearHighlighters()
        editor.putUserData(KEY, null)
        if (isHeader && nioPath != null && !project.isDisposed) UnrealHeaderIndexService.getInstance(project).removeOverlay(nioPath)
    }

    companion object {
        private const val DEBOUNCE_MS = 350
        private const val HOVER_DELAY_MS = 250
        val KEY = Key.create<EditorController>("uncv.editorController")
        private val REGION_KEY = Key.create<Region>("uncv.region")
        private val EXECUTOR = AppExecutorUtil.createBoundedApplicationPoolExecutor("Unreal Net Context analysis", 2)

        fun of(editor: Editor): EditorController? = editor.getUserData(KEY)
    }
}
