package claims.core.locale

import net.kyori.adventure.audience.Audience
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.io.InputStreamReader

/**
 * MiniMessage-backed localization service loading `messages_<lang>.yml` from the plugin data
 * folder with automatic fallback to bundled JAR resources and `messages_en.yml`.
 */
class MessageService(private val plugin: JavaPlugin) {
    private val miniMessage = MiniMessage.miniMessage()
    private var messages: YamlConfiguration = YamlConfiguration()
    private var bundledMessages: YamlConfiguration = YamlConfiguration()
    private var fallback: YamlConfiguration = YamlConfiguration()
    private var bundledFallback: YamlConfiguration = YamlConfiguration()

    /**
     * Ensures bundled locale files exist on disk and loads the active [language],
     * bundled classpath defaults, and English fallbacks.
     */
    fun reload(language: String) {
        saveBundled("messages_ko.yml")
        saveBundled("messages_en.yml")

        val normalizedLang = language.trim().lowercase().ifEmpty { "en" }
        val langFile = File(plugin.dataFolder, "messages_$normalizedLang.yml")
        val fallbackFile = File(plugin.dataFolder, "messages_en.yml")

        bundledFallback = loadBundledYaml("messages_en.yml")
        bundledMessages = if (normalizedLang == "en") bundledFallback else loadBundledYaml("messages_$normalizedLang.yml")
        fallback = if (fallbackFile.exists()) YamlConfiguration.loadConfiguration(fallbackFile) else YamlConfiguration()
        messages = if (langFile.exists()) YamlConfiguration.loadConfiguration(langFile) else YamlConfiguration()
    }

    private fun saveBundled(name: String) {
        val outFile = File(plugin.dataFolder, name)
        if (!outFile.exists()) {
            runCatching { plugin.saveResource(name, false) }
        }
    }

    private fun loadBundledYaml(resourceName: String): YamlConfiguration =
        runCatching {
            plugin.getResource(resourceName)?.use { stream ->
                InputStreamReader(stream, Charsets.UTF_8).use { reader ->
                    YamlConfiguration.loadConfiguration(reader)
                }
            }
        }.getOrNull() ?: YamlConfiguration()

    /** Returns the raw MiniMessage template for [key], falling back across disk/bundled locales. */
    fun raw(key: String): String =
        messages.getString(key)
            ?: bundledMessages.getString(key)
            ?: fallback.getString(key)
            ?: bundledFallback.getString(key)
            ?: key

    /** Returns the raw MiniMessage string list for [key] across disk/bundled fallbacks. */
    fun rawList(key: String): List<String> {
        val sources = listOf(messages, bundledMessages, fallback, bundledFallback)
        for (src in sources) {
            if (!src.contains(key)) continue
            if (src.isList(key)) return src.getStringList(key)
            val single = src.getString(key)
            if (single != null) return single.split('\n')
        }
        return listOf(key)
    }

    private fun applyPlaceholders(
        template: String,
        placeholders: Map<String, Any>,
        rawPlaceholders: Map<String, String>,
    ): String {
        var result = template
        for ((k, v) in placeholders) {
            result = result.replace("{$k}", miniMessage.escapeTags(v.toString()))
        }
        for ((k, v) in rawPlaceholders) {
            result = result.replace("{$k}", v)
        }
        return result
    }

    /**
     * Renders [key] into an Adventure [Component] after escaping MiniMessage tags inside
     * dynamic [placeholders] to prevent user-controlled strings from injecting formatting.
     *
     * Trusted internal MiniMessage fragments (e.g. pre-styled status badges) may be passed in
     * [rawPlaceholders] without escaping.
     */
    fun render(
        key: String,
        placeholders: Map<String, Any> = emptyMap(),
        rawPlaceholders: Map<String, String> = emptyMap(),
    ): Component = miniMessage.deserialize(applyPlaceholders(raw(key), placeholders, rawPlaceholders))

    /** Renders a localized string list into Adventure [Component] lines with safe placeholder escaping. */
    fun renderList(
        key: String,
        placeholders: Map<String, Any> = emptyMap(),
        rawPlaceholders: Map<String, String> = emptyMap(),
    ): List<Component> = rawList(key).map { line ->
        miniMessage.deserialize(applyPlaceholders(line, placeholders, rawPlaceholders))
    }

    /** Escapes MiniMessage tags in dynamic user-provided text. */
    fun escape(text: String): String = miniMessage.escapeTags(text)

    /** Deserializes a raw MiniMessage string without locale key lookup. */
    fun renderRaw(miniMessageText: String): Component = miniMessage.deserialize(miniMessageText)

    /** Renders the configured chat prefix component. */
    fun prefix(): Component = render("prefix")

    /** Sends a prefixed localized message [key] to [audience]. */
    fun send(
        audience: Audience,
        key: String,
        placeholders: Map<String, Any> = emptyMap(),
        rawPlaceholders: Map<String, String> = emptyMap(),
    ) {
        audience.sendMessage(prefix().append(render(key, placeholders, rawPlaceholders)))
    }

    /** Sends a raw MiniMessage string to [audience], optionally prepending [prefix]. */
    fun sendRaw(audience: Audience, miniMessageText: String, withPrefix: Boolean = true) {
        val comp = miniMessage.deserialize(miniMessageText)
        audience.sendMessage(if (withPrefix) prefix().append(comp) else comp)
    }
}
