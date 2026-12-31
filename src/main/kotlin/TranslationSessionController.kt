package honnyaku

import com.intellij.execution.process.OSProcessHandler
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.platform.lsp.api.LspServer
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.pom.PsiDeclaredTarget
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import java.awt.Point
import javax.swing.Timer
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentItem

@Service(Service.Level.PROJECT)
class TranslationSessionController(private val project: Project) : Disposable {
    private val processes = mutableSetOf<OSProcessHandler>()
    private data class Attempt(val server: LspServer, val params: VisibleTranslationParams)
    private var lastAttempt: Attempt? = null
    private val retries = TranslationRetryBudget<Attempt>()
    private class Request(
        val server: LspServer,
        val document: Document? = null,
        val cancelled: () -> Unit = {},
    )
    private var activeRequest: Request? = null
    private data class InstructionRequest(val viewport: TranslationViewport, val stamp: Long)
    private var pendingInstructionRequest: InstructionRequest? = null
    private var pendingCacheClear: (() -> Unit)? = null
    private var previewViewport: (() -> TranslationViewport?)? = null
    private val viewportTimer = translationViewportTimer { translateVisible() }
    private val visibility = TranslationVisibilityGate(
        onShow = {
            project.service<TranslationSources>().setActive(true)
            LspServerManager.getInstance(project).startServersIfNeeded(LanguageServerProvider::class.java)
        },
        onHide = {
            project.service<TranslationSources>().setActive(false)
            viewportTimer.stop()
            pendingInstructionRequest = null
            cancelActiveRequest()
            val pending = pendingCacheClear
            pendingCacheClear = null
            pending?.invoke()
            lastAttempt = null
            retries.reset()
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) project.service<HonnyakuSettings>().viewModel.clearActivity()
            }
            // Cancel inference immediately, including the child Codex process.
            stopProcesses()
            if (!project.isDisposed) {
                LspServerManager.getInstance(project).stopServers(LanguageServerProvider::class.java)
            }
        },
    )
    val isVisible: Boolean get() = visibility.isVisible

    init {
        val editors = EditorFactory.getInstance().eventMulticaster
        editors.addVisibleAreaListener(object : VisibleAreaListener {
            override fun visibleAreaChanged(event: VisibleAreaEvent) {
                if (event.editor.project === project) queueVisibleTranslation()
            }
        }, this)
        editors.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                queueVisibleTranslation()
            }
        }, this)
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) { queueVisibleTranslation() }
            })
        project.messageBus.connect(this).subscribe(ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun stateChanged(toolWindowManager: ToolWindowManager) { syncVisibility() }
            })
    }

    fun syncVisibility() {
        visibility.update(ToolWindowManager.getInstance(project).getToolWindow("Honnyaku")?.isVisible == true)
        queueVisibleTranslation()
    }

    internal fun canReadAirResponses(): Boolean = activeRequest == null

    internal fun airSelectionChanged(readWasPending: Boolean) {
        if (!isVisible) return
        releaseStoppedRequest()
        val request = activeRequest
        val document = request?.document
        if (request != null && document == null) return // A cache clear must finish.
        val current = project.service<TranslationSources>().current
        val translatingPreviousSource = document != null && document !== current?.document
        if (!readWasPending && !translatingPreviousSource) return

        // The server processes requests serially. Stop its process to interrupt work for the old tab.
        cancelActiveRequest()
        val manager = LspServerManager.getInstance(project)
        manager.stopServers(LanguageServerProvider::class.java)
        stopProcesses()
        manager.startServersIfNeeded(LanguageServerProvider::class.java)
    }

    fun queueVisibleTranslation(force: Boolean = false) {
        if (project.isDisposed || !isVisible) return
        // UI-dispatcher callbacks forbid model locks, even though they run on EDT.
        if (!ApplicationManager.getApplication().isDispatchThread ||
            !ApplicationManager.getApplication().isReadAccessAllowed) {
            ApplicationManager.getApplication().invokeLater {
                WriteIntentReadAction.run { queueVisibleTranslation(force) }
            }
            return
        }
        if (force) {
            lastAttempt = null
            retries.reset()
        }
        if (project.service<TranslationSources>().current?.let { it.isDiff || it.isResponse } == true) {
            LspServerManager.getInstance(project).ensureServerStarted(
                LanguageServerProvider::class.java, HonnyakuServerDescriptor(project),
            )
        }
        viewportTimer.restart()
    }

    internal fun registerPreviewViewport(parent: Disposable, provider: () -> TranslationViewport?) {
        previewViewport = provider
        Disposer.register(parent, Disposable { if (previewViewport === provider) previewViewport = null })
    }

    internal fun applyInstructions(
        uri: String,
        instructions: String,
        viewport: TranslationViewport?,
        stamp: Long?,
    ): Boolean {
        val server = LspServerManager.getInstance(project).getServersForProvider(LanguageServerProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running }
        if (instructions.isNotEmpty() &&
            !supportsCapability(server?.initializeResult?.capabilities?.experimental, "honnyakuTranslationInstructions")) {
            val message = if (server == null) "Try again when the translation server is ready."
                else "Update the Honnyaku server to use translation instructions."
            NotificationGroupManager.getInstance().getNotificationGroup("Honnyaku")
                .createNotification("Translation instructions unavailable", message, NotificationType.WARNING).notify(project)
            return false
        }
        project.service<HonnyakuSettings>().saveInstructions(uri, instructions)
        pendingInstructionRequest = if (instructions.isNotEmpty() && viewport != null && stamp != null)
            InstructionRequest(viewport, stamp) else null
        queueVisibleTranslation(force = true)
        return true
    }

    private fun translateVisible() {
        if (project.isDisposed || !isVisible) return
        releaseStoppedRequest()
        if (activeRequest != null) return
        val server = LspServerManager.getInstance(project).getServersForProvider(LanguageServerProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running } ?: return
        val pending = pendingCacheClear
        if (pending != null) {
            pendingCacheClear = null
            pending()
            return
        }
        val source = project.service<TranslationSources>().current ?: return
        val editor = source.editor
        val document = source.document
        val settings = project.service<HonnyakuSettings>()
        if (settings.preferences.targetLanguage(source.uri) == "Auto" &&
            !supportsAutomaticTarget(server.initializeResult?.capabilities?.experimental)) {
            val message = "Update the Honnyaku server to use Auto translation."
            if (settings.viewModel.requestFailure(source.uri) != message) {
                settings.viewModel.finishTranslationRequest(source.uri, source.snapshotVersion ?: server.getDocumentVersion(document), message)
            }
            return
        }
        val instructions = settings.instructions(source.uri).takeIf { it.isNotEmpty() }
        if (instructions != null &&
            !supportsCapability(server.initializeResult?.capabilities?.experimental, "honnyakuTranslationInstructions")) return
        val instructed = pendingInstructionRequest?.takeIf {
            it.viewport.document === document && it.stamp == document.modificationStamp && instructions != null
        }
        if (instructed == null) pendingInstructionRequest = null
        val file = source.file
        if (!isTranslationFile(file)) return
        val preview = previewViewport?.invoke()?.takeIf { it.document === document }
        if (document.textLength == 0) return
        val window = if (instructed != null) {
            instructed.viewport.firstLine to instructed.viewport.lastLine + 1
        } else if (preview != null) {
            translationLineWindow(preview.firstLine, preview.lastLine, document.lineCount)
        } else {
            if (editor == null) return
            val area = editor.scrollingModel.visibleArea
            if (area.height <= 0 || area.width <= 0) return
            translationLineWindow(
                source.sourceLine(editor.xyToLogicalPosition(Point(area.x, area.y)).line),
                source.sourceLine(editor.xyToLogicalPosition(Point(area.x, area.y + area.height - 1)).line),
                document.lineCount,
            )
        }
        if (!supportsViewportTranslation(server.initializeResult?.capabilities?.experimental)) return
        if (!isWholeDocumentTranslation(file) &&
            !supportsRangeTranslation(server.initializeResult?.capabilities?.experimental)) return
        val ranges = if (isWholeDocumentTranslation(file)) null else {
            textTranslationRanges(project, document) ?: run {
                PsiDocumentManager.getInstance(project).performForCommittedDocument(document) {
                    queueVisibleTranslation()
                }
                return
            }
        }
        val params = VisibleTranslationParams(
            VisibleTranslationDocument(
                if (source.isResponse) source.uri else server.getDocumentIdentifier(file).uri,
                source.snapshotVersion ?: server.getDocumentVersion(document), document.text,
            ),
            window.first, window.second, ranges, instructions, force = instructed != null,
        )
        val attempt = Attempt(server, params)
        if (lastAttempt == attempt || !retries.canAttempt(attempt)) return
        lastAttempt = attempt.takeUnless { instructed != null }
        pendingInstructionRequest = null
        val request = Request(server, document)
        val manuallySynchronized = source.isResponse ||
            (source.isDiff && !FileEditorManager.getInstance(project).isFileOpen(file))
        val languageId = server.descriptor.getLanguageId(file)
        val snapshotStamp = document.modificationStamp
        activeRequest = request
        // Only one request is outstanding. Once it completes, recompute the viewport
        // rather than draining a queue of positions passed during a fast scroll.
        ApplicationManager.getApplication().executeOnPooledThread {
            var failure: Exception? = null
            try {
                translateSnapshot(server, params, manuallySynchronized, languageId) {
                    if (source.isResponse) document.modificationStamp == snapshotStamp
                    else server.getDocumentVersion(document) == params.textDocument.version
                }
            } catch (exception: Exception) {
                failure = exception
                if (!project.isDisposed && server.state == LspServerState.Running) {
                    Logger.getInstance(TranslationSessionController::class.java)
                        .warn("Visible translation failed", exception)
                }
            } finally {
                ApplicationManager.getApplication().invokeLater {
                    // A stopped server's completion must not finish a newer server's request.
                    if (activeRequest !== request) return@invokeLater
                    activeRequest = null
                    if (failure != null && lastAttempt == attempt) {
                        lastAttempt = null
                        retries.recordFailure(attempt)
                    }
                    if (!project.isDisposed) {
                        project.service<HonnyakuSettings>().viewModel.finishTranslationRequest(
                            params.textDocument.uri, params.textDocument.version, failure?.let(::translationFailureDetails),
                        )
                        queueVisibleTranslation()
                    }
                }
            }
        }
    }

    fun clearTranslationCache(uri: String, language: String, completed: () -> Unit) {
        if (project.isDisposed || !isVisible) { completed(); return }
        releaseStoppedRequest()
        if (activeRequest != null) {
            pendingCacheClear = { clearTranslationCache(uri, language, completed) }
            viewportTimer.stop()
            return
        }
        val server = LspServerManager.getInstance(project).getServersForProvider(LanguageServerProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running }
        if (server == null) {
            NotificationGroupManager.getInstance().getNotificationGroup("Honnyaku")
                .createNotification("Translation server unavailable", "Try again when the server is ready.",
                    NotificationType.WARNING).notify(project)
            completed()
            queueVisibleTranslation()
            return
        }
        if (!supportsCacheDeletion(server.initializeResult?.capabilities?.experimental)) {
            NotificationGroupManager.getInstance().getNotificationGroup("Honnyaku")
                .createNotification("Server update required",
                    "Update Honnyaku to clear the cache.",
                    NotificationType.WARNING).notify(project)
            completed()
            queueVisibleTranslation()
            return
        }
        val request = Request(server, cancelled = completed)
        activeRequest = request
        viewportTimer.stop()
        ApplicationManager.getApplication().executeOnPooledThread {
            var failure: Exception? = null
            try {
                server.sendHonnyakuRequest {
                    it.clearTranslationCache(ClearTranslationCacheParams(uri, language))
                }
            } catch (exception: Exception) { failure = exception }
            ApplicationManager.getApplication().invokeLater {
                if (activeRequest !== request) return@invokeLater
                activeRequest = null
                if (!project.isDisposed) {
                    if (failure == null) {
                        project.service<HonnyakuSettings>().viewModel.clearTranslationCache(uri, language)
                    } else {
                        NotificationGroupManager.getInstance().getNotificationGroup("Honnyaku")
                            .createNotification("Could not clear translation cache",
                                translationFailureDetails(failure),
                                NotificationType.ERROR).notify(project)
                    }
                    completed()
                    queueVisibleTranslation(force = failure == null)
                }
            }
        }
    }

    internal fun serverStopped() {
        releaseStoppedRequest()
    }

    private fun releaseStoppedRequest() {
        if (activeRequest?.server?.state != LspServerState.Running) cancelActiveRequest()
    }

    private fun cancelActiveRequest() {
        val request = activeRequest
        activeRequest = null
        request?.cancelled?.invoke()
    }

    fun track(process: OSProcessHandler) {
        process.setShouldDestroyProcessRecursively(true)
        synchronized(processes) {
            processes.removeAll { it.isProcessTerminated }
            if (isVisible) processes.add(process) else process.destroyProcess()
        }
    }

    private fun stopProcesses() {
        synchronized(processes) {
            processes.forEach { it.destroyProcess() }
            processes.clear()
        }
    }

    override fun dispose() {
        viewportTimer.stop()
        visibility.update(false)
    }
}

internal data class TranslationViewport(val document: Document, val firstLine: Int, val lastLine: Int)

/** Swing timers have no model locks or write-safe transaction context. */
internal fun translationViewportTimer(translate: () -> Unit): Timer = Timer(1_000) {
    ApplicationManager.getApplication().invokeLater(
        { WriteIntentReadAction.run { translate() } },
        ModalityState.nonModal(),
    )
}.apply { isRepeats = false }

/** Inclusive visible endpoints become a padded, half-open source line window. */
internal fun translationLineWindow(first: Int, last: Int, lineCount: Int): Pair<Int, Int> =
    (first - 5).coerceIn(0, lineCount) to (last + 6).coerceIn(0, lineCount)

internal class TranslationVisibilityGate(
    private val onShow: () -> Unit,
    private val onHide: () -> Unit,
) {
    @Volatile var isVisible = false
        private set

    fun update(visible: Boolean) {
        if (visible == isVisible) return
        isVisible = visible
        if (visible) onShow() else onHide()
    }
}

/** Bound automatic retries for an unchanged snapshot; a new snapshot gets a fresh budget. */
internal class TranslationRetryBudget<T>(private val maxAttempts: Int = 3) {
    private var failedAttempt: T? = null
    private var failures = 0

    fun canAttempt(attempt: T): Boolean = failedAttempt != attempt || failures < maxAttempts

    fun recordFailure(attempt: T) {
        failures = if (failedAttempt == attempt) failures + 1 else 1
        failedAttempt = attempt
    }

    fun reset() {
        failedAttempt = null
        failures = 0
    }
}

/**
 * Positions refer to the committed snapshot sent with the request.
 * Null means PSI is still catching up; an empty list means there is no translatable text.
 */
internal fun textTranslationRanges(project: Project, document: Document): List<Range>? {
    val manager = PsiDocumentManager.getInstance(project)
    // The IDE commits edits asynchronously. Never force a commit from a UI callback.
    if (!manager.isCommitted(document)) return null
    val psi = manager.getPsiFile(document) ?: return emptyList()
    val ranges = mutableListOf<Range>()
    fun position(offset: Int): Position {
        val line = document.getLineNumber(offset)
        return Position(line, offset - document.getLineStartOffset(line))
    }
    CommentRangeProvider.EP_NAME.extensionList.firstNotNullOfOrNull {
        it.commentRanges(project, psi.virtualFile, document.charsSequence)
    }?.let { comments ->
        return comments.map { Range(position(it.startOffset), position(it.endOffset)) }
    }
    psi.accept(object : PsiRecursiveElementWalkingVisitor() {
        override fun visitElement(element: PsiElement) {
            val range = when {
                element is PsiComment -> element.textRange
                element is PsiLanguageInjectionHost && element.isValidHost -> {
                    val content = element.createLiteralTextEscaper().relevantTextRange
                        .shiftRight(element.textRange.startOffset)
                    // YAML keys and other declaration names are structural text.
                    val isName = generateSequence(element.parent) { it.parent }.any { parent ->
                        (parent as? PsiDeclaredTarget)?.nameIdentifierRange
                            ?.shiftRight(parent.navigationElement.textRange.startOffset)
                            ?.contains(content) == true
                    }
                    content.takeUnless { isName }
                }
                else -> null
            }
            if (range != null && !range.isEmpty && !range.subSequence(document.charsSequence).isBlank()) {
                ranges.add(Range(position(range.startOffset), position(range.endOffset)))
                // A host may contain other hosts or comments; do not send overlapping ranges.
                return
            }
            super.visitElement(element)
        }
    })
    return ranges
}

/** Diff-only files and Air responses are outside the platform's document synchronization. */
internal fun translateSnapshot(
    server: LspServer,
    params: VisibleTranslationParams,
    manuallySynchronized: Boolean,
    languageId: String,
    snapshotIsCurrent: () -> Boolean = { true },
) {
    // Register each externally managed snapshot before requesting its translation.
    if (manuallySynchronized && !snapshotIsCurrent()) return
    server.sendHonnyakuRequest {
        if (manuallySynchronized) {
            val doc = params.textDocument
            it.textDocumentService.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(doc.uri, languageId, doc.version, doc.text)),
            )
        }
        it.translateVisible(params)
    }
}
