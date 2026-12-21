package honnyaku

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.platform.lsp.api.LspServerState
import javax.swing.Timer

/** Air tabs are FileEditors, but have no text Editor or file-backed Document. */
internal class AirCodexTranslationSource(
    private val project: Project,
    parent: Disposable,
    private val changed: () -> Unit,
    private val readResponses: ((String) -> List<String>?)? = null,
    private val selectionChanged: (readWasPending: Boolean) -> Unit = {},
    private val canRead: () -> Boolean = { true },
) : Disposable {
    private var active = false
    private var disposed = false
    private var pendingRead: (() -> List<String>?)? = null
    private var threadId: String? = null
    private var source: TranslationSource? = null
    private var readFailure: String? = null
    val currentReadFailure: String? get() = readFailure.takeIf { current != null }
    private val snapshots = mutableMapOf<String, TranslationSource>()
    private val timer = Timer(1_000) { refresh() }

    init {
        Disposer.register(parent, this)
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) { if (active) refresh() }
            })
    }

    val current: TranslationSource?
        get() = source?.takeIf { selectedThreadId() == threadId }

    fun setActive(value: Boolean) {
        active = value
        if (value) {
            timer.start()
            refresh()
        } else {
            timer.stop()
            pendingRead = null
            readFailure = null
        }
    }

    private fun selectedThreadId(): String? =
        FileEditorManager.getInstance(project).selectedEditor?.file?.let(::airCodexThreadId)

    private fun refresh() {
        if (disposed || project.isDisposed || !active) return
        if (!ApplicationManager.getApplication().isDispatchThread ||
            !ApplicationManager.getApplication().isReadAccessAllowed) {
            ApplicationManager.getApplication().invokeLater({ WriteIntentReadAction.run { refresh() } }, ModalityState.nonModal())
            return
        }
        val selected = selectedThreadId()
        if (selected != threadId) {
            val readWasPending = pendingRead != null
            pendingRead = null
            readFailure = null
            threadId = selected
            val openThreads = FileEditorManager.getInstance(project).openFiles.mapNotNull(::airCodexThreadId).toSet()
            snapshots.keys.retainAll(openThreads)
            source = selected?.let {
                snapshots[it] ?: TranslationSource(
                    editor = null,
                    document = EditorFactory.getInstance().createDocument(""),
                    file = LightVirtualFile("codex-$it.txt", PlainTextFileType.INSTANCE, ""),
                    uri = "honnyaku-air:///codex/$it.txt",
                    snapshotVersion = 0,
                )
            }
            selectionChanged(readWasPending)
            changed()
        }
        val previous = source ?: return
        if (selected == null) return
        if (pendingRead != null || !canRead()) return
        val read = readResponses?.let { reader -> { reader(selected) } }
            ?: threadResponsesRequest(project, selected) ?: return
        pendingRead = read
        ApplicationManager.getApplication().executeOnPooledThread {
            var failure: String? = null
            val messages = try { read() } catch (exception: Exception) {
                failure = translationFailureDetails(exception)
                null
            }
            val text = messages?.joinToString("\n\n")
            ApplicationManager.getApplication().invokeLater({
                if (pendingRead !== read) return@invokeLater
                pendingRead = null
                if (disposed || project.isDisposed || !active) return@invokeLater
                WriteIntentReadAction.run {
                    if (selectedThreadId() != selected) return@run
                    val failureChanged = readFailure != failure
                    readFailure = failure
                    if (text == null || messages == null || previous.document.text == text) {
                        if (failureChanged) changed()
                        return@run
                    }
                    // Publish the new metadata before listeners see the document change.
                    val snapshot = previous.copy(
                        snapshotVersion = (previous.snapshotVersion ?: 0) + 1,
                        preferredOffset = text.length - messages.lastOrNull().orEmpty().length,
                    )
                    source = snapshot
                    snapshots[selected] = snapshot
                    ApplicationManager.getApplication().runWriteAction { previous.document.setText(text) }
                    changed()
                }
            }, ModalityState.nonModal())
        }
    }

    override fun dispose() {
        disposed = true
        timer.stop()
        pendingRead = null
        source = null
        snapshots.clear()
    }
}

/** Use only Air's tab identity; never guess the most recent Codex session in the project. */
internal fun airCodexThreadId(file: VirtualFile): String? {
    if (file.javaClass.name != "com.intellij.air.thread.view.AgentThreadViewVirtualFile") return null
    // Keep Air optional and preserve compatibility with IDEs which do not bundle it.
    return runCatching {
        val getters = file.javaClass.methods.filter { it.parameterCount == 0 }
        val agent = getters.firstOrNull { it.name.startsWith("getAgentId-") }?.invoke(file) as? String
        if (agent != "codex") return null
        // Recent Air builds replaced the string thread ID with an AgentSessionId.
        val session = getters.firstOrNull { it.name == "getAgentSessionId" }?.invoke(file)
        val id = if (session != null) session.javaClass.getMethod("getValue").invoke(session)
        else getters.firstOrNull { it.name == "getThreadId" }?.invoke(file)
        (id as? String)?.takeIf(threadIdPattern::matches)
    }.getOrNull()
}

private val threadIdPattern = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

private fun threadResponsesRequest(project: Project, id: String): (() -> List<String>?)? {
    val server = LspServerManager.getInstance(project).getServersForProvider(LanguageServerProvider::class.java)
        .firstOrNull { it.state == LspServerState.Running } ?: return null
    if (!supportsCapability(server.initializeResult?.capabilities?.experimental, "honnyakuThreadResponses")) return null
    return {
        server.sendHonnyakuRequest {
            it.readThreadResponses(ThreadResponsesParams(id))
        }
    }
}
