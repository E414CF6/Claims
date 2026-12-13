package claims.modules.claim.ui

import claims.core.config.ClaimsConfig
import claims.core.locale.MessageService
import claims.core.ui.DialogKit
import claims.modules.claim.Claim
import claims.modules.claim.ClaimManager
import claims.modules.claim.ClaimSessionStore
import org.bukkit.entity.Player

/**
 * Dialog facade for claim management, routing to native Paper Dialogs on MC 1.21.6+
 * or falling back cleanly to [ClaimMenus] / [DialogKit] Inventory GUIs on older versions.
 */
class ClaimDialogs(
    private val configProvider: () -> ClaimsConfig,
    private val messages: MessageService,
    private val claimManager: ClaimManager,
    private val sessions: ClaimSessionStore,
    private val dialogKit: DialogKit,
    private val menusProvider: () -> ClaimMenus,
) {
    private val paperBackend: PaperClaimDialogs? by lazy {
        if (dialogKit.supportsNativeDialogs) {
            PaperClaimDialogs(
                configProvider = configProvider,
                messages = messages,
                claimManager = claimManager,
                sessions = sessions,
                onReopenClaimDetail = { player, claim -> menusProvider().openClaimDetail(player, claim) },
                onReopenTrustMenu = { player, claim -> menusProvider().openClaimTrustMenu(player, claim, 0) },
            )
        } else {
            null
        }
    }

    fun openClaimSettingsDialog(player: Player, claim: Claim) {
        val backend = paperBackend
        if (backend != null) {
            backend.openClaimSettingsDialog(player, claim)
        } else {
            menusProvider().openClaimFlagsMenu(player, claim)
        }
    }

    fun openTrustAddDialog(player: Player, claim: Claim) {
        val backend = paperBackend
        if (backend != null) {
            backend.openTrustAddDialog(player, claim)
        } else {
            menusProvider().openTrustSelectPlayerMenu(player, claim, 0)
        }
    }

    fun openTransferClaimDialog(player: Player, claim: Claim) {
        val backend = paperBackend
        if (backend != null) {
            backend.openTransferClaimDialog(player, claim)
        } else {
            menusProvider().openTransferSelectPlayerMenu(player, claim, 0)
        }
    }

    fun openSubclaimSettingsDialog(player: Player, subclaim: Claim) {
        val backend = paperBackend
        if (backend != null) {
            backend.openSubclaimSettingsDialog(player, subclaim)
        } else {
            menusProvider().openClaimFlagsMenu(player, subclaim)
        }
    }

    fun openAdminClaimBlocksDialog(player: Player) {
        val backend = paperBackend
        if (backend != null) {
            backend.openAdminClaimBlocksDialog(player)
        } else {
            menusProvider().openAdminClaimBlocksMenu(player, 0)
        }
    }
}
