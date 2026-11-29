package claims.modules.claim

import claims.core.ClaimsContext
import claims.core.command.CommandRegistry
import claims.core.command.SubcommandTabCompleter
import claims.core.module.FeatureModule
import claims.modules.claim.ui.ClaimDialogs
import claims.modules.claim.ui.ClaimMenus
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.block.BlockFace
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.event.Listener

/**
 * Feature module providing land claims, hierarchical trusts, subclaims, boundary visualization,
 * ActionBar/BossBar territory HUDs, protection listeners, and `/claims` subcommands.
 */
class ClaimModule(private val ctx: ClaimsContext) : FeatureModule {
    override val id: String = "claim"
    override val description: String = "Land claims, trust matrix, subclaims, and territory protection"

    val repository = ClaimRepository(ctx.database)
    val claimManager = ClaimManager(ctx.scheduler, repository) { ctx.config }
    val boundaryVisualizer = BoundaryVisualizer(ctx.scheduler) { ctx.config }
    val sessions = ClaimSessionStore()
    val toolService = ClaimToolService(
        { ctx.config },
        ctx.messages,
        claimManager,
        boundaryVisualizer,
        ctx.actionBar,
        ctx.bossBar,
        sessions,
    )

    val dialogs: ClaimDialogs = ClaimDialogs(
        { ctx.config },
        ctx.messages,
        claimManager,
        sessions,
        ctx.dialogs,
    ) { menus }

    val menus: ClaimMenus = ClaimMenus(
        ctx.scheduler,
        { ctx.config },
        ctx.messages,
        claimManager,
        boundaryVisualizer,
        ctx.actionBar,
        ctx.bossBar,
        sessions,
        ctx.dialogs,
    ) { dialogs }

    override fun onEnable() {
        claimManager.loadAll()
        claimManager.startAccrualTask()

        // Keep BossBar territory banner and entry greeting tracking active even if ActionBar HUD is off.
        ctx.actionBar.registerTickHook("claim_territory_sync") { player ->
            syncTerritoryState(player)
        }

        // Register claim tool & territory HUD providers into reusable ActionBarService
        ctx.actionBar.registerHudProvider("claim_tool", priority = 50) { player ->
            renderShovelHud(player)
        }
        ctx.actionBar.registerHudProvider("claim_territory", priority = 10) { player ->
            renderTerritoryHud(player)
        }
    }

    override fun onReload() {
        claimManager.startAccrualTask()
    }

    override fun onDisable() {
        ctx.actionBar.unregisterTickHook("claim_territory_sync")
        ctx.actionBar.unregisterHudProvider("claim_tool")
        ctx.actionBar.unregisterHudProvider("claim_territory")
        boundaryVisualizer.clearAll()
        claimManager.stopAccrualTask()
    }

    override fun listeners(): List<Listener> = listOf(
        ProtectionListener(
            ctx.scheduler,
            { ctx.config },
            ctx.messages,
            claimManager,
            toolService,
            boundaryVisualizer,
            ctx.actionBar,
            ctx.bossBar,
            sessions,
        )
    )

    override fun registerSubcommands(registry: CommandRegistry) {
        val playerSuggest = SubcommandTabCompleter { _, args ->
            if (args.size <= 1) {
                val prefix = args.firstOrNull().orEmpty()
                Bukkit.getOnlinePlayers().map { it.name }.filter { it.startsWith(prefix, ignoreCase = true) }
            } else emptyList()
        }

        val untrustCompleter = SubcommandTabCompleter { sender, args ->
            if (args.size <= 1) {
                val prefix = args.firstOrNull().orEmpty()
                val candidates = LinkedHashSet<String>()
                if (sender is Player) {
                    val claim = claimManager.getClaimAt(sender.location)
                    if (claim != null) {
                        for (key in claim.trusts.keys) {
                            if (key == Claim.PUBLIC_KEY) {
                                candidates += "public"
                            } else {
                                runCatching { Bukkit.getOfflinePlayer(java.util.UUID.fromString(key)).name }
                                    .getOrNull()
                                    ?.let { candidates += it }
                            }
                        }
                    }
                }
                candidates += Bukkit.getOnlinePlayers().map { it.name }
                candidates += "public"
                candidates += "all"
                candidates.filter { it.startsWith(prefix, ignoreCase = true) }
            } else emptyList()
        }

        val trustCompleter = SubcommandTabCompleter { _, args ->
            when (args.size) {
                0, 1 -> {
                    val prefix = args.firstOrNull().orEmpty()
                    (Bukkit.getOnlinePlayers().map { it.name } + "public").filter {
                        it.startsWith(prefix, ignoreCase = true)
                    }
                }

                2 -> listOf("access", "container", "build", "manage").filter {
                    it.startsWith(args[1], ignoreCase = true)
                }

                else -> emptyList()
            }
        }

        registry.registerSubcommand(
            name = "claim",
            description = "Create a land claim centered on your position",
            permission = "claims.claim",
            tabCompleter = SubcommandTabCompleter { _, args ->
                if (args.size <= 1) {
                    val prefix = args.firstOrNull().orEmpty()
                    listOf("5", "7", "10", "15", "20").filter { it.startsWith(prefix) }
                } else emptyList()
            },
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val cfg = ctx.config
            val radius = if (args.isNotEmpty()) {
                val parsed = args[0].toIntOrNull()
                if (parsed == null) {
                    ctx.messages.send(player, "invalid-integer")
                    return@registerSubcommand true
                }
                parsed.coerceIn(2, 128)
            } else {
                cfg.autoClaimRadius
            }
            val loc = player.location
            val bounds = BoundingBox.ofCorners(
                loc.world.name,
                loc.blockX - radius,
                loc.world.minHeight,
                loc.blockZ - radius,
                loc.blockX + radius,
                loc.world.maxHeight - 1,
                loc.blockZ + radius
            )
            val bypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            when (val result = claimManager.createClaim(player.uniqueId, bounds, isAdminBypass = bypass)) {
                is ClaimResult.Success -> {
                    boundaryVisualizer.showClaim(player, result.claim)
                    ctx.messages.send(
                        player,
                        "claim-created",
                        mapOf(
                            "w" to result.claim.bounds.width,
                            "l" to result.claim.bounds.length,
                            "area" to result.claim.bounds.area
                        )
                    )
                }

                is ClaimResult.Failure -> reportClaimFailure(player, result)
            }
            true
        }

        registry.registerSubcommand(
            name = "info",
            description = "Inspect the claim at your current position",
            permission = "claims.use",
            aliases = listOf("inspect"),
            standaloneByDefault = false,
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            toolService.handleInspectStick(player, player.location)
            true
        }

        registry.registerSubcommand(
            name = "list",
            description = "Browse claims you own or are trusted in",
            permission = "claims.use",
            aliases = listOf("claimslist"),
            standaloneByDefault = false,
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            menus.openClaimList(player)
            true
        }

        registry.registerSubcommand(
            name = "settings",
            description = "Edit settings and flags for the current claim",
            permission = "claims.claim",
            aliases = listOf("flags", "claimsettings"),
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null) {
                ctx.messages.send(player, "not-in-claim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, adminBypass)) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            if (claim.isSubclaim) {
                dialogs.openSubclaimSettingsDialog(player, claim)
            } else {
                dialogs.openClaimSettingsDialog(player, claim)
            }
            true
        }

        registry.registerSubcommand(
            name = "rename",
            description = "Rename the claim you are standing in",
            permission = "claims.claim",
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null) {
                ctx.messages.send(player, "not-in-claim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, adminBypass)) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            val newName = args.joinToString(" ").trim().take(48)
            if (newName.isEmpty()) {
                ctx.messages.sendRaw(player, "<yellow>Usage: /claims rename <name></yellow>")
                return@registerSubcommand true
            }
            claimManager.updateMetadata(claim, newName, claim.greeting)
            ctx.messages.send(player, "claim-renamed", mapOf("name" to newName))
            true
        }

        registry.registerSubcommand(
            name = "greeting",
            description = "Set or clear the entry greeting for the current claim",
            permission = "claims.claim",
            tabCompleter = SubcommandTabCompleter { _, args ->
                if (args.size <= 1) listOf("clear").filter { it.startsWith(args.firstOrNull().orEmpty(), true) }
                else emptyList()
            },
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null) {
                ctx.messages.send(player, "not-in-claim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, adminBypass)) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            if (args.isEmpty()) {
                ctx.messages.sendRaw(player, "<yellow>Usage: /claims greeting <message|clear></yellow>")
                return@registerSubcommand true
            }
            if (args.size == 1 && args[0].equals("clear", ignoreCase = true)) {
                claimManager.updateMetadata(claim, claim.name, null)
                ctx.messages.send(player, "claim-greeting-cleared")
                return@registerSubcommand true
            }
            val greeting = args.joinToString(" ").trim().take(100)
            claimManager.updateMetadata(claim, claim.name, greeting)
            ctx.messages.send(player, "claim-greeting-updated", mapOf("greeting" to greeting))
            true
        }

        registry.registerSubcommand(
            name = "trust",
            description = "Grant claim permissions to a player",
            permission = "claims.claim",
            aliases = listOf("tr"),
            tabCompleter = trustCompleter,
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null) {
                ctx.messages.send(player, "not-in-claim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, adminBypass)) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            if (args.isEmpty()) {
                dialogs.openTrustAddDialog(player, claim)
                return@registerSubcommand true
            }
            val targetName = args[0]
            val perm = if (args.size >= 2) {
                ClaimPermission.parse(args[1]) ?: run {
                    ctx.messages.sendRaw(
                        player,
                        "<yellow>Usage: /claims trust <player|public> [access|container|build|manage]</yellow>"
                    )
                    return@registerSubcommand true
                }
            } else {
                ClaimPermission.BUILD
            }
            val (key, displayTarget) = if (targetName.equals("public", ignoreCase = true)) {
                Claim.PUBLIC_KEY to "public"
            } else {
                val offline = resolveKnownPlayer(targetName)
                if (offline == null) {
                    ctx.messages.send(player, "player-not-found", mapOf("target" to targetName))
                    return@registerSubcommand true
                }
                offline.uniqueId.toString() to (offline.name ?: targetName)
            }
            claimManager.setTrust(claim, key, perm)
            ctx.messages.send(player, "trust-updated", mapOf("target" to displayTarget, "level" to perm.displayName))
            true
        }

        registry.registerSubcommand(
            name = "untrust",
            description = "Revoke a player's claim permissions",
            permission = "claims.claim",
            aliases = listOf("ut"),
            tabCompleter = untrustCompleter,
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null) {
                ctx.messages.send(player, "not-in-claim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, adminBypass)) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            val targetName = args.firstOrNull()
            if (targetName == null) {
                menus.openClaimTrustMenu(player, claim)
                return@registerSubcommand true
            }
            if (targetName.equals("all", ignoreCase = true)) {
                claimManager.removeAllTrusts(claim)
                ctx.messages.send(player, "trust-cleared-all")
                return@registerSubcommand true
            }
            val key = if (targetName.equals("public", ignoreCase = true)) {
                Claim.PUBLIC_KEY
            } else {
                resolveKnownPlayer(targetName)?.uniqueId?.toString()
                    ?: claim.trusts.keys.firstOrNull { k ->
                        k != Claim.PUBLIC_KEY && runCatching {
                            Bukkit.getOfflinePlayer(java.util.UUID.fromString(k)).name.equals(
                                targetName,
                                ignoreCase = true
                            )
                        }.getOrDefault(false)
                    }
            }
            if (key == null) {
                ctx.messages.send(player, "player-not-found", mapOf("target" to targetName))
                return@registerSubcommand true
            }
            if (!claim.trusts.containsKey(key)) {
                ctx.messages.sendRaw(
                    player,
                    "<gray><white>${ctx.messages.escape(targetName)}</white> is not trusted in this claim.</gray>"
                )
                return@registerSubcommand true
            }
            claimManager.removeTrust(claim, key)
            ctx.messages.send(player, "trust-removed", mapOf("target" to targetName))
            true
        }

        registry.registerSubcommand(
            name = "extend",
            description = "Extend or shrink the current claim in your facing direction",
            permission = "claims.claim",
            aliases = listOf("extendclaim", "expandclaim", "expand"),
            nonStandaloneAliases = listOf("extend", "expand"),
            tabCompleter = SubcommandTabCompleter { _, args ->
                if (args.size <= 1) {
                    val prefix = args.firstOrNull().orEmpty()
                    listOf("5", "10", "20", "-5").filter { it.startsWith(prefix) }
                } else emptyList()
            },
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null) {
                ctx.messages.send(player, "not-in-claim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, adminBypass)) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            val amount = args.firstOrNull()?.toIntOrNull()
            if (amount == null || amount == 0) {
                ctx.messages.sendRaw(
                    player,
                    "<yellow>Usage: /extendclaim <blocks> (expands or shrinks in the direction you face)</yellow>"
                )
                return@registerSubcommand true
            }
            val facing = cardinalFacing(player.location.yaw)
            when (val res = claimManager.extendClaimInDirection(claim, facing, amount, adminBypass)) {
                is ClaimResult.Success -> {
                    boundaryVisualizer.showClaim(player, res.claim)
                    ctx.messages.send(
                        player,
                        "claim-resized",
                        mapOf(
                            "w" to res.claim.bounds.width,
                            "l" to res.claim.bounds.length,
                            "area" to res.claim.bounds.area
                        )
                    )
                }

                is ClaimResult.Failure -> reportClaimFailure(player, res)
            }
            true
        }

        registry.registerSubcommand(
            name = "transfer",
            description = "Transfer ownership of the current claim",
            permission = "claims.claim",
            aliases = listOf("transferclaim"),
            tabCompleter = playerSuggest,
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim =
                claimManager.getTopLevelClaimAt(player.world.name, player.location.blockX, player.location.blockZ)
            if (claim == null) {
                ctx.messages.send(player, "not-in-claim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (claim.ownerId != player.uniqueId && !adminBypass) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            val targetName = args.firstOrNull()
            if (targetName == null) {
                dialogs.openTransferClaimDialog(player, claim)
                return@registerSubcommand true
            }
            val offline = resolveKnownPlayer(targetName)
            if (offline == null) {
                ctx.messages.send(player, "player-not-found", mapOf("target" to targetName))
                return@registerSubcommand true
            }
            val resolvedName = offline.name ?: targetName
            val safeClaimName = ctx.messages.escape(claim.name)
            val safeResolvedName = ctx.messages.escape(resolvedName)
            ctx.dialogs.openConfirmationDialog(
                player,
                "<gold><bold>Confirm Ownership Transfer</bold></gold>",
                "<gray>Transfer ownership of <white>$safeClaimName</white> to <white>$safeResolvedName</white>?</gray>",
                "<gold>Transfer</gold>"
            ) { p ->
                val live = claimManager.getClaimById(claim.id)
                val bypass = sessions.state(p.uniqueId).adminBypass && p.hasPermission("claims.admin")
                if (live == null) {
                    ctx.messages.send(p, "not-in-claim")
                    return@openConfirmationDialog
                }
                if (live.ownerId != p.uniqueId && !bypass) {
                    ctx.actionBar.sendDenial(p, "deny-manage", mapOf("owner" to live.ownerName()))
                    return@openConfirmationDialog
                }
                claimManager.transferClaim(live, offline.uniqueId)
                ctx.messages.send(p, "claim-transferred", mapOf("target" to resolvedName))
            }
            true
        }

        registry.registerSubcommand(
            name = "restrict",
            description = "Toggle permission inheritance isolation on a subclaim",
            permission = "claims.claim",
            aliases = listOf("restrictsubclaim", "rsc"),
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null || !claim.isSubclaim) {
                ctx.messages.send(player, "must-be-in-subclaim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, adminBypass)) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            val next = !claim.inheritNothing
            claimManager.updateMetadata(claim, claim.name, claim.greeting, next)
            ctx.messages.send(player, "subclaim-restricted", mapOf("state" to if (next) "Isolated" else "Inheriting"))
            true
        }

        registry.registerSubcommand(
            name = "abandon",
            description = "Abandon the current claim",
            permission = "claims.claim",
            aliases = listOf("abandonclaim", "unclaim"),
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null) {
                ctx.messages.send(player, "not-in-claim")
                return@registerSubcommand true
            }
            val adminBypass = sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")
            if (claim.ownerId != player.uniqueId && !adminBypass) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            val safeClaimName = ctx.messages.escape(claim.name)
            ctx.dialogs.openConfirmationDialog(
                player,
                "<red><bold>Abandon Claim</bold></red>",
                "<gray>Are you sure you want to abandon <white>$safeClaimName</white>?</gray>",
                "<red>Abandon</red>"
            ) { p ->
                val live = claimManager.getClaimById(claim.id)
                val bypass = sessions.state(p.uniqueId).adminBypass && p.hasPermission("claims.admin")
                if (live == null) {
                    ctx.messages.send(p, "not-in-claim")
                    return@openConfirmationDialog
                }
                if (live.ownerId != p.uniqueId && !bypass) {
                    ctx.actionBar.sendDenial(p, "deny-manage", mapOf("owner" to live.ownerName()))
                    return@openConfirmationDialog
                }
                val refund = claimManager.deleteClaim(live)
                boundaryVisualizer.clear(p)
                ctx.messages.send(p, "claim-abandoned", mapOf("refund" to refund))
            }
            true
        }

        registry.registerSubcommand(
            name = "abandonall",
            description = "Abandon all claims you own",
            permission = "claims.claim",
            aliases = listOf("abandonallclaims"),
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val owned = claimManager.getPlayerClaims(player.uniqueId)
            if (owned.isEmpty()) {
                ctx.messages.send(player, "no-claims-owned")
                return@registerSubcommand true
            }
            ctx.dialogs.openConfirmationDialog(
                player,
                "<red><bold>Abandon All Claims</bold></red>",
                "<gray>Permanently abandon all <white>${owned.size}</white> claims you own.\nAre you sure you want to continue?</gray>",
                "<red>Abandon All</red>"
            ) { p ->
                val (count, refund) = claimManager.deleteAllPlayerClaims(p.uniqueId)
                boundaryVisualizer.clear(p)
                ctx.messages.send(p, "claims-abandoned-all", mapOf("count" to count, "refund" to refund))
            }
            true
        }

        registry.registerSubcommand(
            name = "subdivide",
            description = "Toggle subclaim shovel mode",
            permission = "claims.claim",
            aliases = listOf("subdivideclaims", "sc"),
            nonStandaloneAliases = listOf("sc"),
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val st = sessions.state(player.uniqueId)
            st.shovelMode = if (st.shovelMode == ShovelMode.SUBDIVIDE) ShovelMode.BASIC else ShovelMode.SUBDIVIDE
            ctx.actionBar.tickPlayer(player)
            ctx.messages.send(player, "mode-switched", mapOf("mode" to st.shovelMode.label))
            true
        }

        registry.registerSubcommand(
            name = "adminclaims",
            description = "Toggle admin claim shovel mode",
            permission = "claims.admin",
            aliases = listOf("ac"),
            nonStandaloneAliases = listOf("ac"),
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val st = sessions.state(player.uniqueId)
            st.shovelMode = if (st.shovelMode == ShovelMode.ADMIN) ShovelMode.BASIC else ShovelMode.ADMIN
            ctx.actionBar.tickPlayer(player)
            ctx.messages.send(player, "mode-switched-admin", mapOf("mode" to st.shovelMode.label))
            true
        }

        registry.registerSubcommand(
            name = "adjustblocks",
            description = "Adjust bonus claim blocks for a player",
            permission = "claims.admin",
            aliases = listOf("adjustclaimblocks", "acb"),
            tabCompleter = SubcommandTabCompleter { _, args ->
                when (args.size) {
                    0, 1 -> Bukkit.getOnlinePlayers().map { it.name }
                        .filter { it.startsWith(args.firstOrNull().orEmpty(), ignoreCase = true) }

                    2 -> listOf("100", "500", "1000", "-500")
                        .filter { it.startsWith(args[1]) }

                    else -> emptyList()
                }
            },
        ) { sender, args ->
            if (args.size < 2) {
                val player = sender as? Player
                if (player != null) {
                    dialogs.openAdminClaimBlocksDialog(player)
                } else {
                    ctx.messages.sendRaw(sender, "<yellow>Usage: /adjustclaimblocks <player> <amount></yellow>")
                }
                return@registerSubcommand true
            }
            val targetName = args[0]
            val delta = args[1].toIntOrNull()
            if (delta == null) {
                ctx.messages.send(sender, "invalid-integer")
                return@registerSubcommand true
            }
            val offline = resolveKnownPlayer(targetName)
            if (offline == null) {
                ctx.messages.send(sender, "player-not-found", mapOf("target" to targetName))
                return@registerSubcommand true
            }
            claimManager.addBonusBlocks(offline.uniqueId, delta)
            val data = claimManager.getOrCreatePlayerData(offline.uniqueId)
            val avail = claimManager.getAvailableClaimBlocks(offline.uniqueId)
            ctx.messages.send(
                sender,
                "claim-blocks-adjusted",
                mapOf("target" to (offline.name ?: targetName), "bonus" to data.bonusBlocks, "available" to avail)
            )
            true
        }

        registry.registerSubcommand(
            name = "trapped",
            description = "Escape to nearby wilderness if trapped inside a claim",
            permission = "claims.use",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim =
                claimManager.getTopLevelClaimAt(player.world.name, player.location.blockX, player.location.blockZ)
            if (claim == null || claim.hasPermission(player.uniqueId, ClaimPermission.BUILD, false)) {
                ctx.messages.send(player, "trapped-not-needed")
                return@registerSubcommand true
            }
            val b = claim.bounds
            val loc = player.location
            val world = player.world
            val best = findNearestWildernessCandidate(world.name, b, loc)
            if (best == null) {
                ctx.messages.send(player, "trapped-no-safe-spot")
                return@registerSubcommand true
            }
            ctx.scheduler.runAtLocation(best) {
                val dest = findSafeTeleportLocation(world, best.blockX, best.blockZ, loc.blockY)
                if (dest == null) {
                    ctx.messages.send(player, "trapped-no-safe-spot")
                    return@runAtLocation
                }
                player.teleportAsync(dest)
                ctx.messages.send(player, "trapped-success")
            }
            true
        }

        registry.registerSubcommand(
            name = "cancel",
            description = "Cancel active claim tool selection and visualization",
            permission = "claims.use",
            standaloneByDefault = false,
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            toolService.cancelSelection(player)
            ctx.messages.send(player, "selection-cleared")
            true
        }
    }

    private fun renderShovelHud(player: Player): Component? {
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
            mapOf("mode" to st.shovelMode.label, "available" to available)
        )
    }

    private fun findNearestWildernessCandidate(worldName: String, b: BoundingBox, loc: Location): Location? {
        val world = loc.world ?: return null
        val offsets = listOf(2, 8, 16, 32, 64)
        for (offset in offsets) {
            val candidates = listOf(
                Location(world, (b.minX - offset) + 0.5, loc.y, loc.z),
                Location(world, (b.maxX + offset) + 0.5, loc.y, loc.z),
                Location(world, loc.x, loc.y, (b.minZ - offset) + 0.5),
                Location(world, loc.x, loc.y, (b.maxZ + offset) + 0.5),
                Location(world, (b.minX - offset) + 0.5, loc.y, (b.minZ - offset) + 0.5),
                Location(world, (b.maxX + offset) + 0.5, loc.y, (b.minZ - offset) + 0.5),
                Location(world, (b.minX - offset) + 0.5, loc.y, (b.maxZ + offset) + 0.5),
                Location(world, (b.maxX + offset) + 0.5, loc.y, (b.maxZ + offset) + 0.5),
            )
            val best = candidates
                .filter { claimManager.getTopLevelClaimAt(worldName, it.blockX, it.blockZ) == null }
                .minByOrNull { it.distanceSquared(loc) }
            if (best != null) return best
        }
        return null
    }

    private fun syncTerritoryState(player: Player) {
        val cfg = ctx.config
        val st = sessions.state(player.uniqueId)
        val claim = claimManager.getClaimAt(player.location)
        val showBanner = cfg.bossBarTerritoryBanner || st.territoryBanner
        if (claim == null) {
            st.lastClaimId = null
            ctx.bossBar.hide(player, "territory_banner")
            return
        }

        if (st.lastClaimId != claim.id) {
            st.lastClaimId = claim.id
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

        if (showBanner) {
            val safeOwner = ctx.messages.escape(claim.ownerName())
            val rawTitle = if (claim.isSubclaim && claim.parent != null) {
                "${claim.parent!!.name} › ${claim.name}"
            } else {
                claim.name
            }
            val safeTitle = ctx.messages.escape(rawTitle)
            val lockTag = if (claim.isSubclaim && claim.inheritNothing) " <red>[Isolated]</red>" else ""
            val pvpTag =
                if (claim.flag(ClaimFlag.PVP, cfg.defaultFlags)) "<red>⚔ PvP</red>" else "<green>🛡 Safe</green>"
            ctx.bossBar.showOrUpdate(
                player,
                "territory_banner",
                ctx.messages.renderRaw("<aqua>$safeOwner</aqua> <gray>·</gray> <white>$safeTitle</white>$lockTag <gray>|</gray> $pvpTag"),
                1.0f,
                if (claim.isAdminClaim) BossBar.Color.YELLOW else BossBar.Color.GREEN,
            )
        } else {
            ctx.bossBar.hide(player, "territory_banner")
        }
    }

    private fun renderTerritoryHud(player: Player): Component {
        val cfg = ctx.config
        val claim = claimManager.getClaimAt(player.location) ?: return ctx.messages.render("wilderness")
        val displayTitle = if (claim.isSubclaim && claim.parent != null) {
            "${claim.parent!!.name} › ${claim.name}"
        } else {
            claim.name
        }
        val lockBadge = if (claim.isSubclaim && claim.inheritNothing) " <red>[Isolated]</red>" else ""

        if (claim.isAdminClaim) {
            return ctx.messages.render("claim-hud-admin", mapOf("name" to displayTitle))
        }
        val perm = claim.effectivePermission(player.uniqueId)
        val badge = when {
            perm == ClaimPermission.OWNER -> "<green>[Owner]</green>"
            perm != null -> "<aqua>[${perm.displayName}]</aqua>"
            claim.flag(ClaimFlag.PVP, cfg.defaultFlags) -> "<red>[⚔ PvP]</red>"
            else -> "<gray>[Protected]</gray>"
        } + lockBadge
        return ctx.messages.render(
            "claim-hud",
            placeholders = mapOf("owner" to claim.ownerName(), "name" to displayTitle),
            rawPlaceholders = mapOf("badge" to badge)
        )
    }

    private fun requirePlayer(sender: CommandSender): Player? {
        if (sender is Player) return sender
        ctx.messages.send(sender, "player-only")
        return null
    }

    private fun reportClaimFailure(player: Player, failure: ClaimResult.Failure) {
        val cfg = ctx.config
        when (failure.reason) {
            ClaimResult.Reason.OVERLAPS_EXISTING -> ctx.messages.send(player, "claim-overlap")
            ClaimResult.Reason.TOO_SMALL -> ctx.messages.send(
                player, "claim-too-small", mapOf("min_w" to cfg.minClaimWidth, "min_area" to cfg.minClaimArea)
            )

            ClaimResult.Reason.INSUFFICIENT_BLOCKS -> ctx.messages.send(
                player, "claim-insufficient-blocks", mapOf("needed" to failure.needed, "available" to failure.available)
            )

            ClaimResult.Reason.OUTSIDE_PARENT -> ctx.messages.send(player, "outside-parent")
            ClaimResult.Reason.WORLD_DISABLED -> ctx.messages.send(player, "world-disabled")
            else -> ctx.messages.send(player, "claim-update-failed")
        }
    }

    private fun cardinalFacing(yaw: Float): BlockFace {
        val norm = ((yaw % 360f) + 360f) % 360f
        return when {
            norm < 45f || norm >= 315f -> BlockFace.SOUTH
            norm < 135f -> BlockFace.WEST
            norm < 225f -> BlockFace.NORTH
            else -> BlockFace.EAST
        }
    }
}
