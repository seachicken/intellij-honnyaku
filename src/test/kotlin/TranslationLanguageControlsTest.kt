package honnyaku

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.SplitButtonAction
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class TranslationLanguageControlsTest : BasePlatformTestCase() {
    private fun event(action: AnAction) =
        AnActionEvent.createFromAnAction(action, null, "test", DataContext.EMPTY_CONTEXT)

    fun testUnavailableModelFallsBackOnlyWhenCodexReportsACompatibleModel() {
        val preferences = TranslationPreferences(
            HonnyakuPreferences.SettingsState(model = "saved"), HonnyakuSettings.SettingsState(),
        )
        var restarts = 0
        val panel = TranslationModelPanel(preferences) { restarts++ }
        panel.updateCatalog(TranslationModelCatalog(error = "Codex unavailable"))
        panel.updateCatalog(TranslationModelCatalog(models = listOf(AvailableTranslationModel("high-only"))))
        assertEquals("saved", preferences.model)
        assertEquals(0, restarts)

        val low = listOf(ReasoningEffortOption("low"))
        val fallback = AvailableTranslationModel("fallback", supportedReasoningEfforts = low)
        val default = AvailableTranslationModel("default", isDefault = true, supportedReasoningEfforts = low)
        panel.updateCatalog(TranslationModelCatalog(models = listOf(fallback, default)))
        assertEquals("default", preferences.model)
        assertEquals(1, restarts)

        panel.updateCatalog(TranslationModelCatalog(models = listOf(default.copy(isDefault = false), fallback.copy(isDefault = true))))
        assertEquals("default", preferences.model)
        assertEquals(1, restarts)
    }

    fun testTitleMenuReflectsAutomaticAndExplicitLanguage() {
        val settings = TranslationPreferences(HonnyakuPreferences.SettingsState(), HonnyakuSettings.SettingsState()) { "file:/sample.md" }
        settings.targetLanguage = "Auto"
        val controls = TranslationLanguageControls(settings, {}, {})
        val target = controls.actions.first() as ComboBoxAction
        assertTrue(target.isSmallVariant)
        val automatic = event(target)
        target.update(automatic)
        assertEquals("Auto", automatic.presentation.text)
        controls.updateAutomaticTarget("en")
        target.update(automatic)
        assertEquals("Auto (EN)", automatic.presentation.text)

        settings.targetLanguage = "fr"
        val explicit = event(target)
        target.update(explicit)
        assertEquals("FR", explicit.presentation.text)
    }

    fun testSelectionMenuReadsCurrentSelectionWithoutRecreatingActions() {
        var selected = "Auto"
        val menu = selectionMenu("Target language", listOf("Auto" to "Auto", "fr" to "French"), { selected }) {
            selected = it
        }
        val (automatic, french) = menu.getChildren(null).map { it as ToggleAction }
        assertTrue(automatic.isSelected(event(automatic)))
        assertFalse(french.isSelected(event(french)))

        french.actionPerformed(event(french))

        assertFalse(automatic.isSelected(event(automatic)))
        assertTrue(french.isSelected(event(french)))
    }

    fun testHeaderActionsRetainRetranslateAndSettings() {
        var cleared = false
        var openedInstructions = false
        var openedSettings = false
        val controls = TranslationLanguageControls(
            TranslationPreferences(HonnyakuPreferences.SettingsState(), HonnyakuSettings.SettingsState()) { "file:/sample.md" },
            {}, { openedSettings = true }, { cleared = true }, onInstructions = { openedInstructions = true },
        )
        val retranslate = controls.actions[1] as SplitButtonAction
        val (refresh, instructions) = retranslate.actionGroup.getChildren(null)
        val unavailable = event(refresh)
        refresh.update(unavailable)
        assertFalse(unavailable.presentation.isEnabled)

        controls.updateInstructions(enabled = true, active = false)
        val instructionAvailable = event(instructions)
        instructions.update(instructionAvailable)
        assertTrue(instructionAvailable.presentation.isEnabled)
        instructions.actionPerformed(instructionAvailable)
        assertTrue(openedInstructions)
        refresh.actionPerformed(unavailable)
        assertFalse(cleared)

        controls.updateCacheAction("日本語", true)
        val available = event(refresh)
        refresh.update(available)
        assertTrue(available.presentation.isEnabled)
        refresh.actionPerformed(available)
        assertTrue(cleared)

        controls.updateInstructions(enabled = true, active = true)
        val instructionActive = event(refresh)
        refresh.update(instructionActive)
        assertEquals(available.presentation.text, instructionActive.presentation.text)
        val plainIcon = requireNotNull(available.presentation.icon)
        val badgedIcon = requireNotNull(instructionActive.presentation.icon)
        assertNotSame(plainIcon, badgedIcon)
        assertEquals(plainIcon.iconWidth, badgedIcon.iconWidth)
        assertEquals(plainIcon.iconHeight, badgedIcon.iconHeight)
        controls.actions[2].let { it.actionPerformed(event(it)) }
        assertTrue(openedSettings)
    }
}
