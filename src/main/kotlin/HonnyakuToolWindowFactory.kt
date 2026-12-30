package honnyaku

import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.SplitButtonAction
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.editor.ex.EditorEventMulticasterEx
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.CustomHighlighterRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.AsyncProcessIcon
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.LinearGradientPaint
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.HierarchyEvent
import java.awt.geom.Area
import java.awt.geom.Ellipse2D
import java.awt.geom.Rectangle2D
import java.net.URI
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ListCellRenderer
import javax.swing.SwingUtilities
import javax.swing.Timer

internal class TranslationScrollListener(
    private val preview: Editor,
    private val isActive: () -> Boolean,
    private val isSyncing: () -> Boolean,
    private val onPreviewScroll: () -> Unit,
    private val onSourceScroll: (Editor) -> Unit,
) : VisibleAreaListener {
    override fun visibleAreaChanged(event: VisibleAreaEvent) {
        if (!isActive()) return
        if (event.editor === preview) {
            if (!isSyncing() && event.oldRectangle != null && event.oldRectangle != event.newRectangle) onPreviewScroll()
        } else {
            onSourceScroll(event.editor)
        }
    }
}

class HonnyakuToolWindowFactory : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = HonnyakuTranslationPanel(
            project,
            project.service<HonnyakuSettings>().viewModel,
            project.service<HonnyakuSettings>().preferences,
        ) {
            LspServerManager.getInstance(project).stopAndRestartIfNeeded(LanguageServerProvider::class.java)
        }
        toolWindow.setTitleActions(panel.titleActions)
        toolWindow.component.putClientProperty(
            com.intellij.openapi.wm.impl.content.ToolWindowContentUi.DONT_HIDE_TOOLBAR_IN_HEADER, true,
        )
        toolWindow.contentManager.addContent(
            ContentFactory.getInstance().createContent(panel, null, false).apply {
                setDisposer(panel)
            }
        )
        project.service<TranslationSessionController>().syncVisibility()
    }
}

class HonnyakuTranslationPanel(
    private val project: Project,
    private val viewModel: HonnyakuViewModel,
    private val modelSettings: TranslationPreferences,
    private val restartServer: () -> Unit,
) : JPanel(BorderLayout()), Disposable {
    private val unsubscribe: () -> Unit
    private val usageLabel = TokenUsageLabel()
    private val modelSelector = TranslationModelPanel(modelSettings) {
        viewModel.resetRuntimeState()
        restartServer()
    }
    private val viewer = EditorFactory.getInstance().createViewer(
        EditorFactory.getInstance().createDocument(""), project,
    )
    private val loadingDecoration = TranslationLoadingDecoration(viewer)
    private val loadingIcon = AsyncProcessIcon("Translation").apply { suspend() }
    private var translationErrorDetails = ""
    private val loadingLabel = JBLabel().apply {
        putClientProperty("html.disable", true)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(event: java.awt.event.MouseEvent) {
                if (translationErrorDetails.isNotBlank()) {
                    com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(
                        java.awt.datatransfer.StringSelection(translationErrorDetails),
                    )
                }
            }
        })
    }
    private val loadingStatus = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        isVisible = false
        border = JBUI.Borders.emptyBottom(6)
        add(loadingIcon, BorderLayout.WEST)
        add(loadingLabel, BorderLayout.CENTER)
    }
    private var projection = TranslationDocument("", emptyList())
    private var sourceDocument: com.intellij.openapi.editor.Document? = null
    private var displayedUri: String? = null
    private var disposed = false
    private var refreshPending = false
    private var activeLanguage: String? = null
    private var syncingScroll = false
    private var previewScrolledManually = false
    private var markdownAnchor: Pair<com.intellij.openapi.editor.Document, Int>? = null
    private val markdownScroll = project.getService(MarkdownPreviewScroll::class.java)
    private val markdownTimer = Timer(200) {
        if (isShowing) markdownScroll?.update(::onMarkdownScroll) else markdownScroll?.detach()
    }
    private var clearingCache = false
    private val languageControls = TranslationLanguageControls(modelSettings, { refreshSelectedFile() }, {
        com.intellij.openapi.options.ShowSettingsUtil.getInstance().showSettingsDialog(project, HonnyakuConfigurable::class.java)
    }, onInstructions = ::showInstructions, onClearCache = {
        val uri = displayedUri
        val language = activeLanguage
        if (uri != null && language != null && !clearingCache) {
            clearingCache = true
            refreshSelectedFile()
            project.service<TranslationSessionController>().clearTranslationCache(uri, language) {
                clearingCache = false
                refreshSelectedFile()
            }
        }
    })
    val titleActions: List<AnAction> get() = languageControls.actions

    init {
        viewer.contentComponent.accessibleContext.accessibleName = "Translated document"
        viewer.settings.isAdditionalPageAtBottom = true
        add(viewer.component, BorderLayout.CENTER)
        add(JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                JBUI.Borders.empty(6, 10),
            )
            add(OverflowToolbar(JBUI.scale(12)).apply {
                addItem(modelSelector) { modelSelector.overflowMenu() }
                addItem(usageLabel, alignRight = true) {
                    object : DumbAwareAction(usageLabel.text) {
                        override fun getActionUpdateThread() = ActionUpdateThread.EDT
                        override fun update(event: AnActionEvent) {
                            event.presentation.isEnabled = usageLabel.hasSessions
                        }
                        override fun actionPerformed(event: AnActionEvent) {
                            usageLabel.showSessions(this@apply)
                        }
                    }
                }
            }, BorderLayout.CENTER)
            add(loadingStatus, BorderLayout.NORTH)
        }, BorderLayout.SOUTH)
        unsubscribe = viewModel.subscribe { refreshSelectedFile() }
        project.service<TranslationSources>().subscribe(this) { refreshSelectedFile() }
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(PreferredLanguageListener.TOPIC, PreferredLanguageListener { refreshSelectedFile() })
        project.service<TranslationSessionController>().registerPreviewViewport(this) {
            if (disposed || !isShowing || (!previewScrolledManually && markdownAnchor?.first !== sourceDocument &&
                    project.service<TranslationSources>().current?.isResponse != true)) null else {
                visiblePreview()
            }
        }
        EditorFactory.getInstance().eventMulticaster.addVisibleAreaListener(TranslationScrollListener(
            viewer,
            isActive = { !disposed && !project.isDisposed },
            isSyncing = { syncingScroll },
            onPreviewScroll = {
                previewScrolledManually = true
                markdownAnchor = null
                project.service<TranslationSessionController>().queueVisibleTranslation()
            },
            onSourceScroll = ::syncWithEditor,
        ), this)
        viewer.component.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(event: java.awt.event.ComponentEvent) {
                ApplicationManager.getApplication().invokeLater {
                    if (!disposed && !project.isDisposed && !previewScrolledManually) {
                        project.service<TranslationSources>().current?.editor?.let { syncWithEditor(it) }
                    }
                }
            }
        })
        (EditorFactory.getInstance().eventMulticaster as EditorEventMulticasterEx)
            .addPropertyChangeListener({ event ->
                if (event.propertyName == EditorEx.PROP_FONT_SIZE ||
                    event.propertyName == EditorEx.PROP_FONT_SIZE_2D) {
                    ApplicationManager.getApplication().invokeLater {
                        (event.source as? Editor)?.takeIf {
                            !disposed && !project.isDisposed && !it.isDisposed &&
                                it === project.service<TranslationSources>().current?.editor &&
                                project.service<TranslationSources>().current?.document === sourceDocument
                        }?.let(::syncWithEditor)
                    }
                }
            }, this)
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (event.document === sourceDocument) refreshSelectedFile()
            }
        }, this)
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && !isShowing) {
                loadingIcon.suspend()
            }
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) {
                SwingUtilities.invokeLater {
                    if (!disposed && !project.isDisposed) refreshSelectedFile()
                }
            }
        }
        if (markdownScroll != null) markdownTimer.start()
        refreshSelectedFile()
    }

    override fun dispose() {
        disposed = true
        markdownTimer.stop()
        markdownScroll?.detach()
        unsubscribe()
        sourceDocument = null
        loadingDecoration.dispose()
        Disposer.dispose(loadingIcon)
        EditorFactory.getInstance().releaseEditor(viewer)
    }

    private fun refreshSelectedFile() {
        if (refreshPending || disposed || project.isDisposed) return
        refreshPending = true
        // Updating the preview document needs both model locks and a write-safe
        // transaction context; acquiring the lock alone is insufficient.
        ApplicationManager.getApplication().invokeLater({
            refreshPending = false
            WriteIntentReadAction.run { refreshSelectedFileUnderLock() }
        }, com.intellij.openapi.application.ModalityState.nonModal())
    }

    private fun visiblePreview(): TranslationViewport? {
        val source = sourceDocument ?: return null
        val area = viewer.scrollingModel.visibleArea
        if (area.height <= 0 || area.width <= 0) return null
        fun sourceLine(y: Int): Int {
            val offset = viewer.logicalPositionToOffset(viewer.xyToLogicalPosition(Point(area.x, y)))
            return sourceLineAt(offset, source)
        }
        return TranslationViewport(source, sourceLine(area.y), sourceLine(area.y + area.height - 1))
    }

    private fun sourceLineAt(offset: Int, source: com.intellij.openapi.editor.Document): Int =
        source.getLineNumber(projection.sourceOffset(offset).coerceIn(0, source.textLength))

    private fun showInstructions() {
        val uri = displayedUri ?: return
        val viewport = WriteIntentReadAction.compute<TranslationViewport?> {
            val source = sourceDocument ?: return@compute null
            val selection = viewer.selectionModel
            if (selection.hasSelection()) {
                TranslationViewport(source, sourceLineAt(selection.selectionStart, source),
                    sourceLineAt(selection.selectionEnd - 1, source))
            } else visiblePreview()
        }
        val stamp = viewport?.document?.modificationStamp
        val settings = project.service<HonnyakuSettings>()
        val input = JBTextArea(settings.instructions(uri), 4, 42).apply {
            lineWrap = true
            wrapStyleWord = true
            accessibleContext.accessibleName = "Translation instructions"
        }
        object : DialogWrapper(project) {
            init {
                title = "Translation Instructions"
                setOKButtonText("Apply")
                init()
            }

            override fun getPreferredFocusedComponent(): JComponent = input

            override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
                add(JBScrollPane(input), BorderLayout.CENTER)
                add(JBLabel("Applies to this source. Clear the text to remove the instructions."), BorderLayout.SOUTH)
            }

            override fun doOKAction() {
                if (project.service<TranslationSessionController>().applyInstructions(uri, input.text.trim(), viewport, stamp)) {
                    refreshSelectedFile()
                    super.doOKAction()
                }
            }
        }.show()
    }

    private fun refreshSelectedFileUnderLock() {
        if (disposed || project.isDisposed) return
        val uri = viewModel.selectedUri
        usageLabel.updateUsage(viewModel.usage(uri), viewModel.usageSessions(uri))
        modelSelector.updateCatalog(viewModel.modelCatalog)
        modelSelector.updateReasoningEffort(viewModel.reasoningEffort(uri))
        val selectedSource = project.service<TranslationSources>().current
        val matchingSource = selectedSource?.takeIf { uri != null && URI(it.uri).normalize() == URI(uri).normalize() }
        val editor = matchingSource?.editor?.takeUnless { it.isDisposed }
        val file = matchingSource?.file ?: uri?.let {
            runCatching { LocalFileSystem.getInstance().findFileByNioFile(java.nio.file.Path.of(URI(it))) }.getOrNull()
        }
        sourceDocument = matchingSource?.document
            ?: file?.let { FileDocumentManager.getInstance().getDocument(it) }
        if (uri != displayedUri) {
            previewScrolledManually = false
            if (markdownAnchor?.first !== sourceDocument) markdownAnchor = null
            displayedUri = uri
            if (file != null) {
                (viewer as EditorEx).highlighter = EditorHighlighterFactory.getInstance()
                    .createEditorHighlighter(project, file)
            }
        }
        if (editor != null) {
            // An editor's scheme is bound to that editor; sharing it also shares its font cache.
            (viewer as EditorEx).setColorsScheme(viewer.createBoundColorSchemeDelegate(editor.colorsScheme))
            syncFontSize(editor)
            viewer.settings.isUseSoftWraps = editor.settings.isUseSoftWraps
            viewer.settings.isLineNumbersShown = editor.settings.isLineNumbersShown
            viewer.settings.isWhitespacesShown = editor.settings.isWhitespacesShown
            viewer.settings.isRightMarginShown = editor.settings.isRightMarginShown
            viewer.settings.isFoldingOutlineShown = false
        } else if (matchingSource?.isResponse == true) {
            viewer.settings.isUseSoftWraps = true
            viewer.settings.isLineNumbersShown = false
            viewer.settings.isWhitespacesShown = false
            viewer.settings.isRightMarginShown = false
            viewer.settings.isFoldingOutlineShown = false
        }
        val language = matchingSource?.let { modelSettings.previewLanguage(it) }
            ?: modelSettings.previewLanguage(sourceDocument?.text.orEmpty())
        val previousLanguage = activeLanguage
        activeLanguage = language
        languageControls.updateTarget(language)
        if (previousLanguage != null && previousLanguage != language) {
            viewModel.resetRuntimeState()
            restartServer()
        }
        val instructions = uri?.let { project.service<HonnyakuSettings>().instructions(it) }.orEmpty()
        val instructionsKey = instructionKey(instructions)
        languageControls.updateInstructions(matchingSource != null && sourceDocument?.textLength?.let { it > 0 } == true,
            instructions.isNotEmpty())
        projection = translationDocument(sourceDocument?.text.orEmpty(), viewModel.previewTranslations(uri).filter {
            it.targetLanguage == language && it.instructionKey == instructionsKey
        })
        val previewTextChanged = viewer.document.text != projection.text
        updateViewerText(projection.text)
        val source = sourceDocument?.text.orEmpty()
        loadingDecoration.update(viewModel.pendingBlocks(uri, source).map {
            projection.displayOffset(it.start) to projection.displayOffset(it.end)
        })
        val pending = viewModel.pendingCount(uri)
        val blockErrors = viewModel.translation(uri)
            ?.takeIf { it.targetLanguage == language && it.instructionKey == instructionsKey }
            ?.translations.orEmpty().mapNotNull { it.error?.takeIf(String::isNotBlank) }
        val requestError = viewModel.requestFailure(uri)
        val airReadError = if (matchingSource?.isResponse == true)
            project.service<TranslationSources>().airReadFailure else null
        val catalogError = viewModel.modelCatalog?.error
        val errors = (listOfNotNull(requestError, airReadError) + blockErrors + listOfNotNull(catalogError)).distinct()
        val noCompatibleModels = viewModel.modelCatalog?.let { catalog ->
            catalog.error == null && catalog.models.none { it.supportsLow() }
        } == true
        languageControls.updateCacheAction(language, !clearingCache && pending == 0 && source.isNotEmpty() &&
            (requestError != null || blockErrors.isNotEmpty() || catalogError != null ||
                viewModel.history(uri).any { it.targetLanguage == language }))
        val waitingForResponse = matchingSource?.isResponse == true && sourceDocument?.textLength == 0
        val runningServer = if (waitingForResponse || instructions.isNotEmpty()) {
            LspServerManager.getInstance(project).getServersForProvider(LanguageServerProvider::class.java)
                .firstOrNull { it.state == LspServerState.Running }
        } else null
        val needsInstructionSupport = instructions.isNotEmpty() && runningServer != null &&
            !supportsCapability(runningServer.initializeResult?.capabilities?.experimental, "honnyakuTranslationInstructions")
        loadingStatus.isVisible = pending > 0 || errors.isNotEmpty() || waitingForResponse ||
            needsInstructionSupport || noCompatibleModels
        loadingIcon.isVisible = pending > 0
        if (pending > 0 && isShowing) loadingIcon.resume() else loadingIcon.suspend()
        loadingLabel.text = if (pending > 0) "Translating $pending block${if (pending == 1) "" else "s"}…"
            else if (needsInstructionSupport) "Update the Honnyaku server to use translation instructions."
            else if (noCompatibleModels) "Codex reports no models that support low reasoning."
            else if (errors.isNotEmpty()) {
                val action = when {
                    requestError != null -> "Translation request failed"
                    airReadError != null -> "Could not read the Codex response"
                    catalogError != null -> "Could not load translation models"
                    else -> "Translation failed"
                }
                val reason = (requestError ?: airReadError ?: catalogError ?: errors.first())
                    .lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
                "$action: ${reason.take(120)}${if (reason.length > 120) "…" else ""}"
            }
            else if (waitingForResponse) {
                if (runningServer != null &&
                    !supportsCapability(runningServer.initializeResult?.capabilities?.experimental, "honnyakuThreadResponses")) {
                    "Update the Honnyaku server to translate Codex responses."
                } else "Waiting for a Codex response…"
            } else ""
        translationErrorDetails = if (pending > 0) "" else errors.distinct().joinToString("\n")
        loadingLabel.cursor = java.awt.Cursor.getPredefinedCursor(
            if (translationErrorDetails.isNotBlank()) java.awt.Cursor.HAND_CURSOR else java.awt.Cursor.DEFAULT_CURSOR,
        )
        loadingLabel.toolTipText = when {
            pending > 0 -> "Translating…"
            translationErrorDetails.isNotBlank() -> "Click to copy error details"
            else -> null
        }
        if (editor != null && editor.component.isShowing) markdownAnchor = null
        if (!previewScrolledManually) {
            val anchor = markdownAnchor?.takeIf { it.first === sourceDocument }?.second
            if (anchor != null) scrollToMarkdownOffset(anchor)
            else if (editor != null && editor.component.isShowing) syncWithEditor(editor)
        }
        if (matchingSource?.isResponse == true && (previewTextChanged || !previewScrolledManually)) {
            previewScrolledManually = false
            syncWithResponse()
        }
        if (previewScrolledManually) project.service<TranslationSessionController>().queueVisibleTranslation()
    }

    private fun updateViewerText(value: String) {
        val document = viewer.document
        val previous = document.text
        if (previous == value) return
        // Retain the unchanged prefix and suffix so a translation updates only its changed region.
        val prefix = previous.commonPrefixWith(value).length
        val suffix = previous.substring(prefix).commonSuffixWith(value.substring(prefix)).length
        val previousSync = syncingScroll
        syncingScroll = true
        try {
            CommandProcessor.getInstance().runUndoTransparentAction {
                ApplicationManager.getApplication().runWriteAction {
                    document.replaceString(prefix, previous.length - suffix, value.substring(prefix, value.length - suffix))
                }
            }
        } finally {
            syncingScroll = previousSync
        }
    }

    private fun syncWithResponse() {
        syncingScroll = true
        viewer.scrollingModel.disableAnimation()
        try {
            viewer.settings.additionalLinesCount = 0
            val bottom = viewer.offsetToXY(viewer.document.textLength).y + viewer.lineHeight
            viewer.scrollingModel.scrollVertically((bottom - viewer.scrollingModel.visibleArea.height).coerceAtLeast(0))
        } finally {
            viewer.scrollingModel.enableAnimation()
            syncingScroll = false
        }
        project.service<TranslationSessionController>().queueVisibleTranslation()
    }

    private fun onMarkdownScroll(editor: Editor, offset: Int) {
        ApplicationManager.getApplication().invokeLater {
            if (disposed || project.isDisposed || !isShowing || editor.isDisposed || editor.component.isShowing) return@invokeLater
            WriteIntentReadAction.run {
                val source = project.service<TranslationSources>().current
                if (source?.editor !== editor) return@run
                previewScrolledManually = false
                markdownAnchor = source.document to offset
                if (source.document !== sourceDocument) {
                    viewModel.selectedUri = source.uri
                    refreshSelectedFile()
                } else {
                    scrollToMarkdownOffset(offset)
                }
                project.service<TranslationSessionController>().queueVisibleTranslation()
            }
        }
    }

    private fun scrollToMarkdownOffset(offset: Int) {
        val source = sourceDocument ?: return
        val target = projection.displayOffset(offset.coerceIn(0, source.textLength))
        syncingScroll = true
        viewer.scrollingModel.disableAnimation()
        try {
            viewer.settings.additionalLinesCount = viewer.scrollingModel.visibleArea.height / viewer.lineHeight.coerceAtLeast(1) + 1
            viewer.scrollingModel.scrollVertically(viewer.offsetToXY(target.coerceIn(0, viewer.document.textLength)).y)
        } finally {
            viewer.scrollingModel.enableAnimation()
            syncingScroll = false
        }
    }

    private fun syncWithEditor(editor: Editor) {
        if (disposed || project.isDisposed || editor.isDisposed || !isShowing || !editor.component.isShowing) return
        if (!ApplicationManager.getApplication().isReadAccessAllowed) {
            ApplicationManager.getApplication().invokeLater {
                WriteIntentReadAction.run { syncWithEditor(editor) }
            }
            return
        }
        val source = project.service<TranslationSources>().current ?: return
        if (editor !== source.editor) return
        markdownAnchor = null
        previewScrolledManually = false
        if (source.document !== sourceDocument) {
            // A scroll can arrive after the editor selection changes and before the preview refreshes.
            viewModel.selectedUri = source.uri
            refreshSelectedFile()
            return
        }
        syncFontSize(editor)
        // Match the line at the preview viewport's physical top, including variable-height headers.
        val sourceY = SwingUtilities.convertPoint(
            viewer.contentComponent, Point(0, viewer.scrollingModel.visibleArea.y), editor.contentComponent,
        ).y
        val offset = editor.logicalPositionToOffset(editor.xyToLogicalPosition(Point(0, sourceY)))
        val line = editor.document.getLineNumber(offset)
        // Anchor to the logical line, not a character column: translations wrap at
        // different columns and can occupy a different number of visual rows.
        val sourceOffset = source.sourceOffset(editor.document.getLineStartOffset(line))
        val target = projection.displayOffset(sourceOffset).coerceIn(0, viewer.document.textLength)
        val targetLine = viewer.document.getLineNumber(target)
        val y = translatedScrollY(sourceY, editor.lineBounds(line), viewer.lineBounds(targetLine))
        viewer.scrollingModel.disableAnimation()
        syncingScroll = true
        try {
            // Allow short documents to align with the source editor below its header.
            viewer.settings.additionalLinesCount =
                viewer.scrollingModel.visibleArea.height / viewer.lineHeight.coerceAtLeast(1) + 1
            viewer.scrollingModel.scrollVertically(y.coerceAtLeast(0))
        } finally {
            syncingScroll = false
            viewer.scrollingModel.enableAnimation()
        }
    }

    private fun syncFontSize(editor: Editor) {
        val fontSize = editor.colorsScheme.editorFontSize2D
        // The delegated size can change before the preview's cached rendering font does.
        if (viewer.colorsScheme.getFont(EditorFontType.PLAIN).size2D != fontSize) {
            (viewer as EditorEx).setFontSize(fontSize)
        }
    }
}

/** Actual laid-out bounds include soft wraps, without modifying either document. */
private fun Editor.lineBounds(line: Int): IntRange {
    val top = offsetToXY(document.getLineStartOffset(line)).y
    val bottom = offsetToXY(document.getLineEndOffset(line)).y + lineHeight
    return top until bottom.coerceAtLeast(top + 1)
}

internal fun translatedScrollY(sourceY: Int, source: IntRange, target: IntRange): Int {
    val sourceHeight = (source.last - source.first + 1).coerceAtLeast(1)
    val targetHeight = (target.last - target.first + 1).coerceAtLeast(1)
    val withinLine = sourceY - source.first
    // Outside the document (or above it due to a header), retain the extra space
    // rather than stretching it by the wrapping ratio of the first/last line.
    return when {
        withinLine < 0 -> target.first + withinLine
        withinLine >= sourceHeight -> target.last + 1 + withinLine - sourceHeight
        else -> target.first + (withinLine.toLong() * targetHeight / sourceHeight).toInt()
    }
}

internal data class TranslationLanguage(val code: String, val nativeName: String) {
    val displayCode: String get() = code.uppercase(java.util.Locale.ROOT)
    val label: String get() = "$nativeName ($displayCode)"
}

internal val translationLanguageOptions = listOf(
    TranslationLanguage("ar", "العربية"),
    TranslationLanguage("de", "Deutsch"),
    TranslationLanguage("en", "English"),
    TranslationLanguage("es", "Español"),
    TranslationLanguage("fr", "Français"),
    TranslationLanguage("it", "Italiano"),
    TranslationLanguage("ja", "日本語"),
    TranslationLanguage("ko", "한국어"),
    TranslationLanguage("pt", "Português"),
    TranslationLanguage("ru", "Русский"),
    TranslationLanguage("zh-Hans", "简体中文"),
    TranslationLanguage("zh-Hant", "繁體中文"),
)
internal val translationLanguages = translationLanguageOptions.map { it.code }.toTypedArray()
internal fun languageOption(value: String?) = translationLanguageOptions.find { it.code == value }
internal fun languageLabel(value: String?) = languageOption(value)?.label ?: value.orEmpty()

/** Script detection deliberately falls back to English for ambiguous Latin text. */
internal fun automaticTargetLanguage(source: String, preferred: String): String {
    val scripts = source.codePoints().toArray().map { Character.UnicodeScript.of(it) }
    val candidates = listOf(
        "ja" to scripts.count { it == Character.UnicodeScript.HIRAGANA || it == Character.UnicodeScript.KATAKANA },
        "ko" to scripts.count { it == Character.UnicodeScript.HANGUL },
        "zh-Hans" to scripts.count { it == Character.UnicodeScript.HAN },
        "ru" to scripts.count { it == Character.UnicodeScript.CYRILLIC },
        "ar" to scripts.count { it == Character.UnicodeScript.ARABIC },
    )
    // Kanji in Japanese should not turn a Japanese author's document into a Chinese target.
    val japanese = candidates.first().second > 0
    return candidates.filter { it.first != preferred && it.second > 0 && !(japanese && it.first == "zh-Hans") }
        .maxByOrNull { it.second }?.first ?: "en"
}

internal fun TranslationPreferences.resolvedTarget(source: String, targetLanguage: String = this.targetLanguage): String =
    when (targetLanguage) {
        "Auto" -> automaticTargetLanguage(source, preferredLanguage)
        "Preferred" -> preferredLanguage
        else -> targetLanguage
    }

internal fun TranslationPreferences.previewLanguage(source: String): String =
    resolvedTarget(source)

/** Native title-bar actions keep translation controls outside the document viewport. */
internal class TranslationLanguageControls(
    private val settings: TranslationPreferences,
    private val onChange: () -> Unit,
    onSettings: () -> Unit,
    onClearCache: () -> Unit = {},
    onInstructions: () -> Unit = {},
) {
    private var automaticLanguage = "en"
    private var canClearCache = false
    private var cacheLanguage = ""
    private var canSetInstructions = false
    private var hasInstructions = false
    private val target = object : com.intellij.openapi.actionSystem.ex.ComboBoxAction(), DumbAware {
        init { isSmallVariant = true }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(event: AnActionEvent) {
            event.presentation.isEnabled = settings.hasSource()
            event.presentation.text = targetLabel(settings.targetLanguage, compact = true)
            event.presentation.description = "Translation target: ${targetLabel(settings.targetLanguage, compact = false)}"
        }
        override fun createPopupActionGroup(button: JComponent) = selectionMenu(
            "Target language",
            (listOf("Auto", "Preferred") + translationLanguages.filter { it != settings.preferredLanguage })
                .map { it to targetLabel(it, compact = false) },
            selected = { settings.targetLanguage },
        ) { language ->
            if (settings.targetLanguage != language) {
                settings.targetLanguage = language
                onChange()
            }
        }
    }
    private val refreshIcon = AllIcons.Actions.Refresh
    private val instructionsBadge = JBColor.namedColor("Actions.Green", JBColor(0x59A869, 0x6AAB73))
    private val refreshWithInstructionsIcon = InstructionsBadgeIcon(refreshIcon, instructionsBadge)
    private val disabledRefreshIcon = IconLoader.getDisabledIcon(refreshIcon)
    private val disabledRefreshWithInstructionsIcon = InstructionsBadgeIcon(disabledRefreshIcon, instructionsBadge)

    private val clearCache = object : DumbAwareAction("Retranslate", "Retranslate", refreshIcon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(event: AnActionEvent) {
            event.presentation.isEnabled = canClearCache
            event.presentation.icon = if (hasInstructions) refreshWithInstructionsIcon else refreshIcon
            event.presentation.description = if (hasInstructions) "Retranslate in $cacheLanguage with instructions"
                else "Retranslate in $cacheLanguage"
        }
        override fun actionPerformed(event: AnActionEvent) {
            if (canClearCache) onClearCache()
        }
    }
    private val editInstructions = object : DumbAwareAction("Retranslate with Instructions…") {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(event: AnActionEvent) {
            event.presentation.isEnabled = canSetInstructions || hasInstructions
            event.presentation.text = if (hasInstructions) "Edit Translation Instructions…" else "Retranslate with Instructions…"
        }
        override fun actionPerformed(event: AnActionEvent) {
            if (canSetInstructions || hasInstructions) onInstructions()
        }
    }
    private val retranslate = object : SplitButtonAction(DefaultActionGroup(clearCache, editInstructions)), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun getMainAction(event: AnActionEvent): AnAction = clearCache
        override fun useDynamicSplitButton() = false
        override fun update(event: AnActionEvent) {
            super.update(event)
            // The menu remains available for untranslated documents.
            event.presentation.isEnabled = canClearCache || canSetInstructions || hasInstructions
            if (!canClearCache) {
                event.presentation.icon = if (hasInstructions) disabledRefreshWithInstructionsIcon else disabledRefreshIcon
                event.presentation.description = if (hasInstructions) "Translation instructions are active" else "Retranslate"
            }
        }
    }
    val actions: List<AnAction> = listOf(target, retranslate,
        object : DumbAwareAction("Honnyaku settings", "Honnyaku settings", com.intellij.icons.AllIcons.General.Settings) {
            override fun actionPerformed(event: AnActionEvent) = onSettings()
        },
    )

    private fun targetLabel(language: String?, compact: Boolean): String = when (language) {
        "Auto" -> "Auto (${languageOption(automaticLanguage)?.displayCode ?: automaticLanguage})"
        "Preferred" -> "Preferred (${languageOption(settings.preferredLanguage)?.displayCode})"
        else -> if (compact) languageOption(language)?.displayCode ?: language.orEmpty() else languageLabel(language)
    }

    fun updateCacheAction(language: String, enabled: Boolean) {
        canClearCache = enabled
        cacheLanguage = language
    }

    fun updateInstructions(enabled: Boolean, active: Boolean) {
        canSetInstructions = enabled
        hasInstructions = active
    }

    fun updateTarget(language: String) {
        if (settings.targetLanguage == "Auto") automaticLanguage = language
    }
}

private class InstructionsBadgeIcon(private val base: Icon, private val color: Color) : Icon {
    override fun getIconWidth() = base.iconWidth
    override fun getIconHeight() = base.iconHeight

    override fun paintIcon(component: Component?, graphics: Graphics, x: Int, y: Int) {
        val width = iconWidth.toDouble()
        val height = iconHeight.toDouble()
        val centerX = x + width * 0.825
        val centerY = y + height * 0.175
        val size = minOf(width, height)
        val radius = size * 0.175
        val cutoutRadius = radius + size * 0.075
        val iconArea = Area(Rectangle2D.Double(x.toDouble(), y.toDouble(), width, height))
        iconArea.subtract(Ellipse2D.Double(
            centerX - cutoutRadius, centerY - cutoutRadius, cutoutRadius * 2, cutoutRadius * 2,
        ).let(::Area))

        val baseGraphics = graphics.create() as Graphics2D
        try {
            baseGraphics.clip(iconArea)
            base.paintIcon(component, baseGraphics, x, y)
        } finally {
            baseGraphics.dispose()
        }

        val badgeGraphics = graphics.create() as Graphics2D
        try {
            badgeGraphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            badgeGraphics.color = color
            badgeGraphics.fill(Ellipse2D.Double(centerX - radius, centerY - radius, radius * 2, radius * 2))
        } finally {
            badgeGraphics.dispose()
        }
    }
}

internal class TranslationModelPanel(
    private val settings: TranslationPreferences,
    private val onChange: () -> Unit,
) : JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)) {
    private var catalog: TranslationModelCatalog? = null
    private var reasoningEffort: String? = null
    private var updating = false
    private val selector = ComboBox(arrayOf(settings.model)).apply { isEnabled = false }

    init {
        val standardRenderer = selector.renderer
        selector.renderer = ListCellRenderer { list, model, index, selected, focused ->
            val available = availableModel(model)
            val name = available?.label() ?: when {
                catalog == null -> "Loading models…"
                catalog?.error != null -> "Models unavailable"
                !model.isNullOrEmpty() -> "Unavailable: $model"
                else -> "No models support low reasoning"
            }
            val effort = if (model == settings.model) reasoningEffort ?: available?.let { "low" }
                else available?.let { "low" }
            val label = if (index == -1) effort?.let { "$name · $it" } ?: name else name
            standardRenderer.getListCellRendererComponent(list, name, index, selected, focused).also {
                if (it is JLabel) it.text = label
            }
        }
        selector.addActionListener {
            if (!updating) {
                val model = selector.selectedItem?.toString().orEmpty()
                if (model != settings.model && availableModel(model) != null) {
                    settings.model = model
                    reasoningEffort = null
                    refreshPresentation()
                    onChange()
                }
            }
        }
        add(selector)
        refreshPresentation()
    }

    private fun availableModel(id: String?): AvailableTranslationModel? =
        catalog?.models?.firstOrNull { it.model == id && it.supportsLow() }

    fun updateCatalog(value: TranslationModelCatalog?) {
        if (catalog == value) return
        catalog = value
        val models = if (value?.error == null) {
            value?.models.orEmpty().filter { it.supportsLow() && it.model.isNotBlank() }.distinctBy { it.model }
        } else emptyList()
        val previous = settings.model
        val selected = if (models.isEmpty() || models.any { it.model == previous }) previous
            else (models.firstOrNull { it.isDefault } ?: models.first()).model
        updating = true
        try {
            selector.removeAllItems()
            models.forEach { selector.addItem(it.model) }
            if (selected.isNotEmpty() && models.none { it.model == selected }) selector.addItem(selected)
            if (selector.itemCount == 0) selector.addItem("")
            selector.selectedItem = selected
            selector.isEnabled = models.isNotEmpty()
            settings.model = selected
            if (selected != previous) reasoningEffort = null
        } finally { updating = false }
        refreshPresentation()
        if (selected != previous) onChange()
    }

    fun updateReasoningEffort(effort: String?) {
        reasoningEffort = effort?.takeIf { it.isNotBlank() }
        refreshPresentation()
    }

    fun overflowMenu() = selectionMenu(
        "Model: ${availableModel(settings.model)?.label() ?: settings.model}",
        (0 until selector.itemCount).map { selector.getItemAt(it).let { id ->
            id to (availableModel(id)?.label() ?: "Models unavailable")
        } },
        selected = { settings.model }, enabled = selector.isEnabled,
    ) { selector.selectedItem = it }

    private fun refreshPresentation() {
        selector.prototypeDisplayValue = null
        selector.prototypeDisplayValue = (0 until selector.itemCount).map { selector.getItemAt(it) }
            .maxByOrNull { availableModel(it)?.label()?.length ?: it.length }
        selector.toolTipText = catalog?.error ?: when {
            reasoningEffort != null -> "Reasoning: $reasoningEffort"
            availableModel(settings.model) != null -> "Reasoning: low"
            catalog == null -> "Loading models…"
            else -> "Select a model supporting low reasoning"
        }
        selector.accessibleContext.accessibleName = "Translation model: ${availableModel(settings.model)?.label() ?: settings.model}"
        selector.revalidate()
        selector.repaint()
    }
}

internal class TokenUsageLabel : JBLabel() {
    private var sessions: List<TranslationUsageSession> = emptyList()
    val hasSessions: Boolean get() = sessions.isNotEmpty()
    private var hovered = false
    init {
        foreground = JBColor.GRAY
        font = JBUI.Fonts.smallFont()
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseEntered(event: java.awt.event.MouseEvent) {
                hovered = true
                updateInteraction()
            }

            override fun mouseExited(event: java.awt.event.MouseEvent) {
                hovered = false
                updateInteraction()
            }

            override fun mouseClicked(event: java.awt.event.MouseEvent) {
                if (sessions.isEmpty()) return
                showSessions(this@TokenUsageLabel)
            }
        })
        updateUsage(null)
    }

    fun showSessions(anchor: javax.swing.JComponent) {
        val snapshot = sessions
        if (snapshot.isEmpty()) return
        val model = object : javax.swing.table.AbstractTableModel() {
            private val columns = listOf("Started", "Target", "Model", "Input", "Cached input", "Output", "Total")
            var rows: List<Array<Any>> = emptyList()
                set(value) {
                    field = value
                    fireTableDataChanged()
                }
            override fun getColumnCount() = columns.size
            override fun getColumnName(column: Int) = columns[column]
            override fun getRowCount() = rows.size
            override fun getValueAt(row: Int, column: Int): Any = rows[row][column]
        }
        val table = com.intellij.ui.table.JBTable(model)
        table.emptyText.text = "Loading sessions…"
        val numberRenderer = javax.swing.table.DefaultTableCellRenderer().apply {
            horizontalAlignment = javax.swing.SwingConstants.RIGHT
        }
        for (column in 3..6) {
            table.columnModel.getColumn(column).cellRenderer = numberRenderer
        }
        val headerRenderer = table.tableHeader.defaultRenderer
        table.tableHeader.defaultRenderer = javax.swing.table.TableCellRenderer { owner, value, selected, focused, row, column ->
            headerRenderer.getTableCellRendererComponent(owner, value, selected, focused, row, column).also { component ->
                (component as? javax.swing.JLabel)?.horizontalAlignment =
                    if (owner.convertColumnIndexToModel(column) >= 3) javax.swing.SwingConstants.RIGHT else javax.swing.SwingConstants.LEFT
            }
        }
        val content = com.intellij.ui.components.JBScrollPane(table).apply {
            preferredSize = JBUI.size(850, 240)
        }
        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(content, table).setTitle("Translation sessions")
            .setResizable(true).setMovable(true).setRequestFocus(true).createPopup()
        popup.showUnderneathOf(anchor)
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val dateFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(java.time.ZoneId.systemDefault())
            val rows = snapshot.sortedByDescending { it.startedAt }.map { session ->
                val usage = session.usage
                arrayOf<Any>(dateFormat.format(java.time.Instant.ofEpochMilli(session.startedAt)),
                    languageOption(session.targetLanguage)?.displayCode ?: "—",
                    session.model.ifBlank { "Default" },
                    usage.inputTokens, usage.cachedInputTokens, usage.outputTokens, usage.totalTokens)
            }
            SwingUtilities.invokeLater {
                if (!popup.isDisposed) model.rows = rows
            }
        }
    }

    fun updateUsage(usage: TranslationTokenUsage?, sessions: List<TranslationUsageSession> = emptyList()) {
        this.sessions = sessions
        text = "Total: ${usage?.summary() ?: "— tokens"}"
        toolTipText = usage?.let { "${sessions.size} sessions · Click for details" } ?: "No token usage yet"
        getAccessibleContext().accessibleName = "Total token usage: ${usage?.summary() ?: "unavailable"}"
        updateInteraction()
    }

    private fun updateInteraction() {
        val clickable = sessions.isNotEmpty()
        val highlighted = clickable && hovered
        foreground = if (highlighted) JBUI.CurrentTheme.Label.foreground() else JBColor.GRAY
        cursor = java.awt.Cursor.getPredefinedCursor(
            if (clickable) java.awt.Cursor.HAND_CURSOR else java.awt.Cursor.DEFAULT_CURSOR,
        )
    }
}

/** Paint behind the existing text; loading never changes document contents or line heights. */
internal class TranslationLoadingDecoration(private val editor: Editor) : Disposable {
    private val highlighters = mutableListOf<RangeHighlighter>()
    private val timer = Timer(40) { editor.contentComponent.repaint() }
    private val hierarchyListener = java.awt.event.HierarchyListener { event ->
        if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) updateAnimation()
    }
    private val renderer = object : CustomHighlighterRenderer {
        override fun paint(editor: Editor, highlighter: RangeHighlighter, graphics: Graphics) {
            if (!highlighter.isValid) return
            val visible = editor.scrollingModel.visibleArea
            val top = editor.offsetToXY(highlighter.startOffset).y.coerceAtLeast(visible.y)
            val bottom = (editor.offsetToXY(highlighter.endOffset).y + editor.lineHeight)
                .coerceAtMost(visible.y + visible.height)
            if (bottom <= top || visible.width <= 0) return
            val tint = JBColor(Color(85, 130, 210), Color(120, 165, 235))
            val g = graphics.create() as Graphics2D
            try {
                g.color = Color(tint.red, tint.green, tint.blue, 22)
                g.fillRect(visible.x, top, visible.width, bottom - top)
                val band = (visible.width / 2).coerceAtLeast(1)
                val phase = Math.floorMod(System.nanoTime(), 1_600_000_000L).toFloat() / 1_600_000_000L
                val x = visible.x + phase * (visible.width + band) - band
                val clear = Color(tint.red, tint.green, tint.blue, 0)
                g.paint = LinearGradientPaint(x, 0f, x + band, 0f,
                    floatArrayOf(0f, 0.5f, 1f), arrayOf(clear, Color(tint.red, tint.green, tint.blue, 48), clear))
                g.fillRect(visible.x, top, visible.width, bottom - top)
            } finally { g.dispose() }
        }
    }

    init { editor.contentComponent.addHierarchyListener(hierarchyListener) }

    fun update(ranges: List<Pair<Int, Int>>) {
        highlighters.forEach { editor.markupModel.removeHighlighter(it) }
        highlighters.clear()
        ranges.forEach { (start, end) ->
            if (end > start) {
                highlighters.add(editor.markupModel.addRangeHighlighter(start, end,
                    HighlighterLayer.ADDITIONAL_SYNTAX, null, HighlighterTargetArea.EXACT_RANGE).apply {
                    customRenderer = renderer
                    setErrorStripeMarkColor(JBColor.BLUE)
                    errorStripeTooltip = "Waiting for translation"
                })
            }
        }
        updateAnimation()
        editor.contentComponent.repaint()
    }

    private fun updateAnimation() {
        if (highlighters.isNotEmpty() && editor.contentComponent.isShowing) timer.start() else timer.stop()
    }

    override fun dispose() {
        timer.stop()
        editor.contentComponent.removeHierarchyListener(hierarchyListener)
        highlighters.forEach { editor.markupModel.removeHighlighter(it) }
        highlighters.clear()
    }
}

/** Keep controls on one row; controls on the right move into the overflow menu first. */
internal class OverflowToolbar(private val gap: Int = JBUI.scale(6)) : JPanel() {
    private data class Item(val component: JComponent, val alignRight: Boolean, val menu: () -> AnAction)
    private val items = mutableListOf<Item>()
    private val overflow = JButton(com.intellij.icons.AllIcons.Actions.More).apply {
        toolTipText = "More"
        preferredSize = JBUI.size(24, 24)
        margin = JBUI.emptyInsets()
        isOpaque = false
        isContentAreaFilled = false
        isBorderPainted = false
        accessibleContext.accessibleName = "More actions"
        isVisible = false
        addActionListener {
            JBPopupFactory.getInstance().createActionGroupPopup(
                null, overflowGroup(), DataManager.getInstance().getDataContext(this@OverflowToolbar),
                JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true,
            ).showUnderneathOf(this)
        }
    }

    init {
        isOpaque = false
        add(overflow)
        layout = object : LayoutManager {
            override fun addLayoutComponent(name: String?, component: java.awt.Component?) = Unit
            override fun removeLayoutComponent(component: java.awt.Component?) = Unit
            override fun preferredLayoutSize(parent: Container): Dimension = Dimension(
                items.sumOf { it.component.preferredSize.width } + gap * (items.size - 1).coerceAtLeast(0) +
                    insets.left + insets.right,
                rowHeight() + insets.top + insets.bottom,
            )
            override fun minimumLayoutSize(parent: Container) = Dimension(
                overflow.preferredSize.width + insets.left + insets.right,
                rowHeight() + insets.top + insets.bottom,
            )

            override fun layoutContainer(parent: Container) {
                val available = (width - insets.left - insets.right).coerceAtLeast(0)
                val visible = items.toMutableList()
                fun requiredWidth() = visible.sumOf { it.component.preferredSize.width } +
                    gap * (visible.size - 1).coerceAtLeast(0) +
                    if (visible.size < items.size) overflow.preferredSize.width +
                        (if (visible.isEmpty()) 0 else gap) else 0
                for (item in items.asReversed()) {
                    if (requiredWidth() <= available) break
                    visible.remove(item)
                }
                overflow.isVisible = visible.size < items.size
                var x = insets.left
                val height = (height - insets.top - insets.bottom).coerceAtLeast(0)
                for (item in items) {
                    val component = item.component
                    val show = item in visible
                    // Don't strand keyboard focus on a control that just moved into the menu.
                    if (!show && component.isVisible &&
                        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.let {
                            javax.swing.SwingUtilities.isDescendingFrom(it, component)
                        } == true) overflow.requestFocusInWindow()
                    component.isVisible = show
                    if (show) {
                        val size = component.preferredSize
                        if (item.alignRight) x = width - insets.right - size.width -
                            (if (overflow.isVisible) overflow.preferredSize.width + gap else 0)
                        component.setBounds(x, insets.top + (height - size.height).coerceAtLeast(0) / 2,
                            size.width, size.height.coerceAtMost(height))
                        x += size.width + gap
                    }
                }
                if (overflow.isVisible) overflow.setBounds(
                    (width - insets.right - overflow.preferredSize.width).coerceAtLeast(insets.left),
                    insets.top, overflow.preferredSize.width.coerceAtMost(available), height,
                )
            }
        }
    }

    private fun rowHeight() = (items.map { it.component.preferredSize.height } + overflow.preferredSize.height).max()

    fun addItem(component: JComponent, alignRight: Boolean = false, menu: () -> AnAction) {
        items.add(Item(component, alignRight, menu))
        add(component)
    }

    internal fun overflowGroup() = DefaultActionGroup().apply {
        items.filter { !it.component.isVisible }.forEach { add(it.menu()) }
    }
}

/** Menu choices use the same selection callback as their inline control. */
internal fun selectionMenu(
    title: String,
    choices: List<Pair<String, String>>,
    selected: () -> String?,
    enabled: Boolean = true,
    choicesEnabled: Boolean = enabled,
    select: (String) -> Unit,
): DefaultActionGroup = object : DefaultActionGroup(title, true), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(event: AnActionEvent) { event.presentation.isEnabled = enabled }
}.apply {
    choices.forEach { (value, label) ->
        add(object : ToggleAction(label), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(event: AnActionEvent) {
                super.update(event)
                event.presentation.isEnabled = choicesEnabled
            }
            override fun isSelected(event: AnActionEvent) = value == selected()
            override fun setSelected(event: AnActionEvent, state: Boolean) { if (state) select(value) }
        })
    }
}
