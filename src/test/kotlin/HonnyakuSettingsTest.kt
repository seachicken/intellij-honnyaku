package honnyaku

import com.intellij.util.xmlb.XmlSerializer
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class HonnyakuSettingsTest {
    @get:Rule val folder = TemporaryFolder()
    private val sourceUri = "file:/sample.md"
    @Test fun `translation preferences are read directly from shared YAML`() {
        val path = folder.root.toPath().resolve("config.yaml")
        java.nio.file.Files.writeString(path, "# Shared settings\nmodel: '  chosen-model  '\npreferredLanguage: en\ntargetLanguage: Preferred\n")
        val preferences = HonnyakuPreferences().apply { shared = SharedTranslationConfig(path) }
        assertEquals(HonnyakuPreferences.SettingsState(
            model = "chosen-model",
            preferredLanguage = "en",
            targetLanguage = "Preferred",
        ), preferences.state)
        preferences.updateShared("model", "new-model")
        assertEquals("new-model", preferences.state.model)
        assertEquals("en", preferences.state.preferredLanguage)
        assertTrue(java.nio.file.Files.readString(path).contains("model: new-model"))
    }

    @Test fun `shared target does not override project targets`() {
        val path = folder.root.toPath().resolve("config.yaml")
        val config = SharedTranslationConfig(path)
        config.update("targetLanguage", "Preferred")
        config.update("model", "saved-model")
        config.update("preferredLanguage", "fr")
        val preferences = HonnyakuPreferences().apply { shared = config }
        assertEquals("saved-model", preferences.state.model)
        assertEquals("fr", preferences.state.preferredLanguage)
        assertEquals("Preferred", preferences.state.targetLanguage)
        val project = HonnyakuSettings.SettingsState()
        val view = TranslationPreferences(preferences.state, project) { sourceUri }
        assertEquals("Preferred", view.targetLanguage)
        assertEquals("fr", view.resolvedTarget())
        view.targetLanguage = "ja"
        assertEquals("ja", view.targetLanguage)
        assertEquals("Preferred", preferences.state.targetLanguage)
    }

    @Test fun `projects share model and preferred language but keep preview language source local`() {
        val global = HonnyakuPreferences.SettingsState()
        val firstState = HonnyakuSettings.SettingsState()
        val secondState = HonnyakuSettings.SettingsState()
        val otherUri = "file:/other.md"
        var selectedUri = sourceUri
        val first = TranslationPreferences(global, firstState) { selectedUri }
        val second = TranslationPreferences(global, secondState) { sourceUri }
        first.model = "chosen-model"
        first.preferredLanguage = "en"
        first.targetLanguage = "fr"
        assertEquals("chosen-model", second.model)
        assertEquals("en", second.preferredLanguage)
        assertEquals("Auto", second.targetLanguage)
        assertEquals(mapOf(sourceUri to "fr"), firstState.targetLanguages)
        assertEquals("fr", first.targetLanguage(otherUri))
        assertEquals("fr", first.targetLanguage("file:///sample.md"))

        selectedUri = otherUri
        first.targetLanguage = "Auto"
        assertEquals("Auto", first.targetLanguage("file:/new.md"))
        assertEquals("fr", first.targetLanguage(sourceUri))
        selectedUri = sourceUri
        first.targetLanguage = "Preferred"
        assertEquals("Preferred", first.targetLanguage("file:/new.md"))
        assertEquals("Auto", first.targetLanguage(otherUri))
    }

    @Test fun `workspace state round trips source languages and multiline instructions`() {
        val state = HonnyakuSettings.SettingsState(
            targetLanguages = mapOf(sourceUri to "Preferred"),
            translationInstructions = mapOf(sourceUri to "Translate quotes.\nPreserve Markdown."),
        )
        state.defaultTargetLanguage = "fr"
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(state), HonnyakuSettings.SettingsState::class.java)
        assertEquals(state, restored)
        assertEquals("fr", restored.defaultTargetLanguage)
    }

    @Test fun `target policy supports auto and explicit languages`() {
        val preferences = TranslationPreferences(
            HonnyakuPreferences.SettingsState(preferredLanguage = "en"),
            HonnyakuSettings.SettingsState(),
        ) { sourceUri }
        preferences.targetLanguage = "Auto"
        assertEquals("auto:en", preferences.resolvedTarget())
        preferences.targetLanguage = "fr"
        assertEquals("fr", preferences.resolvedTarget())
    }

    @Test fun `preferred fixes the target while auto carries the preferred language`() {
        val global = HonnyakuPreferences.SettingsState(preferredLanguage = "ja")
        val preferences = TranslationPreferences(global, HonnyakuSettings.SettingsState()) { sourceUri }
        preferences.targetLanguage = "Preferred"
        assertEquals("ja", preferences.resolvedTarget())
        preferences.targetLanguage = "Auto"
        assertEquals("auto:ja", preferences.resolvedTarget())
        preferences.preferredLanguage = "fr"
        assertEquals("auto:fr", preferences.resolvedTarget())
        assertEquals("auto:fr", translationInitializationOptions("model", emptyList(), preferences.resolvedTarget())["targetLanguage"])
    }

    @Test fun `unsupported language preferences fall back to defaults`() {
        for (language in listOf("Japanese", "English", "Chinese", "Chinese (Traditional, Taiwan)", "unsupported", "")) {
            val preferences = TranslationPreferences(
                HonnyakuPreferences.SettingsState(preferredLanguage = language),
                HonnyakuSettings.SettingsState(targetLanguages = mapOf(sourceUri to language)),
            ) { sourceUri }
            assertEquals("ja", preferences.preferredLanguage)
            assertEquals("Auto", preferences.targetLanguage)
        }
    }

    @Test fun `traditional Chinese target reaches server`() {
        val preferences = TranslationPreferences(
            HonnyakuPreferences.SettingsState(), HonnyakuSettings.SettingsState(),
        ) { sourceUri }
        preferences.targetLanguage = "zh-Hant"
        val language = preferences.resolvedTarget()
        assertEquals("zh-Hant",
            translationInitializationOptions("model", emptyList(), language)["targetLanguage"])
        assertEquals("zh-Hant", languageOption(language)?.code)
        assertEquals("繁體中文 (ZH-HANT)", languageLabel(language))
    }

    @Test fun `unsupported cached languages are ignored while supported results remain`() {
        val storage = CachedTranslations()
        val valid = result()
        val auto = valid.copy(targetLanguage = "auto:ja", resolvedTargetLanguage = "en")
        storage.save(listOf(valid.copy(targetLanguage = "Chinese"), valid, auto,
            valid.copy(targetLanguage = "unsupported"), valid.copy(targetLanguage = "auto:unsupported"),
            valid.copy(targetLanguage = "auto:ja"), auto.copy(resolvedTargetLanguage = "fr")))
        assertEquals(listOf(valid, auto), storage.read())
    }

    private val uri = "file:///a.md"
    private fun result(restored: Boolean = false) = TranslationUpdate(uri, 1, "en",
        listOf(ParagraphTranslation("原文", "Text", null)), restored = restored)

    @Test fun `cache keeps recent results within its UTF-8 byte limit`() {
        val cache = CachedTranslations()
        val old = result().copy(translations = listOf(ParagraphTranslation("原文", "訳".repeat(800_000), null)))
        val recent = old.copy(version = 2)
        val oversized = old.copy(translations = listOf(ParagraphTranslation("原文", "訳".repeat(1_500_000), null)))
        cache.save(listOf(old, recent, oversized))
        assertEquals(listOf(recent), cache.read())
        assertTrue(cache.state.results.toByteArray().size <= 4 * 1024 * 1024)
    }

    @Test fun `invalid usage storage does not prevent opening the project`() {
        val storage = TranslationHistory()
        storage.loadState(TranslationHistory.HistoryState(sessions = "invalid"))
        assertTrue(storage.readUsage().isEmpty())
    }
}

class TranslationScrollMappingTest {
    @Test
    fun `appending inserting and separating lines retains existing translations`() {
        val history = listOf(result(paragraph("既訳一", "First"), paragraph("既訳二", "Second")))
        assertEquals("First\n新規行", translationDocument("既訳一\n新規行", history).text)
        assertEquals("First\n新規行\nSecond", translationDocument("既訳一\n新規行\n既訳二", history).text)
        assertEquals("First\n\nSecond\n", translationDocument("既訳一\n\n既訳二\n", history).text)
        val updated = history + result(paragraph("新規行", "Added"))
        val display = translationDocument("既訳一\n新規行\n既訳二", updated)
        assertEquals("First\nAdded\nSecond", display.text)
        assertEquals(6, display.displayOffset(4))
    }

    @Test
    fun `multiline results are invalidated as a whole when source lines change`() {
        val history = listOf(result(paragraph("既訳一\n既訳二", "First\nSecond")))
        assertEquals("既訳一\n追加\n既訳二", translationDocument("既訳一\n追加\n既訳二", history).text)
        assertEquals("既訳一\n\n既訳二", translationDocument("既訳一\n\n既訳二", history).text)
    }

    private fun result(vararg paragraphs: ParagraphTranslation) =
        TranslationUpdate("file:///a.md", 1, "en", paragraphs.toList())

    private fun paragraph(source: String, translated: String = "translated") =
        ParagraphTranslation(source, translated, null)

    @Test
    fun `untranslated document is identical including syntax blank lines and indentation`() {
        val source = "# 日本語\n\n- 項目\n\n```kotlin\n    val x = 1\n```\n"
        val display = translationDocument(source, emptyList())
        assertEquals(source, display.text)
        (0..source.length).forEach { assertEquals(it, display.displayOffset(it)) }
    }

    @Test
    fun `only translated paragraph changes and later save keeps previous results`() {
        val source = "# Header\n\nfirst\n\nunchanged\n\nsecond\n"
        val history = listOf(result(paragraph("second", "last")), result(paragraph("first", "new\ntranslation")))
        val display = translationDocument(source, history)
        assertEquals("# Header\n\nnew translation\n\nunchanged\n\nlast\n", display.text)
        assertEquals(display.text.indexOf("unchanged"), display.displayOffset(source.indexOf("unchanged")))
        assertEquals(display.text.indexOf("last"), display.displayOffset(source.indexOf("second")))
        assertEquals(display.text.length, display.displayOffset(source.length))
    }

    @Test
    fun `edited and deleted paragraphs do not bring stale results into the document`() {
        val source = "new text\n\nprefix source\n\nsources"
        val history = listOf(result(paragraph("old text"), paragraph("source"), paragraph("deleted")))
        assertEquals(source, translationDocument(source, history).text)
        assertEquals("translated\nnew line", translationDocument("source\nnew line", history).text)
    }

    @Test
    fun `whitespace separator lines and trailing newlines are retained exactly`() {
        val display = translationDocument("first\n  \n\t\nsecond\n", listOf(result(paragraph("first", "one"))))
        assertEquals("one\n  \n\t\nsecond\n", display.text)
    }

    @Test
    fun `failed translation retains source or previous successful result`() {
        val error = ParagraphTranslation("source", null, "failed")
        assertEquals("source", translationDocument("source", listOf(result(error))).text)
        assertEquals("good", translationDocument("source", listOf(result(paragraph("source", "good")), result(error))).text)
    }

    @Test
    fun `latest successful result replaces each identical multiline occurrence`() {
        val original = "日本語\nsecond line"
        val source = "$original\n\n$original"
        val history = listOf(result(paragraph(original, "old")), result(paragraph(original, "new")))
        val display = translationDocument(source, history)
        assertEquals("new\n\n\nnew\n", display.text)
        assertEquals(6, display.displayOffset(source.lastIndexOf("日本語")))
    }

    @Test
    fun `display aligns each source line independently of translated lengths`() {
        val source = "a very long first line\nb\n\nafter"
        val display = translationDocument(source, listOf(result(
            paragraph("a very long first line\nb", "short\na much longer second line\nextra"),
        )))
        assertEquals("short\na much longer second line extra\n\nafter", display.text)
        val sourceLines = source.indices.filter { it == 0 || source[it - 1] == '\n' }
        val displayLines = display.text.indices.filter { it == 0 || display.text[it - 1] == '\n' }
        sourceLines.zip(displayLines).forEach { (original, translated) ->
            assertEquals(translated, display.displayOffset(original))
            assertEquals(original, display.sourceOffset(translated))
        }
        assertEquals(source.count { it == '\n' }, display.text.count { it == '\n' })
    }

    @Test
    fun `overlapping historical paragraphs are not replaced twice`() {
        val source = "first\nsecond\n\nend"
        val history = listOf(result(paragraph("first\nsecond", "both"), paragraph("second", "part")))
        assertEquals("first\npart\n\nend", translationDocument(source, history).text)
    }

    @Test
    fun `empty document and empty translation map safely`() {
        assertEquals(TranslationDocument("", emptyList()), translationDocument("", emptyList()))
        assertEquals(0, translationDocument("", emptyList()).displayOffset(0))
        val display = translationDocument("first\n\nend", listOf(result(paragraph("first", ""))))
        assertEquals("\n\nend", display.text)
        assertEquals(0, display.displayOffset(3))
        assertEquals(2, display.displayOffset(7))
    }

    @Test
    fun `redistributed multiline translation preserves every source line anchor`() {
        val source = "This feature allows you to\ntranslate visible text.\n\nafter"
        val original = source.substringBefore("\n\n")
        val range = Range(Position(0, 0), Position(1, 23))
        val display = translationDocument(source, listOf(result(
            paragraph(original, "表示中のテキストを翻訳できます。\n").copy(range = range),
        )))
        assertEquals("表示中のテキストを翻訳できます。\n\n\nafter", display.text)
        val sourceStarts = listOf(0) + source.indices.filter { source[it] == '\n' }.map { it + 1 }
        val displayStarts = listOf(0) + display.text.indices.filter { display.text[it] == '\n' }.map { it + 1 }
        assertEquals(sourceStarts.size, displayStarts.size)
        sourceStarts.zip(displayStarts).forEach { (originalOffset, displayOffset) ->
            assertEquals(displayOffset, display.displayOffset(originalOffset))
            assertEquals(originalOffset, display.sourceOffset(displayOffset))
        }
    }

    @Test
    fun `editing a redistributed paragraph does not reuse individual translated lines`() {
        val saved = result(paragraph("first\nsecond", "全文の訳\n"))
        assertEquals("first\nchanged", translationDocument("first\nchanged", listOf(saved)).text)
    }
}
