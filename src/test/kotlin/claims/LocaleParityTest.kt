package claims

import claims.core.locale.MessageService
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class LocaleParityTest {

    @TempDir
    lateinit var tempDir: Path

    private fun collectKeys(yamlPath: Path): Set<String> {
        val cfg = YamlConfiguration.loadConfiguration(yamlPath.toFile())
        return cfg.getKeys(true)
            .filter { key -> !cfg.isConfigurationSection(key) }
            .toSet()
    }

    private fun extractKeyText(cfg: YamlConfiguration, key: String): String =
        if (cfg.isList(key)) cfg.getStringList(key).joinToString("\n") else cfg.getString(key).orEmpty()

    @Test
    fun `messages_en and messages_ko have identical keys`() {
        val resDir = Path.of("src/main/resources")
        val enKeys = collectKeys(resDir.resolve("messages_en.yml"))
        val koKeys = collectKeys(resDir.resolve("messages_ko.yml"))

        assertTrue(enKeys.isNotEmpty(), "messages_en.yml must not be empty")
        assertEquals(emptySet<String>(), enKeys - koKeys, "Missing keys in messages_ko.yml")
        assertEquals(emptySet<String>(), koKeys - enKeys, "Missing keys in messages_en.yml")
    }

    @Test
    fun `messages_en and messages_ko have identical placeholders per key including list entries`() {
        val resDir = Path.of("src/main/resources")
        val en = YamlConfiguration.loadConfiguration(resDir.resolve("messages_en.yml").toFile())
        val ko = YamlConfiguration.loadConfiguration(resDir.resolve("messages_ko.yml").toFile())
        val placeholderRegex = Regex("\\{([a-zA-Z0-9_]+)}")

        for (key in collectKeys(resDir.resolve("messages_en.yml"))) {
            val enPlaceholders = placeholderRegex.findAll(extractKeyText(en, key)).map { it.groupValues[1] }.toSet()
            val koPlaceholders = placeholderRegex.findAll(extractKeyText(ko, key)).map { it.groupValues[1] }.toSet()
            assertEquals(enPlaceholders, koPlaceholders, "Placeholder mismatch for locale key '$key'")
        }
    }

    @Test
    fun `MessageService falls back to bundled classpath defaults when disk locale files omit new keys`() {
        val dataDir = tempDir.resolve("data").toFile().apply { mkdirs() }
        File(dataDir, "messages_ko.yml").writeText("prefix: \"<aqua>Custom</aqua> \"\n")
        File(dataDir, "messages_en.yml").writeText("prefix: \"<aqua>EnCustom</aqua> \"\n")

        val fakePlugin = sun.misc.Unsafe::class.java
            .getDeclaredField("theUnsafe")
            .apply { isAccessible = true }
            .get(null)
            .let { (it as sun.misc.Unsafe).allocateInstance(Claims::class.java) as Claims }
        JavaPlugin::class.java.getDeclaredField("dataFolder").apply { isAccessible = true }.set(fakePlugin, dataDir)
        JavaPlugin::class.java.getDeclaredField("classLoader").apply { isAccessible = true }
            .set(fakePlugin, Claims::class.java.classLoader)

        val messages = MessageService(fakePlugin)
        messages.reload("ko")

        assertEquals("<aqua>Custom</aqua> ", messages.raw("prefix"))
        val guiTitle = messages.raw("gui-dashboard-title")
        assertFalse(guiTitle == "gui-dashboard-title", "Missing disk key must fall back to bundled messages_ko.yml")
        assertTrue(guiTitle.contains("대시보드"), "Bundled Korean fallback should be used before English fallback")
    }

    @Test
    fun `core package does not import any feature modules`() {
        val coreDir = Path.of("src/main/kotlin/claims/core")
        val violations = mutableListOf<String>()
        Files.walk(coreDir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.forEach { file ->
                val text = Files.readString(file)
                if (file.fileName.toString() != "ClaimsConfig.kt" && text.contains("claims.modules.")) {
                    violations += file.fileName.toString()
                }
            }
        }
        assertEquals(emptyList<String>(), violations, "Core infrastructure files must not depend on feature modules")
    }

    @Test
    fun `config yml parses cleanly with all expected keys`() {
        val cfg = YamlConfiguration.loadConfiguration(Path.of("src/main/resources/config.yml").toFile())
        assertEquals("en", cfg.getString("language"))
        assertTrue(cfg.contains("claims.max-claims-per-player"))
        assertTrue(cfg.contains("claims.subclaim-auto-full-height"))
        assertTrue(cfg.contains("claims.live-preview-particles"))
        assertTrue(cfg.contains("claims.default-flags.hostile-spawns"))
        assertTrue(cfg.contains("ui.actionbar.refresh-ticks"))
        assertTrue(cfg.contains("ui.bossbar.show-territory-banner"))
    }
}
