package honnyaku

import com.google.gson.Gson
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat

fun interface PreferredLanguageListener {
    fun preferredLanguageChanged()

    companion object {
        @JvmField
        val TOPIC = Topic.create("Honnyaku preferred language changed", PreferredLanguageListener::class.java)
    }
}

@Service(Service.Level.APP)
class HonnyakuPreferences {
    internal var shared = SharedTranslationConfig.default()
    data class SettingsState(
        var model: String = "",
        var preferredLanguage: String = "ja",
        var targetLanguage: String = "Auto",
    )
    private val settingsState = SettingsState()
    val state: SettingsState
        get() = settingsState.also(shared::readInto)

    internal fun updateShared(key: String, value: String) = shared.update(key, value)

    fun updatePreferredLanguage(language: String) {
        if (state.preferredLanguage == language) return
        settingsState.preferredLanguage = language
        updateShared("preferredLanguage", language)
        notifyLanguageChanged()
    }

    fun updateDefaultTargetLanguage(language: String) {
        if (state.targetLanguage == language) return
        settingsState.targetLanguage = language
        updateShared("targetLanguage", language)
        notifyLanguageChanged()
    }

    private fun notifyLanguageChanged() {
        ApplicationManager.getApplication().messageBus.syncPublisher(PreferredLanguageListener.TOPIC)
            .preferredLanguageChanged()
    }
}

private const val AUTO_TARGET_PREFIX = "auto:"

internal fun isAutomaticTarget(value: String?): Boolean =
    value?.startsWith(AUTO_TARGET_PREFIX) == true && languageOption(value.removePrefix(AUTO_TARGET_PREFIX)) != null

/** Combines IDE-wide preferences with the current project's language choices. */
class TranslationPreferences(
    private val global: HonnyakuPreferences.SettingsState,
    private val local: HonnyakuSettings.SettingsState,
    private val onGlobalChange: (String, String) -> Unit = { _, _ -> },
    private val sourceUri: () -> String? = { null },
) {
    var model: String
        get() = global.model
        set(value) {
            if (global.model == value) return
            global.model = value
            onGlobalChange("model", value)
        }
    var preferredLanguage: String
        get() = global.preferredLanguage.takeIf { languageOption(it) != null } ?: "ja"
        set(value) {
            if (global.preferredLanguage == value) return
            global.preferredLanguage = value
            onGlobalChange("preferredLanguage", value)
        }
    var targetLanguage: String
        get() = targetLanguage(sourceUri())
        set(value) {
            val key = sourceUri()?.let(::translationSourceKey) ?: return
            local.targetLanguages = local.targetLanguages + (key to value)
            local.defaultTargetLanguage = value
        }

    internal fun targetLanguage(uri: String?): String =
        uri?.let { local.targetLanguages[translationSourceKey(it)] }
            ?.takeIf(::isSharedTarget)
            ?: local.defaultTargetLanguage.takeIf(::isSharedTarget)
            ?: global.targetLanguage.takeIf(::isSharedTarget)
            ?: "Auto"

    internal fun resolvedTarget(uri: String? = sourceUri()): String =
        when (val target = targetLanguage(uri)) {
            "Auto" -> AUTO_TARGET_PREFIX + preferredLanguage
            "Preferred" -> preferredLanguage
            else -> target
        }

    internal fun hasSource(): Boolean = sourceUri() != null
}

/** Project session state and project-specific language choices. */
@Service(Service.Level.PROJECT)
@State(name = "HonnyakuProjectPreferences", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class HonnyakuSettings(private val project: Project) : PersistentStateComponent<HonnyakuSettings.SettingsState>, Disposable {
    data class SettingsState(
        var targetLanguages: Map<String, String> = emptyMap(),
        var translationInstructions: Map<String, String> = emptyMap(),
    ) {
        var defaultTargetLanguage: String = ""
    }
    private var settingsState = SettingsState()
    override fun getState(): SettingsState = settingsState
    override fun loadState(state: SettingsState) {
        settingsState = state
        viewModel.discardOutdatedInstructions(::matchesInstructions)
    }

    val preferences: TranslationPreferences
        get() {
            val global = service<HonnyakuPreferences>()
            return TranslationPreferences(global.state, settingsState, global::updateShared, ::selectedFileUri)
        }

    internal fun instructions(uri: String): String =
        settingsState.translationInstructions[translationSourceKey(uri)].orEmpty()

    internal fun saveInstructions(uri: String, instructions: String) {
        if (instructions(uri) == instructions) return
        val key = translationSourceKey(uri)
        settingsState.translationInstructions = if (instructions.isBlank()) settingsState.translationInstructions - key
            else settingsState.translationInstructions + (key to instructions)
        viewModel.clearTranslationCache(uri)
    }

    internal fun matchesInstructions(update: TranslationUpdate): Boolean =
        update.instructionKey == instructionKey(instructions(update.uri))

    private val cache = project.service<CachedTranslations>()
    private val history = project.service<TranslationHistory>()
    val viewModel = HonnyakuViewModel(
        cache.read(),
        cache::save,
        history.readUsage(),
        history::saveUsage,
    ).apply { selectedFileUri()?.let { selectedUri = it } }

    init {
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    selectedFileUri()?.let { viewModel.selectedUri = it }
                }
            })
    }

    private fun selectedFileUri(): String? = project.service<TranslationSources>().current
        ?.takeIf { isTranslationFile(it.file) }?.uri

    override fun dispose() { viewModel.dispose() }
}

private fun translationSourceKey(uri: String): String {
    val source = URI(uri).normalize()
    return URI(source.scheme, source.authority, source.path, source.query, source.fragment).toASCIIString()
}

internal fun instructionKey(instructions: String): String? = instructions.takeIf { it.isNotEmpty() }?.let {
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
}

internal fun translationModelOptions(model: String): Map<String, String> =
    model.trim().takeIf { it.isNotEmpty() }?.let { mapOf("model" to it) } ?: emptyMap()

@Service(Service.Level.PROJECT)
@State(name = "HonnyakuCachedTranslations", storages = [Storage(StoragePathMacros.CACHE_FILE)])
class CachedTranslations : PersistentStateComponent<CachedTranslations.CacheState> {
    data class CacheState(var results: String = "[]")

    private val gson = Gson()
    @Volatile private var cacheState = CacheState()

    override fun getState() = cacheState
    override fun loadState(state: CacheState) { cacheState = state }

    fun save(results: List<TranslationUpdate>) {
        val newestFirst = mutableListOf<String>()
        var remainingBytes = MAX_JSON_BYTES - 2 // Array brackets.
        for (result in results.asReversed()) {
            val json = gson.toJson(result)
            val resultBytes = json.toByteArray().size
            if (resultBytes > MAX_JSON_BYTES - 2) continue
            val bytes = resultBytes + if (newestFirst.isEmpty()) 0 else 1
            if (bytes > remainingBytes) break
            newestFirst.add(json)
            remainingBytes -= bytes
        }
        cacheState = CacheState(newestFirst.asReversed().joinToString(",", "[", "]"))
    }

    fun read(): List<TranslationUpdate> = runCatching {
        gson.fromJson(cacheState.results, Array<TranslationUpdate>::class.java)
            ?.filter { update ->
                languageOption(update.targetLanguage) != null ||
                    (isAutomaticTarget(update.targetLanguage) && (update.resolvedTargetLanguage == "en" ||
                        update.resolvedTargetLanguage == update.targetLanguage.removePrefix(AUTO_TARGET_PREFIX)))
            }.orEmpty()
    }.getOrDefault(emptyList())

    private companion object {
        const val MAX_JSON_BYTES = 4 * 1024 * 1024
    }
}

@Service(Service.Level.PROJECT)
@State(name = "HonnyakuTranslationHistory", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class TranslationHistory : PersistentStateComponent<TranslationHistory.HistoryState> {
    data class HistoryState(var sessions: String = "[]")
    @Volatile private var historyState = HistoryState()
    override fun getState() = historyState
    override fun loadState(state: HistoryState) { historyState = state }

    fun saveUsage(sessions: List<TranslationUsageSession>) {
        historyState = historyState.copy(sessions = Gson().toJson(sessions))
    }
    fun readUsage(): List<TranslationUsageSession> = runCatching {
        Gson().fromJson(historyState.sessions, Array<TranslationUsageSession>::class.java)?.toList().orEmpty()
    }.getOrDefault(emptyList())
}

internal data class TranslationTextRange(
    val sourceStart: Int,
    val sourceEnd: Int,
    val displayStart: Int,
    val displayEnd: Int,
)

internal data class TranslationDocument(val text: String, val ranges: List<TranslationTextRange>) {
    fun sourceOffset(displayOffset: Int): Int {
        val range = ranges.firstOrNull {
            displayOffset < it.displayEnd || displayOffset == it.displayStart
        } ?: return ranges.lastOrNull()?.sourceEnd ?: 0
        // An empty translated line still anchors to the start of its source line.
        if (range.displayStart == range.displayEnd) return range.sourceStart
        val offset = displayOffset.coerceIn(range.displayStart, range.displayEnd)
        return range.sourceStart + ((offset - range.displayStart).toLong() *
            (range.sourceEnd - range.sourceStart) / (range.displayEnd - range.displayStart)).toInt()
    }

    fun displayOffset(sourceOffset: Int): Int {
        val range = ranges.firstOrNull { sourceOffset < it.sourceEnd } ?: return text.length
        val offset = sourceOffset.coerceIn(range.sourceStart, range.sourceEnd)
        return range.displayStart + ((offset - range.sourceStart).toLong() *
            (range.displayEnd - range.displayStart) / (range.sourceEnd - range.sourceStart)).toInt()
    }
}

/** Keep source line numbers while replacing matched ranges with successful translations. */
internal fun translationDocument(source: String, history: List<TranslationUpdate>): TranslationDocument {
    data class Replacement(val start: Int, val end: Int, val text: String, val priority: Int)
    val candidates = mutableListOf<Replacement>()
    fun match(original: String, translated: String, priority: Int) {
        if (original.isBlank()) return
        var start = source.indexOf(original)
        while (start >= 0) {
            val end = start + original.length
            if ((start == 0 || source[start - 1] == '\n') && (end == source.length || source[end] == '\n')) {
                candidates.add(Replacement(start, end, translated, priority))
            }
            start = source.indexOf(original, end)
        }
    }
    history.flatMap { it.translations }.forEachIndexed { priority, result ->
        if (result.error == null && result.text != null) {
            val span = result.range?.let { sourceOffsets(source, it) }
            if (result.range != null) {
                if (span != null && source.substring(span.first, span.second) == result.sourceText) {
                    candidates.add(Replacement(span.first, span.second, result.text, priority))
                }
                return@forEachIndexed
            }
            // A paragraph may redistribute meaning across lines; reuse it only as a whole.
            match(result.sourceText, result.text, priority)
        }
    }
    val replacements = mutableListOf<Replacement>()
    candidates.sortedWith(compareByDescending<Replacement> { it.priority }.thenByDescending { it.end - it.start })
        .forEach { candidate ->
            if (replacements.none { it.start < candidate.end && candidate.start < it.end }) replacements.add(candidate)
        }
    replacements.sortBy { it.start }
    val text = StringBuilder()
    val ranges = mutableListOf<TranslationTextRange>()
    var cursor = 0
    fun append(start: Int, end: Int, value: String) {
        if (start == end) return
        val displayStart = text.length
        text.append(value)
        ranges.add(TranslationTextRange(start, end, displayStart, text.length))
    }
    fun appendTranslation(replacement: Replacement) {
        val originalLines = source.substring(replacement.start, replacement.end).split('\n')
        val translatedLines = replacement.text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var start = replacement.start
        originalLines.forEachIndexed { index, original ->
            // Keep matching independent of display layout. Extra translated lines stay
            // on the last source line; missing lines leave empty source slots.
            val translated = if (index == originalLines.lastIndex) {
                translatedLines.drop(index).joinToString(" ")
            } else translatedLines.getOrElse(index) { "" }
            val separator = if (index < originalLines.lastIndex) "\n" else ""
            val end = start + original.length + separator.length
            append(start, end, translated + separator)
            start = end
        }
    }
    replacements.forEach {
        if (it.start >= cursor) {
            append(cursor, it.start, source.substring(cursor, it.start))
            appendTranslation(it)
            cursor = it.end
        }
    }
    append(cursor, source.length, source.substring(cursor))
    return TranslationDocument(text.toString(), ranges)
}

/** LSP characters and Kotlin string offsets both count UTF-16 code units. */
internal fun sourceOffsets(source: String, range: org.eclipse.lsp4j.Range): Pair<Int, Int>? {
    val lines = source.split('\n')
    fun offset(position: org.eclipse.lsp4j.Position): Int? {
        val line = lines.getOrNull(position.line) ?: return null
        if (position.character !in 0..line.length) return null
        return lines.take(position.line).sumOf { it.length + 1 } + position.character
    }
    val start = offset(range.start) ?: return null
    val end = offset(range.end) ?: return null
    return if (start <= end) start to end else null
}
