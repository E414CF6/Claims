package claims.core.ui

import claims.core.locale.MessageService
import claims.core.scheduler.PluginScheduler
import claims.core.scheduler.TaskHandle
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class ActionBarSettings(
    val enabled: Boolean = true,
    val refreshTicks: Long = 10L,
    val denialCooldownMs: Long = 1500L,
)

/**
 * Priority-ordered HUD provider registered by feature modules.
 * Higher [priority] providers win when returning a non-null [Component].
 */
data class HudProvider(
    val id: String,
    val priority: Int,
    val render: (Player) -> Component?,
)

private data class PlayerActionBarState(
    var hudEnabled: Boolean = true,
    var flashUntilMs: Long = 0L,
    var flashMessage: Component? = null,
    var lastDenialMs: Long = 0L,
)

/**
 * Reusable priority-based ActionBar HUD and transient denial/flash coordinator.
 * Contains zero domain logic; modules register [HudProvider]s via [registerHudProvider].
 */
class ActionBarService(
    private val scheduler: PluginScheduler,
    private val settingsProvider: () -> ActionBarSettings,
    private val messages: MessageService,
) {
    private val states = ConcurrentHashMap<UUID, PlayerActionBarState>()
    private val providers = CopyOnWriteArrayList<HudProvider>()
    private val tickHooks = ConcurrentHashMap<String, (Player) -> Unit>()
    private var task: TaskHandle? = null

    fun registerHudProvider(id: String, priority: Int, render: (Player) -> Component?) {
        providers.removeIf { it.id == id }
        providers.add(HudProvider(id, priority, render))
        providers.sortByDescending { it.priority }
    }

    fun unregisterHudProvider(id: String) {
        providers.removeIf { it.id == id }
    }

    /** Registers a per-player background tick hook that runs even when ActionBar HUD rendering is muted. */
    fun registerTickHook(id: String, hook: (Player) -> Unit) {
        tickHooks[id] = hook
    }

    fun unregisterTickHook(id: String) {
        tickHooks.remove(id)
    }

    fun isHudEnabled(uuid: UUID): Boolean =
        states[uuid]?.hudEnabled ?: true

    fun setHudEnabled(uuid: UUID, enabled: Boolean) {
        states.computeIfAbsent(uuid) { PlayerActionBarState() }.hudEnabled = enabled
    }

    fun clearSession(uuid: UUID) {
        states.remove(uuid)
    }

    fun start() {
        stop()
        val cfg = settingsProvider()
        if (!cfg.enabled && tickHooks.isEmpty()) return
        task = scheduler.runGlobalTimer(cfg.refreshTicks, cfg.refreshTicks) {
            for (player in Bukkit.getOnlinePlayers()) {
                scheduler.runForEntity(player) {
                    if (player.isOnline) tickPlayer(player)
                }
            }
        }
    }

    fun stop() {
        task?.cancel()
        task = null
    }

    fun flash(player: Player, component: Component, durationMs: Long = 2200L) {
        val st = states.computeIfAbsent(player.uniqueId) { PlayerActionBarState() }
        st.flashMessage = component
        st.flashUntilMs = System.currentTimeMillis() + durationMs
        player.sendActionBar(component)
    }

    fun sendDenial(player: Player, key: String, placeholders: Map<String, Any> = emptyMap()) {
        val st = states.computeIfAbsent(player.uniqueId) { PlayerActionBarState() }
        val now = System.currentTimeMillis()
        val cooldown = settingsProvider().denialCooldownMs
        if (now - st.lastDenialMs < cooldown) return
        st.lastDenialMs = now
        val comp = messages.render(key, placeholders)
        flash(player, comp, 2000L)
    }

    fun tickPlayer(player: Player) {
        for (hook in tickHooks.values) {
            hook(player)
        }
        val cfg = settingsProvider()
        if (!cfg.enabled) return
        val st = states.computeIfAbsent(player.uniqueId) { PlayerActionBarState() }
        if (!st.hudEnabled) return

        val now = System.currentTimeMillis()
        if (now < st.flashUntilMs && st.flashMessage != null) {
            player.sendActionBar(st.flashMessage!!)
            return
        }

        for (provider in providers) {
            val comp = provider.render(player)
            if (comp != null) {
                player.sendActionBar(comp)
                return
            }
        }
    }
}
