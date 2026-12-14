package com.uncv.ide.actions

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import com.uncv.ide.editor.EditorController
import com.uncv.ide.index.UnrealHeaderIndexService
import com.uncv.ide.settings.NcvSettings

class ToggleNetContextAction : ToggleAction(), DumbAware {
    override fun isSelected(e: AnActionEvent): Boolean = NcvSettings.get().state.enabled

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        val settings = NcvSettings.get()
        settings.state.enabled = state
        settings.fireChanged()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

class RescanUnrealHeadersAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val service = UnrealHeaderIndexService.getInstance(project)
        service.rescanAll()
        e.getData(CommonDataKeys.EDITOR)?.let { editor ->
            HintManager.getInstance().showInformationHint(editor, "Rescanning Unreal headers… (last status: ${service.statusText})")
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

/** Shows the context of the caret line as a hint — keyboard-accessible alternative to hovering the bar. */
class ShowNetContextAtCaretAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val controller = EditorController.of(editor)
        val line = editor.caretModel.logicalPosition.line
        val seg = controller?.currentSegments()?.firstOrNull { line in it.startLine..it.endLine }
        if (seg == null) {
            HintManager.getInstance().showInformationHint(editor, "No network context determined for this line.")
            return
        }
        val project = e.project ?: return
        com.uncv.ide.editor.NetContextDetailPopup.show(
            project, editor, seg.region, com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().guessBestPopupLocation(editor),
        )
    }

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        e.presentation.isEnabledAndVisible = editor != null && EditorController.of(editor) != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

/** Runs the read-only Blueprint GAS policy extraction (UnrealEditor-Cmd + Python) for the current Unreal project. */
class ExtractBlueprintPoliciesAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val root = unrealProjectRoot(e) ?: run {
            com.uncv.ide.blueprint.BlueprintPolicyService.getInstance(project)
                .notify("No .uproject found for the current file or project.", com.intellij.notification.NotificationType.WARNING)
            return
        }
        com.uncv.ide.blueprint.BlueprintExtraction.start(project, root)
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabled = project != null && com.uncv.ide.blueprint.BlueprintPolicyService.getInstance(project).extractionRunning == null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    private fun unrealProjectRoot(e: AnActionEvent): java.nio.file.Path? {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val fromFile = file?.let { f -> try { UnrealHeaderIndexService.projectRootOf(f.toNioPath()) } catch (_: Exception) { null } }
        if (fromFile != null) return fromFile
        val base = e.project?.basePath ?: return null
        return UnrealHeaderIndexService.projectRootOf(java.nio.file.Path.of(base, "placeholder"))
    }
}
