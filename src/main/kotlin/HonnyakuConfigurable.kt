package honnyaku

import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.Configurable
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.panel
import javax.swing.JList

class HonnyakuConfigurable : BoundConfigurable("Honnyaku"), Configurable.NoScroll {
    override fun createPanel() = panel {
        row("Default translation target:") {
            comboBox(
                listOf("Auto", "Preferred") + translationLanguages.toList(),
                object : SimpleListCellRenderer<String>() {
                    override fun customize(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
                        text = languageLabel(value)
                    }
                },
            ).bindItem(
                { service<HonnyakuPreferences>().state.targetLanguage.ifBlank { "Auto" } },
                { value -> value?.let { service<HonnyakuPreferences>().updateDefaultTargetLanguage(it) } },
            ).comment("Shared with the Honnyaku CLI. Project and source targets can override this default.", maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
        }
        row("Preferred language:") {
            comboBox(
                translationLanguages.toList(),
                object : SimpleListCellRenderer<String>() {
                    override fun customize(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
                        text = languageLabel(value)
                    }
                },
            ).bindItem(
                { service<HonnyakuPreferences>().state.preferredLanguage },
                { value -> value?.let { service<HonnyakuPreferences>().updatePreferredLanguage(it) } },
            ).comment(
                "Translations use this language when Target is set to Preferred.",
                maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
            )
        }
    }
}
