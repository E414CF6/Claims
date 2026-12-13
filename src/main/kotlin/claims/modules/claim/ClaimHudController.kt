package claims.modules.claim

import claims.api.ClaimEnterEvent
import claims.api.ClaimExitEvent
import claims.core.ClaimsContext
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.entity.Player

/**
 * Coordinates Claim ActionBar HUD rendering, BossBar territory banners, entry/exit events,
 * and live shovel selection preview particles.
 */
class ClaimHudController(
    private val ctx: ClaimsContext,
    private val claimManager: ClaimManager,
    private val visualizer: BoundaryVisualizer,
    private val sessions: ClaimSessionStore,
) {
    fun syncTerritoryState(player: Player) {
        val cfg = ctx.config
        val st = sessions.state(player.uniqueId)
        val claim = claimManager.getClaimAt(player.location)

        if (cfg.livePreviewParticles && player.inventory.itemInMainHand.type == cfg.claimTool) {
            val corner1 = st.pendingCorner1
            if (corner1 != null && corner1.world?.name == player.world.name && st.resizingClaim == null) {
                visualizer.renderSelectionPreview(player, corner1, player.location)
            }
        }

        val prevId = st.lastClaimId
        if (prevId != claim?.id) {
            val prevClaim = prevId?.let { claimManager.getClaimById(it) }
            st.lastClaimId = claim?.id
            if (prevClaim != null) {
                dispatchEvent(ClaimExitEvent(player, prevClaim, claim))
            }
            if (claim != null) {
                dispatchEvent(ClaimEnterEvent(player, claim, prevClaim))
                val greeting = claim.greeting
                if (!greeting.isNullOrBlank() && claim.flag(ClaimFlag.ENTRY_NOTIFY, cfg.defaultFlags)) {
                    val safeGreeting = ctx.messages.escape(greeting)
                    val greetingComp = ctx.messages.renderRaw("<aqua>⚑ $safeGreeting</aqua>")
                    if (cfg.actionBarEnabled && ctx.actionBar.isHudEnabled(player.uniqueId)) {
                        ctx.actionBar.flash(player, greetingComp, 2500L)
                    } else {
                        player.sendMessage(greetingComp)
                    }
                }
            }
        }

        val showBanner = cfg.bossBarTerritoryBanner || st.territoryBanner
        if (claim == null || !showBanner) {
            ctx.bossBar.hide(player, TERRITORY_BAR_KEY)
            return
        }

        val ownerText = if (claim.isAdminClaim) ctx.messages.raw("ui-admin-owner") else claim.ownerName()
        val displayTitle = formatClaimDisplayTitle(claim)
        val isolated = if (claim.isSubclaim && claim.inheritNothing) {
            " " + ctx.messages.raw("hud-badge-isolated")
        } else {
            ""
        }
        val pvpText = if (claim.flag(ClaimFlag.PVP, cfg.defaultFlags)) {
            ctx.messages.raw("bossbar-pvp-on")
        } else {
            ctx.messages.raw("bossbar-pvp-off")
        }

        ctx.bossBar.showOrUpdate(
            player,
            TERRITORY_BAR_KEY,
            ctx.messages.render(
                "bossbar-territory-format",
                placeholders = mapOf("owner" to ownerText, "name" to displayTitle),
                rawPlaceholders = mapOf("isolated" to isolated, "pvp" to pvpText),
            ),
            1.0f,
            if (claim.isAdminClaim) BossBar.Color.YELLOW else BossBar.Color.GREEN,
        )
    }

    fun renderShovelHud(player: Player): Component? {
        val cfg = ctx.config
        if (player.inventory.itemInMainHand.type != cfg.claimTool) return null
        val st = sessions.state(player.uniqueId)
        val available = claimManager.getAvailableClaimBlocks(player.uniqueId)
        val corner = st.pendingCorner1
        if (corner != null && corner.world?.name == player.world.name) {
            val target = player.location
            val w = kotlin.math.abs(target.blockX - corner.blockX) + 1
            val l = kotlin.math.abs(target.blockZ - corner.blockZ) + 1
            val area = w * l
            return ctx.messages.render(
                "shovel-corner-hud",
                mapOf(
                    "x" to corner.blockX,
                    "z" to corner.blockZ,
                    "w" to w,
                    "l" to l,
                    "area" to area,
                    "available" to available,
                )
            )
        }
        return ctx.messages.render(
            "shovel-idle-hud",
            mapOf("mode" to ctx.messages.raw(st.shovelMode.labelKey), "available" to available)
        )
    }

    fun renderTerritoryHud(player: Player): Component {
        val cfg = ctx.config
        val claim = claimManager.getClaimAt(player.location) ?: return ctx.messages.render("wilderness")
        val displayTitle = formatClaimDisplayTitle(claim)
        val lockBadge = if (claim.isSubclaim && claim.inheritNothing) {
            " " + ctx.messages.raw("hud-badge-isolated")
        } else {
            ""
        }

        if (claim.isAdminClaim) {
            return ctx.messages.render(
                "claim-hud-admin",
                placeholders = mapOf("name" to displayTitle),
                rawPlaceholders = mapOf("badge" to lockBadge),
            )
        }

        val perm = claim.effectivePermission(player.uniqueId)
        val badge = when {
            perm == ClaimPermission.OWNER -> ctx.messages.raw("hud-badge-owner")
            perm != null -> ctx.messages.raw("hud-badge-trust")
                .replace("{tier}", ctx.messages.escape(ctx.messages.raw(perm.labelKey)))
            claim.flag(ClaimFlag.PVP, cfg.defaultFlags) -> ctx.messages.raw("hud-badge-pvp")
            else -> ctx.messages.raw("hud-badge-protected")
        } + lockBadge

        return ctx.messages.render(
            "claim-hud",
            placeholders = mapOf("owner" to claim.ownerName(), "name" to displayTitle),
            rawPlaceholders = mapOf("badge" to badge)
        )
    }

    private fun formatClaimDisplayTitle(claim: Claim): String =
        if (claim.isSubclaim && claim.parent != null) {
            "${claim.parent!!.name} › ${claim.name}"
        } else {
            claim.name
        }

    private fun dispatchEvent(event: org.bukkit.event.Event) {
        val srv = runCatching { Bukkit.getServer() }.getOrNull() ?: return
        runCatching { srv.pluginManager.callEvent(event) }
    }

    companion object {
        private const val TERRITORY_BAR_KEY = "territory_banner"
    }
}
