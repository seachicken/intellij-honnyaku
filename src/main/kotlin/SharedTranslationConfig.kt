package honnyaku

import com.intellij.openapi.diagnostic.Logger
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.common.FlowStyle
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Device-wide translation preferences shared with the Honnyaku CLI. */
internal class SharedTranslationConfig(private val path: Path) {
    private val logger = Logger.getInstance(SharedTranslationConfig::class.java)

    fun readInto(state: HonnyakuPreferences.SettingsState) {
        val config = try { read() } catch (exception: Exception) {
            logger.warn("Cannot read Honnyaku preferences at $path", exception)
            return
        }
        state.model = (config["model"] as? String).orEmpty().trim()
        state.preferredLanguage = (config["preferredLanguage"] as? String)?.takeIf { languageOption(it) != null } ?: "ja"
        state.targetLanguage = (config["targetLanguage"] as? String)?.takeIf(::isSharedTarget) ?: "Auto"
    }

    private fun read(): MutableMap<String, Any?> {
        if (!Files.exists(path)) return linkedMapOf()
        val loader = Load(LoadSettings.builder().setAllowDuplicateKeys(false).build())
        val data = Files.newBufferedReader(path).use(loader::loadFromReader) ?: return linkedMapOf()
        require(data is Map<*, *>) { "Honnyaku configuration must be a YAML mapping" }
        return data.entries.associateTo(linkedMapOf()) { entry ->
            val key = entry.key as? String ?: error("Honnyaku configuration keys must be strings")
            key to entry.value
        }
    }

    @Synchronized
    fun update(key: String, value: String) {
        try {
            val parent = path.toAbsolutePath().parent
            Files.createDirectories(parent)
            val lock = parent.resolve("${path.fileName}.lock")
            FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                channel.lock().use {
                    val config = read()
                    if (config[key] == value) return
                    config[key] = value
                    val dumper = Dump(DumpSettings.builder().setDefaultFlowStyle(FlowStyle.BLOCK).build())
                    val temporary = Files.createTempFile(parent, "honnyaku-", ".yaml")
                    try {
                        Files.writeString(temporary, dumper.dumpToString(config))
                        try {
                            Files.move(temporary, path.toAbsolutePath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } catch (_: AtomicMoveNotSupportedException) {
                            Files.move(temporary, path.toAbsolutePath(), StandardCopyOption.REPLACE_EXISTING)
                        }
                    } finally {
                        Files.deleteIfExists(temporary)
                    }
                }
            }
        } catch (exception: Exception) {
            logger.warn("Cannot update Honnyaku preferences at $path", exception)
        }
    }

    companion object {
        fun default(): SharedTranslationConfig =
            SharedTranslationConfig(Path.of(System.getProperty("user.home"), ".config", "honnyaku", "config.yaml"))
    }
}

internal fun isSharedTarget(value: String) = value == "Auto" || value == "Preferred" || languageOption(value) != null
