package claims.modules.claim

import claims.core.ClaimsContext
import claims.core.command.CommandRegistry
import claims.core.command.SubcommandTabCompleter
import claims.modules.claim.ui.ClaimDialogs
import claims.modules.claim.ui.ClaimMenus
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.block.BlockFace
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.UUID

/**
 * Registers and executes all `/claims` feature subcommands using shared claim authorization helpers.
 */
class ClaimCommands(
    private val ctx: ClaimsContext,
    private val claimManager: ClaimManager,
    private val boundaryVisualizer: BoundaryVisualizer,
    private val sessions: ClaimSessionStore,
    private val toolService: ClaimToolService,
    private val dialogs: ClaimDialogs,
    private val menus: ClaimMenus,
) {
    fun register(registry: CommandRegistry) {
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
                                runCatching { Bukkit.getOfflinePlayer(UUID.fromString(key)).name }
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
            descriptionKey = "cmd-desc-claim",
            tabCompleter = SubcommandTabCompleter { _, args ->
                if (args.size <= 1) {
                    val prefix = args.firstOrNull().orEmpty()
                    listOf("5", "7", "10", "15", "20").filter { it.startsWith(prefix) }
                } else emptyList()
            },
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val radius = if (args.isNotEmpty()) {
                val parsed = args[0].toIntOrNull()
                if (parsed == null) {
                    ctx.messages.send(player, "invalid-integer")
                    return@registerSubcommand true
                }
                parsed.coerceIn(2, 128)
            } else null
            executeAutoClaim(player, radius)
            true
        }

        registry.registerSubcommand(
            name = "info",
            description = "Inspect the claim at your current position",
            permission = "claims.use",
            aliases = listOf("inspect"),
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-info",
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
            descriptionKey = "cmd-desc-list",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            menus.openClaimList(player)
            true
        }

        registry.registerSubcommand(
            name = "blocks",
            description = "View your claim block balance and limits",
            permission = "claims.use",
            aliases = listOf("claimblocks", "cb"),
            nonStandaloneAliases = listOf("cb"),
            descriptionKey = "cmd-desc-blocks",
            tabCompleter = SubcommandTabCompleter { sender, args ->
                if (args.size <= 1 && sender.hasPermission("claims.admin")) {
                    val prefix = args.firstOrNull().orEmpty()
                    Bukkit.getOnlinePlayers().map { it.name }.filter { it.startsWith(prefix, ignoreCase = true) }
                } else emptyList()
            },
        ) { sender, args ->
            val targetId: UUID
            val targetName: String
            if (args.isNotEmpty() && sender.hasPermission("claims.admin")) {
                val offline = resolveKnownPlayer(args[0])
                if (offline == null) {
                    ctx.messages.send(sender, "player-not-found", mapOf("target" to args[0]))
                    return@registerSubcommand true
                }
                targetId = offline.uniqueId
                targetName = offline.name ?: args[0]
            } else {
                val player = requirePlayer(sender) ?: return@registerSubcommand true
                targetId = player.uniqueId
                targetName = player.name
            }

            val cfg = ctx.config
            val data = claimManager.getOrCreatePlayerData(targetId)
            val used = claimManager.getUsedClaimBlocks(targetId)
            val available = claimManager.getAvailableClaimBlocks(targetId)
            val ownedCount = claimManager.getPlayerClaims(targetId).size
            val limitSuffix = if (cfg.maxClaimsPerPlayer > 0) {
                ctx.messages.raw("blocks-limit-capped").replace("{max_claims}", cfg.maxClaimsPerPlayer.toString())
            } else {
                ctx.messages.raw("blocks-limit-unlimited")
            }

            ctx.messages.send(sender, "blocks-balance-header", mapOf("target" to targetName))
            ctx.messages.send(
                sender,
                "blocks-balance-body",
                placeholders = mapOf(
                    "accrued" to data.accruedBlocks,
                    "max" to cfg.maxAccruedBlocks,
                    "bonus" to data.bonusBlocks,
                    "used" to used,
                    "available" to available,
                    "claims" to ownedCount,
                ),
                rawPlaceholders = mapOf("limit" to limitSuffix),
            )
            true
        }

        registry.registerSubcommand(
            name = "settings",
            description = "Edit settings and flags for the current claim",
            permission = "claims.claim",
            aliases = listOf("flags", "claimsettings"),
            descriptionKey = "cmd-desc-settings",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = requireManagedClaim(player) ?: return@registerSubcommand true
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
            descriptionKey = "cmd-desc-rename",
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = requireManagedClaim(player) ?: return@registerSubcommand true
            val newName = args.joinToString(" ").trim().take(48)
            if (newName.isEmpty()) {
                ctx.messages.send(player, "usage-rename")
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
            descriptionKey = "cmd-desc-greeting",
            tabCompleter = SubcommandTabCompleter { _, args ->
                if (args.size <= 1) listOf("clear").filter { it.startsWith(args.firstOrNull().orEmpty(), true) }
                else emptyList()
            },
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = requireManagedClaim(player) ?: return@registerSubcommand true
            if (args.isEmpty()) {
                ctx.messages.send(player, "usage-greeting")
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
            descriptionKey = "cmd-desc-trust",
            tabCompleter = trustCompleter,
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = requireManagedClaim(player) ?: return@registerSubcommand true
            if (args.isEmpty()) {
                dialogs.openTrustAddDialog(player, claim)
                return@registerSubcommand true
            }
            val targetName = args[0]
            val perm = if (args.size >= 2) {
                ClaimPermission.parse(args[1]) ?: run {
                    ctx.messages.send(player, "usage-trust")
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
            if (claimManager.setTrust(claim, key, perm)) {
                ctx.messages.send(
                    player,
                    "trust-updated",
                    mapOf("target" to displayTarget, "level" to ctx.messages.raw(perm.labelKey))
                )
            } else {
                ctx.messages.send(player, "claim-cancelled-by-plugin")
            }
            true
        }

        registry.registerSubcommand(
            name = "untrust",
            description = "Revoke a player's claim permissions",
            permission = "claims.claim",
            aliases = listOf("ut"),
            descriptionKey = "cmd-desc-untrust",
            tabCompleter = untrustCompleter,
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = requireManagedClaim(player) ?: return@registerSubcommand true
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
                            Bukkit.getOfflinePlayer(UUID.fromString(k)).name.equals(targetName, ignoreCase = true)
                        }.getOrDefault(false)
                    }
            }
            if (key == null) {
                ctx.messages.send(player, "player-not-found", mapOf("target" to targetName))
                return@registerSubcommand true
            }
            if (!claim.trusts.containsKey(key)) {
                ctx.messages.send(player, "trust-not-trusted", mapOf("target" to targetName))
                return@registerSubcommand true
            }
            if (claimManager.removeTrust(claim, key)) {
                ctx.messages.send(player, "trust-removed", mapOf("target" to targetName))
            } else {
                ctx.messages.send(player, "claim-cancelled-by-plugin")
            }
            true
        }

        registry.registerSubcommand(
            name = "extend",
            description = "Extend or shrink the current claim in your facing direction",
            permission = "claims.claim",
            aliases = listOf("extendclaim", "expandclaim", "expand"),
            nonStandaloneAliases = listOf("extend", "expand"),
            descriptionKey = "cmd-desc-extend",
            tabCompleter = SubcommandTabCompleter { _, args ->
                if (args.size <= 1) {
                    val prefix = args.firstOrNull().orEmpty()
                    listOf("5", "10", "20", "-5").filter { it.startsWith(prefix) }
                } else emptyList()
            },
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = requireManagedClaim(player) ?: return@registerSubcommand true
            val amount = args.firstOrNull()?.toIntOrNull()
            if (amount == null || amount == 0) {
                ctx.messages.send(player, "usage-extend")
                return@registerSubcommand true
            }
            val adminBypass = isBypassing(player)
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
            descriptionKey = "cmd-desc-transfer",
            tabCompleter = playerSuggest,
        ) { sender, args ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = requireManagedClaim(player, topLevelOnly = true, ownerOnly = true) ?: return@registerSubcommand true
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
                ctx.messages.raw("dialog-transfer-confirm-title"),
                ctx.messages.raw("dialog-transfer-confirm-body")
                    .replace("{name}", safeClaimName)
                    .replace("{target}", safeResolvedName),
                ctx.messages.raw("dialog-transfer-confirm-btn"),
            ) { p ->
                val live = claimManager.getClaimById(claim.id)
                if (live == null) {
                    ctx.messages.send(p, "not-in-claim")
                    return@openConfirmationDialog
                }
                if (live.ownerId != p.uniqueId && !isBypassing(p)) {
                    ctx.actionBar.sendDenial(p, "deny-manage", mapOf("owner" to live.ownerName()))
                    return@openConfirmationDialog
                }
                if (claimManager.transferClaim(live, offline.uniqueId)) {
                    ctx.messages.send(p, "claim-transferred", mapOf("target" to resolvedName))
                } else {
                    ctx.messages.send(p, "claim-cancelled-by-plugin")
                }
            }
            true
        }

        registry.registerSubcommand(
            name = "restrict",
            description = "Toggle permission inheritance isolation on a subclaim",
            permission = "claims.claim",
            aliases = listOf("restrictsubclaim", "rsc"),
            descriptionKey = "cmd-desc-restrict",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            if (claim == null || !claim.isSubclaim) {
                ctx.messages.send(player, "must-be-in-subclaim")
                return@registerSubcommand true
            }
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, isBypassing(player))) {
                ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
                return@registerSubcommand true
            }
            val next = !claim.inheritNothing
            claimManager.updateMetadata(claim, claim.name, claim.greeting, next)
            val stateLabel = ctx.messages.raw(if (next) "state-isolated" else "state-inheriting")
            ctx.messages.send(player, "subclaim-restricted", mapOf("state" to stateLabel))
            true
        }

        registry.registerSubcommand(
            name = "abandon",
            description = "Abandon the current claim",
            permission = "claims.claim",
            aliases = listOf("abandonclaim", "unclaim"),
            descriptionKey = "cmd-desc-abandon",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = requireManagedClaim(player, ownerOnly = true) ?: return@registerSubcommand true
            val safeClaimName = ctx.messages.escape(claim.name)
            ctx.dialogs.openConfirmationDialog(
                player,
                ctx.messages.raw("dialog-abandon-confirm-title"),
                ctx.messages.raw("dialog-abandon-confirm-body").replace("{name}", safeClaimName),
                ctx.messages.raw("dialog-abandon-confirm-btn"),
            ) { p ->
                val live = claimManager.getClaimById(claim.id)
                if (live == null) {
                    ctx.messages.send(p, "not-in-claim")
                    return@openConfirmationDialog
                }
                if (live.ownerId != p.uniqueId && !isBypassing(p)) {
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
            descriptionKey = "cmd-desc-abandonall",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val owned = claimManager.getPlayerClaims(player.uniqueId)
            if (owned.isEmpty()) {
                ctx.messages.send(player, "no-claims-owned")
                return@registerSubcommand true
            }
            ctx.dialogs.openConfirmationDialog(
                player,
                ctx.messages.raw("dialog-abandon-all-confirm-title"),
                ctx.messages.raw("dialog-abandon-all-confirm-body").replace("{count}", owned.size.toString()),
                ctx.messages.raw("dialog-abandon-all-confirm-btn"),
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
            descriptionKey = "cmd-desc-subdivide",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val st = sessions.state(player.uniqueId)
            val next = if (st.shovelMode == ShovelMode.SUBDIVIDE) ShovelMode.BASIC else ShovelMode.SUBDIVIDE
            toolService.switchMode(player, next)
            ctx.messages.send(player, "mode-switched", mapOf("mode" to ctx.messages.raw(next.labelKey)))
            true
        }

        registry.registerSubcommand(
            name = "adminclaims",
            description = "Toggle admin claim shovel mode",
            permission = "claims.admin",
            aliases = listOf("ac"),
            nonStandaloneAliases = listOf("ac"),
            descriptionKey = "cmd-desc-adminclaims",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val st = sessions.state(player.uniqueId)
            val next = if (st.shovelMode == ShovelMode.ADMIN) ShovelMode.BASIC else ShovelMode.ADMIN
            toolService.switchMode(player, next)
            ctx.messages.send(player, "mode-switched-admin", mapOf("mode" to ctx.messages.raw(next.labelKey)))
            true
        }

        registry.registerSubcommand(
            name = "adjustblocks",
            description = "Adjust bonus claim blocks for a player",
            permission = "claims.admin",
            aliases = listOf("adjustclaimblocks", "acb"),
            descriptionKey = "cmd-desc-adjustblocks",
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
                    ctx.messages.send(sender, "usage-adjustblocks")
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
            descriptionKey = "cmd-desc-trapped",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            val claim = claimManager.getClaimAt(player.location)
            val topClaim = claim?.parent ?: claim
            if (claim == null || topClaim == null || claim.hasPermission(player.uniqueId, ClaimPermission.ACCESS, false)) {
                ctx.messages.send(player, "trapped-not-needed")
                return@registerSubcommand true
            }
            val loc = player.location
            val world = player.world
            val best = findNearestWildernessCandidate(world.name, topClaim.bounds, loc)
            if (best == null) {
                ctx.messages.send(player, "trapped-no-safe-spot")
                return@registerSubcommand true
            }
            teleportSafelyAsync(
                scheduler = ctx.scheduler,
                player = player,
                world = world,
                x = best.blockX,
                z = best.blockZ,
                preferredY = loc.blockY,
                onSuccess = { ctx.messages.send(player, "trapped-success") },
                onFailure = { ctx.messages.send(player, "trapped-no-safe-spot") },
            )
            true
        }

        registry.registerSubcommand(
            name = "cancel",
            description = "Cancel active claim tool selection and visualization",
            permission = "claims.use",
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-cancel",
        ) { sender, _ ->
            val player = requirePlayer(sender) ?: return@registerSubcommand true
            toolService.cancelSelection(player)
            ctx.messages.send(player, "selection-cleared")
            true
        }
    }

    /** Creates an automatic square claim centered on [player]'s current position. */
    fun executeAutoClaim(player: Player, customRadius: Int? = null) {
        if (!player.hasPermission("claims.claim")) {
            ctx.messages.send(player, "no-permission")
            return
        }
        val radius = customRadius ?: ctx.config.autoClaimRadius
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
        when (val result = claimManager.createClaim(player.uniqueId, bounds, isAdminBypass = isBypassing(player))) {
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
    }

    private fun isBypassing(player: Player): Boolean =
        sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")

    private fun requireManagedClaim(
        player: Player,
        topLevelOnly: Boolean = false,
        ownerOnly: Boolean = false,
    ): Claim? {
        val claim = if (topLevelOnly) {
            claimManager.getTopLevelClaimAt(player.world.name, player.location.blockX, player.location.blockZ)
        } else {
            claimManager.getClaimAt(player.location)
        }
        if (claim == null) {
            ctx.messages.send(player, "not-in-claim")
            return null
        }
        val bypass = isBypassing(player)
        val allowed = if (ownerOnly) {
            claim.ownerId == player.uniqueId || bypass
        } else {
            claim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, bypass)
        }
        if (!allowed) {
            ctx.actionBar.sendDenial(player, "deny-manage", mapOf("owner" to claim.ownerName()))
            return null
        }
        return claim
    }

    private fun requirePlayer(sender: CommandSender): Player? {
        if (sender is Player) return sender
        ctx.messages.send(sender, "player-only")
        return null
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
            ClaimResult.Reason.MAX_CLAIMS_REACHED -> ctx.messages.send(
                player, "claim-max-reached", mapOf("current" to failure.needed, "max" to failure.available)
            )

            ClaimResult.Reason.CANCELLED_BY_EVENT -> ctx.messages.send(player, "claim-cancelled-by-plugin")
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
