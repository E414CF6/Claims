package claims.modules.claim.ui

import claims.core.config.ClaimsConfig
import claims.core.locale.MessageService
import claims.modules.claim.*
import io.papermc.paper.dialog.Dialog
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.input.DialogInput
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput
import io.papermc.paper.registry.data.dialog.type.DialogType
import net.kyori.adventure.text.event.ClickCallback
import org.bukkit.entity.Player

/**
 * Isolated Paper 1.21.6+ / 26.x Dialog definitions for the Claim module.
 */
internal class PaperClaimDialogs(
    private val configProvider: () -> ClaimsConfig,
    private val messages: MessageService,
    private val claimManager: ClaimManager,
    private val sessions: ClaimSessionStore,
    private val onReopenClaimDetail: (Player, Claim) -> Unit,
    private val onReopenTrustMenu: (Player, Claim) -> Unit,
) {
    private fun oneShotOptions(): ClickCallback.Options =
        ClickCallback.Options.builder().uses(1).build()

    private fun isBypassing(player: Player): Boolean =
        sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")

    private fun buildFlagInputs(claim: Claim, defaults: Map<ClaimFlag, Boolean>): List<DialogInput> =
        ClaimFlag.entries.map { flag ->
            DialogInput.bool(flag.key, messages.render("dialog-flag-${flag.key}"))
                .initial(claim.flag(flag, defaults))
                .onTrue("true")
                .onFalse("false")
                .build()
        }

    fun openClaimSettingsDialog(player: Player, claim: Claim) {
        val cfg = configProvider()
        val inputs = listOf(
            DialogInput.text("name", messages.render("dialog-settings-name-label"))
                .width(260)
                .initial(claim.name)
                .maxLength(48)
                .build(),
            DialogInput.text("greeting", messages.render("dialog-settings-greeting-label"))
                .width(260)
                .initial(claim.greeting ?: "")
                .maxLength(100)
                .build(),
        ) + buildFlagInputs(claim, cfg.defaultFlags)

        val saveBtn = ActionButton.builder(messages.render("dialog-settings-save-btn"))
            .width(140)
            .action(DialogAction.customClick({ response, audience ->
                val p = audience as? Player ?: return@customClick
                val live = claimManager.getClaimById(claim.id)
                if (live == null) {
                    messages.send(p, "not-in-claim")
                    return@customClick
                }
                if (!live.hasPermission(p.uniqueId, ClaimPermission.MANAGE, isBypassing(p))) {
                    messages.send(p, "deny-manage", mapOf("owner" to live.ownerName()))
                    return@customClick
                }
                val newName = response.getText("name")?.trim()?.takeIf { it.isNotEmpty() } ?: live.name
                val newGreeting = response.getText("greeting")?.trim()
                claimManager.updateMetadata(live, newName, newGreeting)

                for (flag in ClaimFlag.entries) {
                    response.getBoolean(flag.key)?.let { claimManager.setFlag(live, flag, it) }
                }

                messages.send(p, "dialog-settings-saved", mapOf("name" to live.name))
                onReopenClaimDetail(p, live)
            }, oneShotOptions()))
            .build()

        val cancelBtn = ActionButton.builder(messages.render("ui-close-plain")).width(110).build()

        val dialog = Dialog.create { factory ->
            factory.empty()
                .base(
                    DialogBase.builder(messages.render("dialog-settings-title"))
                        .canCloseWithEscape(true)
                        .body(
                            listOf(
                                DialogBody.plainMessage(
                                    messages.render(
                                        "dialog-settings-body",
                                        mapOf(
                                            "id" to claim.id,
                                            "w" to claim.bounds.width,
                                            "l" to claim.bounds.length,
                                            "area" to claim.bounds.area,
                                        )
                                    )
                                )
                            )
                        )
                        .inputs(inputs)
                        .build()
                )
                .type(DialogType.confirmation(saveBtn, cancelBtn))
        }
        player.showDialog(dialog)
    }

    fun openTrustAddDialog(player: Player, claim: Claim) {
        val tierOptions = listOf(
            SingleOptionDialogInput.OptionEntry.create(
                "ACCESS",
                messages.render("dialog-trust-opt-access"),
                false
            ),
            SingleOptionDialogInput.OptionEntry.create(
                "CONTAINER",
                messages.render("dialog-trust-opt-container"),
                false
            ),
            SingleOptionDialogInput.OptionEntry.create(
                "BUILD",
                messages.render("dialog-trust-opt-build"),
                true
            ),
            SingleOptionDialogInput.OptionEntry.create(
                "MANAGE",
                messages.render("dialog-trust-opt-manage"),
                false
            )
        )

        val inputs = listOf(
            DialogInput.text("target", messages.render("dialog-trust-target-label"))
                .width(240)
                .initial("")
                .maxLength(32)
                .build(),
            DialogInput.singleOption("tier", messages.render("dialog-trust-tier-label"), tierOptions)
                .width(240)
                .build()
        )

        val confirmBtn = ActionButton.builder(messages.render("dialog-trust-confirm-btn"))
            .width(130)
            .action(DialogAction.customClick({ response, audience ->
                val p = audience as? Player ?: return@customClick
                val live = claimManager.getClaimById(claim.id)
                if (live == null) {
                    messages.send(p, "not-in-claim")
                    return@customClick
                }
                if (!live.hasPermission(p.uniqueId, ClaimPermission.MANAGE, isBypassing(p))) {
                    messages.send(p, "deny-manage", mapOf("owner" to live.ownerName()))
                    return@customClick
                }
                val rawTarget = response.getText("target")?.trim().orEmpty()
                if (rawTarget.isEmpty()) {
                    messages.send(p, "dialog-enter-player-name")
                    return@customClick
                }
                val tierName = response.getText("tier") ?: "BUILD"
                val perm = runCatching { ClaimPermission.valueOf(tierName) }.getOrDefault(ClaimPermission.BUILD)
                val (key, displayTarget) = if (rawTarget.equals("public", ignoreCase = true)) {
                    Claim.PUBLIC_KEY to "public"
                } else {
                    val offline = resolveKnownPlayer(rawTarget)
                    if (offline == null) {
                        messages.send(p, "player-not-found", mapOf("target" to rawTarget))
                        return@customClick
                    }
                    offline.uniqueId.toString() to (offline.name ?: rawTarget)
                }
                if (claimManager.setTrust(live, key, perm)) {
                    messages.send(
                        p,
                        "trust-updated",
                        mapOf("target" to displayTarget, "level" to messages.raw(perm.labelKey))
                    )
                    onReopenTrustMenu(p, live)
                } else {
                    messages.send(p, "claim-cancelled-by-plugin")
                }
            }, oneShotOptions()))
            .build()

        val cancelBtn = ActionButton.builder(messages.render("ui-cancel-plain")).width(100).build()

        val dialog = Dialog.create { factory ->
            factory.empty()
                .base(
                    DialogBase.builder(messages.render("dialog-trust-title"))
                        .canCloseWithEscape(true)
                        .body(
                            listOf(
                                DialogBody.plainMessage(
                                    messages.render("dialog-trust-body", mapOf("name" to claim.name))
                                )
                            )
                        )
                        .inputs(inputs)
                        .build()
                )
                .type(DialogType.confirmation(confirmBtn, cancelBtn))
        }
        player.showDialog(dialog)
    }

    fun openTransferClaimDialog(player: Player, claim: Claim) {
        val input = DialogInput.text("target", messages.render("dialog-transfer-target-label"))
            .width(240)
            .initial("")
            .maxLength(32)
            .build()

        val confirmBtn = ActionButton.builder(messages.render("dialog-transfer-confirm-btn"))
            .width(150)
            .action(DialogAction.customClick({ response, audience ->
                val p = audience as? Player ?: return@customClick
                val live = claimManager.getClaimById(claim.id)
                if (live == null) {
                    messages.send(p, "not-in-claim")
                    return@customClick
                }
                if (live.ownerId != p.uniqueId && !isBypassing(p)) {
                    messages.send(p, "deny-manage", mapOf("owner" to live.ownerName()))
                    return@customClick
                }
                val targetName = response.getText("target")?.trim().orEmpty()
                if (targetName.isEmpty()) {
                    messages.send(p, "dialog-enter-player-name")
                    return@customClick
                }
                val offline = resolveKnownPlayer(targetName)
                if (offline == null) {
                    messages.send(p, "player-not-found", mapOf("target" to targetName))
                    return@customClick
                }
                if (claimManager.transferClaim(live, offline.uniqueId)) {
                    messages.send(p, "claim-transferred", mapOf("target" to (offline.name ?: targetName)))
                } else {
                    messages.send(p, "claim-cancelled-by-plugin")
                }
            }, oneShotOptions()))
            .build()

        val cancelBtn = ActionButton.builder(messages.render("ui-cancel-plain")).width(100).build()

        val dialog = Dialog.create { factory ->
            factory.empty()
                .base(
                    DialogBase.builder(messages.render("dialog-transfer-title"))
                        .canCloseWithEscape(true)
                        .body(
                            listOf(
                                DialogBody.plainMessage(
                                    messages.render("dialog-transfer-body", mapOf("name" to claim.name))
                                )
                            )
                        )
                        .inputs(listOf(input))
                        .build()
                )
                .type(DialogType.confirmation(confirmBtn, cancelBtn))
        }
        player.showDialog(dialog)
    }

    fun openSubclaimSettingsDialog(player: Player, subclaim: Claim) {
        val cfg = configProvider()
        val inputs = listOf(
            DialogInput.text("name", messages.render("dialog-subclaim-name-label"))
                .width(240)
                .initial(subclaim.name)
                .maxLength(48)
                .build(),
            DialogInput.bool("inheritNothing", messages.render("dialog-subclaim-isolate-label"))
                .initial(subclaim.inheritNothing)
                .onTrue("true")
                .onFalse("false")
                .build()
        ) + buildFlagInputs(subclaim, cfg.defaultFlags)

        val saveBtn = ActionButton.builder(messages.render("dialog-subclaim-save-btn"))
            .width(120)
            .action(DialogAction.customClick({ response, audience ->
                val p = audience as? Player ?: return@customClick
                val live = claimManager.getClaimById(subclaim.id)
                if (live == null) {
                    messages.send(p, "not-in-claim")
                    return@customClick
                }
                if (!live.hasPermission(p.uniqueId, ClaimPermission.MANAGE, isBypassing(p))) {
                    messages.send(p, "deny-manage", mapOf("owner" to live.ownerName()))
                    return@customClick
                }
                val newName = response.getText("name")?.trim()?.takeIf { it.isNotEmpty() } ?: live.name
                val isolate = response.getBoolean("inheritNothing") ?: live.inheritNothing
                claimManager.updateMetadata(live, newName, live.greeting, isolate)

                for (flag in ClaimFlag.entries) {
                    val newVal = response.getBoolean(flag.key) ?: continue
                    val currentVal = live.flag(flag, cfg.defaultFlags)
                    if (newVal != currentVal || live.flags.containsKey(flag)) {
                        claimManager.setFlag(live, flag, newVal)
                    }
                }
                val stateLabel = messages.raw(if (isolate) "state-isolated" else "state-inheriting")
                messages.send(p, "subclaim-restricted", mapOf("state" to stateLabel))
                onReopenClaimDetail(p, live)
            }, oneShotOptions()))
            .build()

        val cancelBtn = ActionButton.builder(messages.render("ui-cancel-plain")).width(100).build()

        val dialog = Dialog.create { factory ->
            factory.empty()
                .base(
                    DialogBase.builder(messages.render("dialog-subclaim-title"))
                        .canCloseWithEscape(true)
                        .body(
                            listOf(
                                DialogBody.plainMessage(
                                    messages.render(
                                        "dialog-subclaim-body",
                                        mapOf("parent" to (subclaim.parent?.name ?: "-"))
                                    )
                                )
                            )
                        )
                        .inputs(inputs)
                        .build()
                )
                .type(DialogType.confirmation(saveBtn, cancelBtn))
        }
        player.showDialog(dialog)
    }

    fun openAdminClaimBlocksDialog(player: Player) {
        val inputs = listOf(
            DialogInput.text("target", messages.render("dialog-admin-blocks-target-label"))
                .width(240)
                .initial(player.name)
                .maxLength(32)
                .build(),
            DialogInput.numberRange(
                "amount",
                messages.render("dialog-admin-blocks-amount-label"),
                -5000f,
                10000f
            )
                .width(240)
                .labelFormat("%s: %s")
                .initial(500f)
                .step(100f)
                .build()
        )

        val applyBtn = ActionButton.builder(messages.render("dialog-admin-blocks-apply-btn"))
            .width(150)
            .action(DialogAction.customClick({ response, audience ->
                val p = audience as? Player ?: return@customClick
                if (!p.hasPermission("claims.admin")) {
                    messages.send(p, "no-permission")
                    return@customClick
                }
                val targetName = response.getText("target")?.trim().orEmpty()
                if (targetName.isEmpty()) return@customClick
                val delta = response.getFloat("amount")?.toInt() ?: 0
                val offline = resolveKnownPlayer(targetName)
                if (offline == null) {
                    messages.send(p, "player-not-found", mapOf("target" to targetName))
                    return@customClick
                }
                claimManager.addBonusBlocks(offline.uniqueId, delta)
                val data = claimManager.getOrCreatePlayerData(offline.uniqueId)
                val avail = claimManager.getAvailableClaimBlocks(offline.uniqueId)
                messages.send(
                    p,
                    "claim-blocks-adjusted",
                    mapOf("target" to (offline.name ?: targetName), "bonus" to data.bonusBlocks, "available" to avail)
                )
            }, oneShotOptions()))
            .build()

        val cancelBtn = ActionButton.builder(messages.render("ui-close-plain")).width(100).build()

        val dialog = Dialog.create { factory ->
            factory.empty()
                .base(
                    DialogBase.builder(messages.render("dialog-admin-blocks-title"))
                        .canCloseWithEscape(true)
                        .body(
                            listOf(
                                DialogBody.plainMessage(
                                    messages.render("dialog-admin-blocks-body")
                                )
                            )
                        )
                        .inputs(inputs)
                        .build()
                )
                .type(DialogType.confirmation(applyBtn, cancelBtn))
        }
        player.showDialog(dialog)
    }
}
