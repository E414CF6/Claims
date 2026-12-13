package claims.modules.claim.ui

import claims.core.locale.MessageService
import claims.core.scheduler.PluginScheduler
import claims.core.scheduler.TaskHandle
import io.papermc.paper.event.player.AsyncChatEvent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight Folia-safe chat prompt handler used as a text-input fallback on servers
 * without Paper Dialog support (`< 1.21.6`).
 */
class ChatInputPrompt(
    private val scheduler: PluginScheduler,
    private val messages: MessageService,
) : Listener {

    private data class PendingPrompt(
        val timeoutTask: TaskHandle?,
        val onInput: (Player, String) -> Unit,
    )

    private val pending = ConcurrentHashMap<UUID, PendingPrompt>()

    fun prompt(player: Player, promptKey: String, timeoutTicks: Long = 600L, onInput: (Player, String) -> Unit) {
        cancel(player.uniqueId)
        val task = scheduler.runForEntityDelayed(player, timeoutTicks) {
            if (pending.remove(player.uniqueId) != null && player.isOnline) {
                messages.send(player, "chat-prompt-expired")
            }
        }
        pending[player.uniqueId] = PendingPrompt(task, onInput)
        messages.send(player, promptKey)
    }

    fun cancel(uuid: UUID) {
        pending.remove(uuid)?.timeoutTask?.cancel()
    }

    fun clearAll() {
        for (uuid in pending.keys.toList()) {
            cancel(uuid)
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onAsyncChat(event: AsyncChatEvent) {
        val player = event.player
        val entry = pending.remove(player.uniqueId) ?: return
        event.isCancelled = true
        entry.timeoutTask?.cancel()

        val text = PlainTextComponentSerializer.plainText().serialize(event.message()).trim()
        scheduler.runForEntity(player) {
            if (!player.isOnline) return@runForEntity
            if (text.equals("cancel", ignoreCase = true)) {
                messages.send(player, "chat-prompt-cancelled")
            } else {
                entry.onInput(player, text)
            }
        }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        cancel(event.player.uniqueId)
    }
}
