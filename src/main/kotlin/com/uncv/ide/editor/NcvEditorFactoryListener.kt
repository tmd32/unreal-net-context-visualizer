package com.uncv.ide.editor

import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer

/** Attaches an [EditorController] to every editor showing a C++ source or header file. */
class NcvEditorFactoryListener : EditorFactoryListener {

    override fun editorCreated(event: EditorFactoryEvent) {
        val editor = event.editor
        val project = editor.project ?: return
        // Only real code editors: no diff panes, consoles or previews.
        if (project.isDisposed || editor.editorKind in EXCLUDED_KINDS) return
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        if (file.extension?.lowercase() !in CPP_EXTENSIONS) return
        val controller = EditorController(editor, project, file)
        Disposer.register(project, controller)
    }

    override fun editorReleased(event: EditorFactoryEvent) {
        EditorController.of(event.editor)?.let { Disposer.dispose(it) }
    }

    companion object {
        private val EXCLUDED_KINDS = setOf(EditorKind.DIFF, EditorKind.CONSOLE, EditorKind.PREVIEW)
        val CPP_EXTENSIONS = setOf("cpp", "cc", "cxx", "c++", "h", "hpp", "hh", "hxx", "inl")
    }
}
