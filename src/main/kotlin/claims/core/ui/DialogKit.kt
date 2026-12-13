package claims.core.ui

import claims.core.compat.PlatformCompat
import claims.core.locale.MessageService
import org.bukkit.Material
import org.bukkit.entity.Player

/**
 * Reusable Dialog facade with automatic legacy Inventory GUI fallback for MC 1.20.4 - 1.21.5.
 */
class DialogKit(private val messages: MessageService) {

    val supportsNativeDialogs: Boolean
        get() = PlatformCompat.supportsDialogs

    private val paperBackend: PaperDialogKit? by lazy {
        if (supportsNativeDialogs) PaperDialogKit(messages) else null
    }

    fun openConfirmationDialog(
        player: Player,
        titleMiniMessage: String,
        bodyMiniMessage: String,
        confirmLabelMiniMessage: String = "<red>Confirm</red>",
        onConfirm: (Player) -> Unit,
    ) {
        val backend = paperBackend
        if (backend != null) {
            backend.openConfirmationDialog(
                player,
                titleMiniMessage,
                bodyMiniMessage,
                confirmLabelMiniMessage,
                onConfirm
            )
            return
        }
        openConfirmationMenu(player, titleMiniMessage, bodyMiniMessage, onConfirm)
    }

    fun openConfirmationMenu(
        player: Player,
        titleMiniMessage: String,
        bodyMiniMessage: String,
        onConfirm: (Player) -> Unit,
    ) {
        val window = MenuWindow(messages.renderRaw(titleMiniMessage), 3)
        window.fillBorder(Material.GRAY_STAINED_GLASS_PANE)
        window.set(
            11,
            MenuItems.item(
                Material.LIME_CONCRETE,
                messages.raw("ui-confirm-button"),
                bodyMiniMessage.split('\n').map { "<gray>$it</gray>" },
                messages,
            ),
        ) { click ->
            click.player.closeInventory()
            onConfirm(click.player)
        }
        window.set(
            13,
            MenuItems.item(
                Material.PAPER,
                messages.raw("ui-confirmation-required"),
                bodyMiniMessage.split('\n'),
                messages,
            ),
        )
        window.set(
            15,
            MenuItems.item(
                Material.RED_CONCRETE,
                messages.raw("ui-cancel-button"),
                messages.rawList("ui-confirmation-cancel-lore"),
                messages,
            ),
        ) { click ->
            click.player.closeInventory()
        }
        window.open(player)
    }
}
