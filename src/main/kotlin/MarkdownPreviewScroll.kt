package honnyaku

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.project.Project
import org.intellij.plugins.markdown.ui.preview.MarkdownHtmlPanel
import org.intellij.plugins.markdown.extensions.MarkdownBrowserPreviewExtension
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.SwingUtilities

/** Optional bridge to the Markdown plugin's source-offset scroll events. */
interface MarkdownPreviewScroll {
    fun update(onScroll: (Editor, Int) -> Unit)
    fun detach()
}

/** Collect panels through the Markdown plugin's browser preview extension point. */
class MarkdownPreviewScrollProvider : MarkdownBrowserPreviewExtension.Provider {
    override fun createBrowserExtension(panel: MarkdownHtmlPanel): MarkdownBrowserPreviewExtension? {
        val service = panel.project?.getService(MarkdownPreviewScroll::class.java) as? MarkdownPreviewScrollImpl
            ?: return null
        service.register(panel)
        return object : MarkdownBrowserPreviewExtension {
            override fun dispose() {
                service.unregister(panel)
            }
        }
    }
}

class MarkdownPreviewScrollImpl(private val project: Project) : MarkdownPreviewScroll {
    private val panels = CopyOnWriteArrayList<MarkdownHtmlPanel>()
    private var panel: MarkdownHtmlPanel? = null
    private var listener: MarkdownHtmlPanel.ScrollListener? = null

    internal fun register(panel: MarkdownHtmlPanel) {
        panels.add(panel)
    }

    internal fun unregister(panel: MarkdownHtmlPanel) {
        panels.remove(panel)
    }

    override fun update(onScroll: (Editor, Int) -> Unit) {
        val split = FileEditorManager.getInstance(project).selectedEditor as? TextEditorWithPreview
        val preview = split?.previewEditor
        val next = preview?.takeIf { it.component.isShowing && !split.editor.component.isShowing }
            ?.let { selected ->
                panels.firstOrNull { candidate ->
                    candidate.component.isShowing && SwingUtilities.isDescendingFrom(candidate.component, selected.component)
                }
            }
        if (next === panel) return
        detach()
        if (next == null) return
        val subscription = MarkdownHtmlPanel.ScrollListener { offset -> onScroll(split.editor, offset) }
        next.addScrollListener(subscription)
        panel = next
        listener = subscription
    }

    override fun detach() {
        listener?.let { panel?.removeScrollListener(it) }
        listener = null
        panel = null
    }
}
