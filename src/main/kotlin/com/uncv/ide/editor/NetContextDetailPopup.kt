package com.uncv.ide.editor

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.uncv.engine.model.Region
import com.uncv.ide.blueprint.BlueprintPolicyService
import com.uncv.ide.index.UnrealHeaderIndexService
import java.awt.Dimension
import javax.swing.JEditorPane
import javax.swing.event.HyperlinkEvent

/** Click-to-open popup with the full analysis evidence; evidence locations navigate to the code. */
object NetContextDetailPopup {

    fun show(project: Project, editor: Editor, region: Region, where: RelativePoint): JBPopup {
        var popup: JBPopup? = null
        val pane = JEditorPane().apply {
            editorKit = HTMLEditorKitBuilder().build()
            isEditable = false
            text = TooltipFormatter.detailHtml(region, blueprintStatus(project, editor, region))
            caretPosition = 0
            border = JBUI.Borders.empty(4)
            addHyperlinkListener { e ->
                if (e.eventType != HyperlinkEvent.EventType.ACTIVATED) return@addHyperlinkListener
                val target = TooltipFormatter.parseNav(e.description) ?: return@addHyperlinkListener
                popup?.cancel()
                navigate(project, editor, target)
            }
        }
        val scroll = JBScrollPane(pane).apply {
            border = JBUI.Borders.empty()
            val pref = pane.preferredSize
            preferredSize = Dimension(minOf(maxOf(pref.width, JBUI.scale(380)), JBUI.scale(640)), minOf(pref.height + JBUI.scale(8), JBUI.scale(420)))
        }
        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(scroll, pane)
            .setTitle("Network Execution Context")
            .setResizable(true)
            .setMovable(true)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .setCancelKeyEnabled(true)
            .createPopup()
        popup.show(where)
        return popup
    }

    /** Freshness of the Blueprint policy data, for GAS regions only. */
    private fun blueprintStatus(project: Project, editor: Editor, region: Region): String? {
        if (region.gasPolicy.isEmpty()) return null
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return null
        val path = try { file.toNioPath() } catch (_: Exception) { return null }
        val root = UnrealHeaderIndexService.getInstance(project).projectRootFor(path)
        return BlueprintPolicyService.getInstance(project).statusFor(root)
    }

    fun navigate(project: Project, editor: Editor, target: NavTarget) {
        if (target.path == null) {
            val line = target.line.coerceIn(0, maxOf(0, editor.document.lineCount - 1))
            editor.caretModel.moveToLogicalPosition(LogicalPosition(line, 0))
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            return
        }
        val current = FileDocumentManager.getInstance().getFile(editor.document)
        val file = LocalFileSystem.getInstance().findFileByPath(target.path) ?: return
        if (file == current) {
            navigate(project, editor, target.copy(path = null))
            return
        }
        OpenFileDescriptor(project, file, target.line, 0).navigate(true)
    }
}
