package claims.modules.claim.ui

import claims.core.config.ClaimsConfig
import claims.core.locale.MessageService
import claims.core.scheduler.PluginScheduler
import claims.core.ui.*
import claims.modules.claim.*
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import java.util.*

enum class ClaimListFilter(val labelKey: String) {
    ALL("filter-all"),
    OWNED("filter-owned"),
    TRUSTED("filter-trusted"),
    ADMIN("filter-admin");

    fun next(isAdmin: Boolean): ClaimListFilter = when (this) {
        ALL -> OWNED
        OWNED -> TRUSTED
        TRUSTED -> if (isAdmin) ADMIN else ALL
        ADMIN -> ALL
    }
}

/**
 * Inventory-based GUI windows for claim browsing, trust management, subclaims, admin tools,
 * and MC `< 1.21.6` Dialog fallbacks, fully localized via [MessageService].
 */
class ClaimMenus(
    private val scheduler: PluginScheduler,
    private val configProvider: () -> ClaimsConfig,
    private val messages: MessageService,
    private val claimManager: ClaimManager,
    private val visualizer: BoundaryVisualizer,
    private val toolService: ClaimToolService,
    private val actionBar: ActionBarService,
    private val bossBar: BossBarService,
    private val sessions: ClaimSessionStore,
    private val dialogKit: DialogKit,
    private val chatPrompt: ChatInputPrompt,
    private val reloadHandler: () -> Unit,
    private val autoClaimHandler: (Player) -> Unit,
    private val claimDialogsProvider: () -> ClaimDialogs,
) {
    private fun formatTemplate(
        template: String,
        placeholders: Map<String, Any> = emptyMap(),
        rawPlaceholders: Map<String, String> = emptyMap(),
    ): String {
        var out = template
        for ((k, v) in placeholders) {
            out = out.replace("{$k}", messages.escape(v.toString()))
        }
        for ((k, v) in rawPlaceholders) {
            out = out.replace("{$k}", v)
        }
        return out
    }

    private fun rawText(
        key: String,
        placeholders: Map<String, Any> = emptyMap(),
        rawPlaceholders: Map<String, String> = emptyMap(),
    ): String = formatTemplate(messages.raw(key), placeholders, rawPlaceholders)

    private fun rawLines(
        key: String,
        placeholders: Map<String, Any> = emptyMap(),
        rawPlaceholders: Map<String, String> = emptyMap(),
    ): List<String> = messages.rawList(key).map { formatTemplate(it, placeholders, rawPlaceholders) }

    private fun dialogTag(): String = if (dialogKit.supportsNativeDialogs) messages.raw("ui-dialog-tag") else ""

    private fun isBypassing(player: Player): Boolean =
        sessions.state(player.uniqueId).adminBypass && player.hasPermission("claims.admin")

    private fun requireLiveManage(player: Player, claimId: Long, ownerOnly: Boolean = false): Claim? {
        val live = claimManager.getClaimById(claimId)
        if (live == null) {
            player.closeInventory()
            messages.send(player, "not-in-claim")
            return null
        }
        val bypass = isBypassing(player)
        val allowed = if (ownerOnly) {
            live.ownerId == player.uniqueId || bypass
        } else {
            live.hasPermission(player.uniqueId, ClaimPermission.MANAGE, bypass)
        }
        if (!allowed) {
            actionBar.sendDenial(player, "deny-manage", mapOf("owner" to live.ownerName()))
            return null
        }
        return live
    }

    fun openDashboard(player: Player) {
        val window = MenuWindow(messages.render("gui-dashboard-title"), 4)
        window.fillBorder(Material.GRAY_STAINED_GLASS_PANE)

        val state = sessions.state(player.uniqueId)
        val data = claimManager.getOrCreatePlayerData(player.uniqueId)
        val available = claimManager.getAvailableClaimBlocks(player.uniqueId)
        val used = claimManager.getUsedClaimBlocks(player.uniqueId)
        val myClaims = claimManager.getPlayerClaims(player.uniqueId)
        val currentClaim = claimManager.getClaimAt(player.location)

        window.set(
            4,
            MenuItems.item(
                Material.SHIELD,
                rawText("gui-overview-name"),
                rawLines(
                    "gui-overview-lore",
                    mapOf(
                        "owned" to myClaims.size,
                        "accrued" to data.accruedBlocks,
                        "bonus" to data.bonusBlocks,
                        "used" to used,
                        "available" to available,
                        "location" to (currentClaim?.name ?: messages.raw("ui-wilderness-label")),
                    )
                ),
                messages,
            )
        )

        window.set(
            11,
            MenuItems.item(
                Material.GRASS_BLOCK,
                rawText("gui-my-claims-name"),
                rawLines("gui-my-claims-lore"),
                messages,
            )
        ) { click ->
            openClaimList(click.player, 0, ClaimListFilter.ALL)
        }

        val currentLore = if (currentClaim != null) {
            rawLines("gui-manage-current-in-lore", mapOf("name" to currentClaim.name))
        } else {
            rawLines("gui-manage-current-wild-lore")
        }
        window.set(
            13,
            MenuItems.item(
                Material.COMPARATOR,
                rawText("gui-manage-current-name"),
                currentLore,
                messages,
            )
        ) { click ->
            val current = claimManager.getClaimAt(click.player.location)
            if (current != null) {
                openClaimDetail(click.player, current)
            } else {
                click.player.closeInventory()
                autoClaimHandler(click.player)
            }
        }

        window.set(
            15,
            MenuItems.item(
                configProvider().claimTool,
                rawText("gui-tool-name"),
                rawLines("gui-tool-lore", mapOf("mode" to messages.raw(state.shovelMode.labelKey))),
                messages,
            )
        ) { click ->
            if (click.clickType == ClickType.RIGHT) {
                val nextMode = when (state.shovelMode) {
                    ShovelMode.BASIC -> ShovelMode.SUBDIVIDE
                    ShovelMode.SUBDIVIDE -> if (click.player.hasPermission("claims.admin")) ShovelMode.ADMIN else ShovelMode.BASIC
                    ShovelMode.ADMIN -> ShovelMode.BASIC
                }
                toolService.switchMode(click.player, nextMode)
                openDashboard(click.player)
            } else {
                val tool = configProvider().claimTool
                if (!click.player.inventory.contains(tool)) {
                    click.player.inventory.addItem(ItemStack(tool))
                }
                click.player.closeInventory()
                actionBar.flash(
                    click.player,
                    messages.render("gui-tool-ready", mapOf("tool" to tool.name))
                )
            }
        }

        window.set(
            21,
            MenuItems.item(
                if (state.territoryBanner) Material.BEACON else Material.LANTERN,
                rawText(if (state.territoryBanner) "gui-bossbar-on" else "gui-bossbar-off"),
                rawLines("gui-bossbar-lore"),
                messages,
            )
        ) { click ->
            state.territoryBanner = !state.territoryBanner
            if (!state.territoryBanner) bossBar.hide(click.player, "territory_banner")
            actionBar.tickPlayer(click.player)
            openDashboard(click.player)
        }

        val hudOn = actionBar.isHudEnabled(player.uniqueId)
        window.set(
            23,
            MenuItems.item(
                if (hudOn) Material.BELL else Material.BARRIER,
                rawText(if (hudOn) "gui-actionbar-on" else "gui-actionbar-off"),
                rawLines("gui-actionbar-lore"),
                messages,
            )
        ) { click ->
            val next = !actionBar.isHudEnabled(click.player.uniqueId)
            actionBar.setHudEnabled(click.player.uniqueId, next)
            if (!next) click.player.sendActionBar(Component.empty())
            openDashboard(click.player)
        }

        if (player.hasPermission("claims.admin")) {
            window.set(
                30,
                MenuItems.item(
                    Material.COMMAND_BLOCK,
                    rawText("gui-admin-panel-btn-name"),
                    rawLines("gui-admin-panel-btn-lore"),
                    messages,
                )
            ) { click ->
                openAdminPanel(click.player)
            }
            window.set(
                32,
                MenuItems.item(
                    if (state.adminBypass) Material.NETHER_STAR else Material.IRON_INGOT,
                    rawText(if (state.adminBypass) "gui-admin-bypass-on" else "gui-admin-bypass-off"),
                    rawLines("gui-admin-bypass-lore"),
                    messages,
                )
            ) { click ->
                if (click.player.hasPermission("claims.admin")) {
                    state.adminBypass = !state.adminBypass
                    openDashboard(click.player)
                }
            }
        }

        window.open(player)
    }

    fun openAdminPanel(player: Player) {
        if (!player.hasPermission("claims.admin")) return
        val window = MenuWindow(messages.render("gui-admin-panel-title"), 3)
        window.fillBorder(Material.RED_STAINED_GLASS_PANE)

        val cfg = configProvider()
        val allClaims = claimManager.getAllTopLevelClaims()
        val subclaimsCount = allClaims.sumOf { it.children.size }

        window.set(
            10,
            MenuItems.item(
                Material.COMPASS,
                rawText("gui-admin-browser-btn-name"),
                rawLines("gui-admin-browser-btn-lore", mapOf("claims" to allClaims.size, "subclaims" to subclaimsCount)),
                messages,
            )
        ) { click ->
            openAdminClaimBrowser(click.player, 0, adminOnly = false)
        }

        window.set(
            12,
            MenuItems.item(
                Material.GOLD_INGOT,
                rawText("gui-admin-blocks-btn-name", rawPlaceholders = mapOf("tag" to dialogTag())),
                rawLines("gui-admin-blocks-btn-lore"),
                messages,
            )
        ) { click ->
            click.player.closeInventory()
            claimDialogsProvider().openAdminClaimBlocksDialog(click.player)
        }

        window.set(
            13,
            MenuItems.item(
                Material.REDSTONE_TORCH,
                rawText("gui-admin-status-name"),
                rawLines(
                    "gui-admin-status-lore",
                    placeholders = mapOf(
                        "claims" to allClaims.size,
                        "subclaims" to subclaimsCount,
                        "players" to Bukkit.getOnlinePlayers().size,
                    ),
                    rawPlaceholders = mapOf(
                        "cleanup" to messages.raw(if (cfg.unusedCleanupEnabled) "ui-enabled" else "ui-disabled")
                    )
                ),
                messages,
            )
        )

        window.set(
            14,
            MenuItems.item(
                Material.BOOK,
                rawText("gui-admin-reload-name"),
                rawLines("gui-admin-reload-lore"),
                messages,
            )
        ) { click ->
            if (!click.player.hasPermission("claims.admin")) return@set
            reloadHandler()
            messages.send(click.player, "reload-done")
            openAdminPanel(click.player)
        }

        window.set(
            16,
            MenuItems.item(
                Material.BRUSH,
                rawText("gui-admin-cleanup-name"),
                rawLines("gui-admin-cleanup-lore", mapOf("days" to cfg.unusedCleanupInactiveDays)),
                messages,
            )
        ) { click ->
            if (!click.player.hasPermission("claims.admin")) return@set
            val removed = claimManager.cleanupUnusedClaims()
            messages.send(click.player, "admin-cleanup-run", mapOf("count" to removed))
            openAdminPanel(click.player)
        }

        window.set(
            22,
            MenuItems.item(Material.OAK_DOOR, rawText("ui-back-dashboard"), emptyList(), messages)
        ) { click ->
            openDashboard(click.player)
        }
        window.open(player)
    }

    fun openAdminClaimBrowser(player: Player, page: Int = 0, adminOnly: Boolean = false) {
        if (!player.hasPermission("claims.admin")) return
        val all = claimManager.getAllTopLevelClaims().let { list ->
            if (adminOnly) list.filter { it.isAdminClaim } else list
        }

        val pageSize = 28
        val totalPages = maxOf(1, (all.size + pageSize - 1) / pageSize)
        val safePage = page.coerceIn(0, totalPages - 1)

        val window = MenuWindow(
            messages.render("gui-admin-browser-title", mapOf("page" to safePage + 1, "total" to totalPages)),
            6
        )
        window.fillBorder(Material.RED_STAINED_GLASS_PANE)

        window.set(
            4,
            MenuItems.item(
                Material.HOPPER,
                rawText(
                    "gui-filter-btn-name",
                    mapOf("filter" to messages.raw(if (adminOnly) "filter-admin" else "filter-all"))
                ),
                rawLines("gui-filter-btn-lore"),
                messages,
            )
        ) { click ->
            openAdminClaimBrowser(click.player, 0, !adminOnly)
        }

        populateClaimListSlots(window, all.drop(safePage * pageSize).take(pageSize), player)

        if (safePage > 0) {
            window.set(
                45,
                MenuItems.item(Material.ARROW, rawText("ui-prev-page"), emptyList(), messages)
            ) { click ->
                openAdminClaimBrowser(click.player, safePage - 1, adminOnly)
            }
        }
        window.set(
            49,
            MenuItems.item(Material.OAK_DOOR, rawText("ui-back-admin"), emptyList(), messages)
        ) { click ->
            openAdminPanel(click.player)
        }
        if (safePage + 1 < totalPages) {
            window.set(
                53,
                MenuItems.item(Material.ARROW, rawText("ui-next-page"), emptyList(), messages)
            ) { click ->
                openAdminClaimBrowser(click.player, safePage + 1, adminOnly)
            }
        }
        window.open(player)
    }

    fun openClaimList(player: Player, page: Int = 0, filter: ClaimListFilter = ClaimListFilter.ALL) {
        val isAdmin = player.hasPermission("claims.admin")
        val owned = claimManager.getPlayerClaims(player.uniqueId)
        val trusted = claimManager.getTrustedClaims(player.uniqueId)
        val claims = when (filter) {
            ClaimListFilter.ALL -> (owned + trusted).distinctBy { it.id }
            ClaimListFilter.OWNED -> owned
            ClaimListFilter.TRUSTED -> trusted
            ClaimListFilter.ADMIN -> if (isAdmin) claimManager.getAllTopLevelClaims().filter { it.isAdminClaim } else owned
        }

        val pageSize = 28
        val totalPages = maxOf(1, (claims.size + pageSize - 1) / pageSize)
        val safePage = page.coerceIn(0, totalPages - 1)

        val window = MenuWindow(
            messages.render("gui-claim-list-title", mapOf("page" to safePage + 1, "total" to totalPages)),
            6
        )
        window.fillBorder(Material.BLACK_STAINED_GLASS_PANE)

        window.set(
            4,
            MenuItems.item(
                Material.HOPPER,
                rawText("gui-filter-btn-name", mapOf("filter" to messages.raw(filter.labelKey))),
                rawLines("gui-filter-btn-lore"),
                messages,
            )
        ) { click ->
            openClaimList(click.player, 0, filter.next(isAdmin))
        }

        populateClaimListSlots(window, claims.drop(safePage * pageSize).take(pageSize), player)

        if (safePage > 0) {
            window.set(
                45,
                MenuItems.item(Material.ARROW, rawText("ui-prev-page"), emptyList(), messages)
            ) { click ->
                openClaimList(click.player, safePage - 1, filter)
            }
        }
        window.set(
            49,
            MenuItems.item(Material.OAK_DOOR, rawText("ui-back-dashboard"), emptyList(), messages)
        ) { click ->
            openDashboard(click.player)
        }
        if (safePage + 1 < totalPages) {
            window.set(
                53,
                MenuItems.item(Material.ARROW, rawText("ui-next-page"), emptyList(), messages)
            ) { click ->
                openClaimList(click.player, safePage + 1, filter)
            }
        }
        window.open(player)
    }

    private fun populateClaimListSlots(window: MenuWindow, slice: List<Claim>, viewer: Player) {
        val allowTp = canTeleport(viewer)
        val actionLine = messages.raw(if (allowTp) "gui-claim-action-tp" else "gui-claim-action-vis")
        slice.forEachIndexed { idx, claim ->
            val slot = MenuWindow.CONTENT_SLOTS[idx]
            val isOwner = claim.ownerId == viewer.uniqueId
            val mat = if (claim.isAdminClaim) {
                Material.BEACON
            } else if (isOwner) {
                Material.EMERALD_BLOCK
            } else {
                Material.GOLD_BLOCK
            }
            val ownerDisplay = if (claim.isAdminClaim) messages.raw("ui-admin-owner") else claim.ownerName()
            val lore = rawLines(
                "gui-claim-item-lore",
                placeholders = mapOf(
                    "owner" to ownerDisplay,
                    "world" to claim.bounds.worldName,
                    "min_x" to claim.bounds.minX,
                    "min_z" to claim.bounds.minZ,
                    "max_x" to claim.bounds.maxX,
                    "max_z" to claim.bounds.maxZ,
                    "w" to claim.bounds.width,
                    "l" to claim.bounds.length,
                    "area" to claim.bounds.area,
                    "subclaims" to claim.children.size,
                ),
                rawPlaceholders = mapOf("action_line" to actionLine),
            )
            window.set(
                slot,
                MenuItems.item(
                    mat,
                    "<aqua>${messages.escape(claim.name)}</aqua> <dark_gray>#${claim.id}</dark_gray>",
                    lore,
                    messages,
                )
            ) { click ->
                val live = claimManager.getClaimById(claim.id)
                if (live == null) {
                    click.player.closeInventory()
                    messages.send(click.player, "not-in-claim")
                    return@set
                }
                if (click.clickType == ClickType.RIGHT) {
                    click.player.closeInventory()
                    visualizer.showClaim(click.player, live)
                    if (canTeleport(click.player)) {
                        teleportToClaimCenter(click.player, live)
                    }
                } else {
                    openClaimDetail(click.player, live)
                }
            }
        }
    }

    fun openClaimDetail(player: Player, claim: Claim) {
        val liveClaim = claimManager.getClaimById(claim.id) ?: run {
            messages.send(player, "not-in-claim")
            return
        }
        val window = MenuWindow(messages.render("gui-claim-detail-title", mapOf("name" to liveClaim.name)), 3)
        window.fillBorder(Material.GRAY_STAINED_GLASS_PANE)

        val adminBypass = isBypassing(player)
        val canManage = liveClaim.hasPermission(player.uniqueId, ClaimPermission.MANAGE, adminBypass)
        val isOwner = liveClaim.ownerId == player.uniqueId || adminBypass
        val ownerDisplay = if (liveClaim.isAdminClaim) messages.raw("ui-admin-owner") else liveClaim.ownerName()

        window.set(
            4,
            MenuItems.item(
                Material.OAK_SIGN,
                rawText("gui-claim-info-name"),
                rawLines(
                    "gui-claim-info-lore",
                    mapOf(
                        "id" to liveClaim.id,
                        "owner" to ownerDisplay,
                        "world" to liveClaim.bounds.worldName,
                        "min_x" to liveClaim.bounds.minX,
                        "min_y" to liveClaim.bounds.minY,
                        "min_z" to liveClaim.bounds.minZ,
                        "max_x" to liveClaim.bounds.maxX,
                        "max_y" to liveClaim.bounds.maxY,
                        "max_z" to liveClaim.bounds.maxZ,
                        "w" to liveClaim.bounds.width,
                        "l" to liveClaim.bounds.length,
                        "area" to liveClaim.bounds.area,
                        "greeting" to (liveClaim.greeting ?: "-"),
                    )
                ),
                messages,
            )
        )

        window.set(
            10,
            MenuItems.item(
                Material.PLAYER_HEAD,
                rawText("gui-trust-btn-name"),
                rawLines("gui-trust-btn-lore", mapOf("count" to liveClaim.trusts.size)),
                messages,
            )
        ) { click ->
            val live = claimManager.getClaimById(liveClaim.id) ?: return@set
            openClaimTrustMenu(click.player, live, 0)
        }

        val tag = dialogTag()
        if (canManage) {
            val titleKey = if (liveClaim.isSubclaim) "gui-subclaim-settings-btn-name" else "gui-settings-btn-name"
            val loreKey = if (liveClaim.isSubclaim) "gui-subclaim-settings-btn-lore" else "gui-settings-btn-lore"
            window.set(
                11,
                MenuItems.item(
                    Material.WRITABLE_BOOK,
                    rawText(titleKey, rawPlaceholders = mapOf("tag" to tag)),
                    rawLines(loreKey),
                    messages,
                )
            ) { click ->
                val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
                click.player.closeInventory()
                if (live.isSubclaim) {
                    claimDialogsProvider().openSubclaimSettingsDialog(click.player, live)
                } else {
                    claimDialogsProvider().openClaimSettingsDialog(click.player, live)
                }
            }
        }

        if (!liveClaim.isSubclaim) {
            window.set(
                13,
                MenuItems.item(
                    Material.IRON_BARS,
                    rawText("gui-subclaims-btn-name"),
                    rawLines("gui-subclaims-btn-lore", mapOf("count" to liveClaim.children.size)),
                    messages,
                )
            ) { click ->
                val live = claimManager.getClaimById(liveClaim.id) ?: return@set
                openSubclaimList(click.player, live, 0)
            }
        }

        val allowTp = canTeleport(player)
        window.set(
            14,
            MenuItems.item(
                Material.GLOWSTONE,
                rawText(if (allowTp) "gui-visualize-tp-name" else "gui-visualize-only-name"),
                rawLines(if (allowTp) "gui-visualize-tp-lore" else "gui-visualize-only-lore"),
                messages,
            )
        ) { click ->
            val live = claimManager.getClaimById(liveClaim.id) ?: return@set
            click.player.closeInventory()
            visualizer.showClaim(click.player, live)
            if (click.clickType == ClickType.RIGHT && canTeleport(click.player)) {
                teleportToClaimCenter(click.player, live)
            }
        }

        if (isOwner && !liveClaim.isSubclaim) {
            window.set(
                15,
                MenuItems.item(
                    Material.NAME_TAG,
                    rawText("gui-transfer-btn-name", rawPlaceholders = mapOf("tag" to tag)),
                    rawLines("gui-transfer-btn-lore"),
                    messages,
                )
            ) { click ->
                val live = requireLiveManage(click.player, liveClaim.id, ownerOnly = true) ?: return@set
                click.player.closeInventory()
                claimDialogsProvider().openTransferClaimDialog(click.player, live)
            }
        }

        if (isOwner) {
            window.set(
                16,
                MenuItems.item(
                    Material.TNT,
                    rawText("gui-abandon-btn-name"),
                    rawLines("gui-abandon-btn-lore"),
                    messages,
                )
            ) { click ->
                val liveTarget = requireLiveManage(click.player, liveClaim.id, ownerOnly = true) ?: return@set
                val safeName = messages.escape(liveTarget.name)
                click.player.closeInventory()
                dialogKit.openConfirmationDialog(
                    click.player,
                    messages.raw("dialog-abandon-confirm-title"),
                    messages.raw("dialog-abandon-confirm-body").replace("{name}", safeName),
                    messages.raw("dialog-abandon-confirm-btn"),
                ) { p ->
                    val live = requireLiveManage(p, liveTarget.id, ownerOnly = true) ?: return@openConfirmationDialog
                    val refund = claimManager.deleteClaim(live)
                    visualizer.clear(p)
                    messages.send(p, "claim-abandoned", mapOf("refund" to refund))
                }
            }
        }

        window.set(
            22,
            MenuItems.item(
                Material.OAK_DOOR,
                rawText(if (liveClaim.isSubclaim) "ui-back-parent" else "ui-back-claims"),
                emptyList(),
                messages,
            )
        ) { click ->
            val parent = liveClaim.parent
            if (liveClaim.isSubclaim && parent != null) {
                openSubclaimList(click.player, parent, 0)
            } else {
                openClaimList(click.player, 0)
            }
        }
        window.open(player)
    }

    fun openSubclaimList(player: Player, parent: Claim, page: Int = 0) {
        val liveParent = claimManager.getClaimById(parent.id) ?: return
        val children = liveParent.children.toList()
        val pageSize = 28
        val totalPages = maxOf(1, (children.size + pageSize - 1) / pageSize)
        val safePage = page.coerceIn(0, totalPages - 1)

        val window = MenuWindow(
            messages.render(
                "gui-subclaim-list-title",
                mapOf("name" to liveParent.name, "page" to safePage + 1, "total" to totalPages)
            ),
            6
        )
        window.fillBorder(Material.PURPLE_STAINED_GLASS_PANE)

        children.drop(safePage * pageSize).take(pageSize).forEachIndexed { idx, sub ->
            val slot = MenuWindow.CONTENT_SLOTS[idx]
            val stateBadge = messages.raw(if (sub.inheritNothing) "ui-on-red" else "ui-off-green")
            window.set(
                slot,
                MenuItems.item(
                    if (sub.inheritNothing) Material.IRON_DOOR else Material.OAK_FENCE_GATE,
                    "<light_purple>${messages.escape(sub.name)}</light_purple> <dark_gray>#${sub.id}</dark_gray>",
                    rawLines(
                        "gui-subclaim-item-lore",
                        placeholders = mapOf(
                            "min_x" to sub.bounds.minX,
                            "min_y" to sub.bounds.minY,
                            "min_z" to sub.bounds.minZ,
                            "max_x" to sub.bounds.maxX,
                            "max_y" to sub.bounds.maxY,
                            "max_z" to sub.bounds.maxZ,
                        ),
                        rawPlaceholders = mapOf("state" to stateBadge),
                    ),
                    messages,
                )
            ) { click ->
                val liveSub = claimManager.getClaimById(sub.id) ?: return@set
                if (click.clickType == ClickType.RIGHT) {
                    click.player.closeInventory()
                    visualizer.showClaim(click.player, liveSub, Material.IRON_BLOCK)
                } else {
                    openClaimDetail(click.player, liveSub)
                }
            }
        }

        window.set(
            4,
            MenuItems.item(
                configProvider().claimTool,
                rawText("gui-subclaim-create-btn-name"),
                rawLines("gui-subclaim-create-btn-lore"),
                messages,
            )
        ) { click ->
            toolService.switchMode(click.player, ShovelMode.SUBDIVIDE)
            val tool = configProvider().claimTool
            if (!click.player.inventory.contains(tool)) {
                click.player.inventory.addItem(ItemStack(tool))
            }
            click.player.closeInventory()
            messages.send(click.player, "mode-switched", mapOf("mode" to messages.raw(ShovelMode.SUBDIVIDE.labelKey)))
        }

        if (safePage > 0) {
            window.set(45, MenuItems.item(Material.ARROW, rawText("ui-prev-page"), emptyList(), messages)) { click ->
                openSubclaimList(click.player, liveParent, safePage - 1)
            }
        }
        window.set(49, MenuItems.item(Material.OAK_DOOR, rawText("ui-back-parent"), emptyList(), messages)) { click ->
            openClaimDetail(click.player, liveParent)
        }
        if (safePage + 1 < totalPages) {
            window.set(53, MenuItems.item(Material.ARROW, rawText("ui-next-page"), emptyList(), messages)) { click ->
                openSubclaimList(click.player, liveParent, safePage + 1)
            }
        }
        window.open(player)
    }

    fun openClaimTrustMenu(player: Player, claim: Claim, page: Int = 0) {
        val liveClaim = claimManager.getClaimById(claim.id) ?: return
        val entries = liveClaim.trusts.entries.sortedBy { it.key }
        val pageSize = 28
        val totalPages = maxOf(1, (entries.size + pageSize - 1) / pageSize)
        val safePage = page.coerceIn(0, totalPages - 1)

        val window = MenuWindow(messages.render("gui-trust-matrix-title", mapOf("name" to liveClaim.name)), 6)
        window.fillBorder(Material.GRAY_STAINED_GLASS_PANE)

        entries.drop(safePage * pageSize).take(pageSize).forEachIndexed { idx, (key, level) ->
            val slot = MenuWindow.CONTENT_SLOTS[idx]
            val displayName = if (key == Claim.PUBLIC_KEY) {
                messages.raw("ui-public-label")
            } else {
                runCatching { Bukkit.getOfflinePlayer(UUID.fromString(key)).name ?: key.take(8) }.getOrDefault(key)
            }
            val lore = rawLines(
                "gui-trust-entry-lore",
                mapOf("tier_label" to messages.raw(level.labelKey), "tier_code" to level.displayName)
            )
            val item = if (key == Claim.PUBLIC_KEY) {
                MenuItems.item(Material.ENDER_PEARL, "<aqua>${messages.escape(displayName)}</aqua>", lore, messages)
            } else {
                MenuItems.playerHead(
                    Bukkit.getOfflinePlayer(UUID.fromString(key)),
                    "<aqua>${messages.escape(displayName)}</aqua>",
                    lore,
                    messages
                )
            }
            window.set(slot, item) { click ->
                val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
                if (click.clickType == ClickType.RIGHT) {
                    click.player.closeInventory()
                    dialogKit.openConfirmationDialog(
                        click.player,
                        messages.raw("dialog-remove-trust-title"),
                        messages.raw("dialog-remove-trust-body")
                            .replace("{target}", messages.escape(displayName))
                            .replace("{name}", messages.escape(live.name)),
                        messages.raw("dialog-remove-trust-btn"),
                    ) { p ->
                        val verified = requireLiveManage(p, live.id) ?: return@openConfirmationDialog
                        if (claimManager.removeTrust(verified, key)) {
                            messages.send(p, "trust-removed", mapOf("target" to displayName))
                        }
                        openClaimTrustMenu(p, verified, safePage)
                    }
                } else {
                    val current = live.trusts[key] ?: ClaimPermission.ACCESS
                    claimManager.setTrust(live, key, current.nextTrustTier())
                    openClaimTrustMenu(click.player, live, safePage)
                }
            }
        }

        window.set(
            4,
            MenuItems.item(
                Material.EMERALD,
                rawText("gui-trust-add-btn-name", rawPlaceholders = mapOf("tag" to dialogTag())),
                rawLines("gui-trust-add-btn-lore"),
                messages,
            )
        ) { click ->
            val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
            click.player.closeInventory()
            claimDialogsProvider().openTrustAddDialog(click.player, live)
        }
        if (safePage > 0) {
            window.set(45, MenuItems.item(Material.ARROW, rawText("ui-prev-page"), emptyList(), messages)) { click ->
                openClaimTrustMenu(click.player, liveClaim, safePage - 1)
            }
        }
        window.set(49, MenuItems.item(Material.OAK_DOOR, rawText("ui-back-detail"), emptyList(), messages)) { click ->
            openClaimDetail(click.player, liveClaim)
        }
        if (safePage + 1 < totalPages) {
            window.set(53, MenuItems.item(Material.ARROW, rawText("ui-next-page"), emptyList(), messages)) { click ->
                openClaimTrustMenu(click.player, liveClaim, safePage + 1)
            }
        }
        window.open(player)
    }

    // --- Legacy (< 1.21.6) GUI Fallbacks & Subclaim Flag Editor ---

    fun openClaimFlagsMenu(player: Player, claim: Claim) {
        val liveClaim = claimManager.getClaimById(claim.id) ?: return
        val cfg = configProvider()
        val window = MenuWindow(messages.render("gui-flags-title", mapOf("name" to liveClaim.name)), 4)
        window.fillBorder(Material.GRAY_STAINED_GLASS_PANE)

        ClaimFlag.entries.forEachIndexed { idx, flag ->
            val slot = MenuWindow.CONTENT_SLOTS.getOrNull(idx) ?: return@forEachIndexed
            val enabled = liveClaim.flag(flag, cfg.defaultFlags)
            val stateBadge = messages.raw(if (enabled) "ui-enabled" else "ui-disabled")
            window.set(
                slot,
                MenuItems.item(
                    if (enabled) Material.LIME_DYE else Material.GRAY_DYE,
                    "<aqua>${messages.escape(messages.raw(flag.labelKey))}</aqua>",
                    rawLines("gui-flag-item-lore", rawPlaceholders = mapOf("state" to stateBadge)),
                    messages,
                )
            ) { click ->
                val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
                val next = !live.flag(flag, configProvider().defaultFlags)
                claimManager.setFlag(live, flag, next)
                openClaimFlagsMenu(click.player, live)
            }
        }

        window.set(
            28,
            MenuItems.item(
                Material.NAME_TAG,
                rawText("gui-rename-btn-name"),
                rawLines("gui-rename-btn-lore", mapOf("name" to liveClaim.name)),
                messages,
            )
        ) { click ->
            val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
            click.player.closeInventory()
            chatPrompt.prompt(click.player, "chat-prompt-rename") { p, input ->
                val refreshed = requireLiveManage(p, live.id) ?: return@prompt
                val newName = input.take(48)
                if (newName.isNotEmpty()) {
                    claimManager.updateMetadata(refreshed, newName, refreshed.greeting)
                    messages.send(p, "claim-renamed", mapOf("name" to newName))
                }
            }
        }

        if (liveClaim.isSubclaim) {
            val isoBadge = messages.raw(if (liveClaim.inheritNothing) "ui-on-red" else "ui-off-green")
            window.set(
                30,
                MenuItems.item(
                    if (liveClaim.inheritNothing) Material.IRON_DOOR else Material.OAK_DOOR,
                    rawText("gui-isolation-btn-name"),
                    rawLines("gui-isolation-btn-lore", rawPlaceholders = mapOf("state" to isoBadge)),
                    messages,
                )
            ) { click ->
                val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
                val next = !live.inheritNothing
                claimManager.updateMetadata(live, live.name, live.greeting, next)
                openClaimFlagsMenu(click.player, live)
            }
        } else {
            window.set(
                30,
                MenuItems.item(
                    Material.PAPER,
                    rawText("gui-greeting-btn-name"),
                    rawLines("gui-greeting-btn-lore", mapOf("greeting" to (liveClaim.greeting ?: "-"))),
                    messages,
                )
            ) { click ->
                val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
                click.player.closeInventory()
                chatPrompt.prompt(click.player, "chat-prompt-greeting") { p, input ->
                    val refreshed = requireLiveManage(p, live.id) ?: return@prompt
                    if (input.equals("clear", ignoreCase = true)) {
                        claimManager.updateMetadata(refreshed, refreshed.name, null)
                        messages.send(p, "claim-greeting-cleared")
                    } else {
                        val greeting = input.take(100)
                        claimManager.updateMetadata(refreshed, refreshed.name, greeting)
                        messages.send(p, "claim-greeting-updated", mapOf("greeting" to greeting))
                    }
                }
            }
        }

        window.set(
            31,
            MenuItems.item(Material.OAK_DOOR, rawText("ui-back-detail"), emptyList(), messages)
        ) { click ->
            openClaimDetail(click.player, liveClaim)
        }
        window.open(player)
    }

    fun openTrustSelectPlayerMenu(player: Player, claim: Claim, page: Int = 0) {
        val liveClaim = claimManager.getClaimById(claim.id) ?: return
        val candidates = Bukkit.getOnlinePlayers().filter { it.uniqueId != liveClaim.ownerId }.sortedBy { it.name }
        val pageSize = 28
        val totalPages = maxOf(1, (candidates.size + pageSize - 1) / pageSize)
        val safePage = page.coerceIn(0, totalPages - 1)

        val window = MenuWindow(
            messages.render("gui-trust-select-title", mapOf("page" to safePage + 1, "total" to totalPages)),
            6
        )
        window.fillBorder(Material.GRAY_STAINED_GLASS_PANE)

        window.set(
            3,
            MenuItems.item(
                Material.ENDER_PEARL,
                rawText("gui-trust-public-name"),
                rawLines("gui-trust-public-lore"),
                messages,
            )
        ) { click ->
            val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
            claimManager.setTrust(live, Claim.PUBLIC_KEY, ClaimPermission.ACCESS)
            openClaimTrustMenu(click.player, live, 0)
        }

        window.set(
            5,
            MenuItems.item(
                Material.NAME_TAG,
                rawText("gui-custom-player-input-name"),
                rawLines("gui-custom-player-input-lore"),
                messages,
            )
        ) { click ->
            val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
            click.player.closeInventory()
            chatPrompt.prompt(click.player, "chat-prompt-trust") { p, input ->
                val refreshed = requireLiveManage(p, live.id) ?: return@prompt
                if (input.equals("public", ignoreCase = true)) {
                    claimManager.setTrust(refreshed, Claim.PUBLIC_KEY, ClaimPermission.BUILD)
                    messages.send(
                        p,
                        "trust-updated",
                        mapOf("target" to "public", "level" to messages.raw(ClaimPermission.BUILD.labelKey))
                    )
                } else {
                    val offline = resolveKnownPlayer(input)
                    if (offline == null) {
                        messages.send(p, "player-not-found", mapOf("target" to input))
                    } else {
                        claimManager.setTrust(refreshed, offline.uniqueId.toString(), ClaimPermission.BUILD)
                        messages.send(
                            p,
                            "trust-updated",
                            mapOf(
                                "target" to (offline.name ?: input),
                                "level" to messages.raw(ClaimPermission.BUILD.labelKey)
                            )
                        )
                    }
                }
            }
        }

        candidates.drop(safePage * pageSize).take(pageSize).forEachIndexed { idx, online ->
            window.set(
                MenuWindow.CONTENT_SLOTS[idx],
                MenuItems.playerHead(
                    online,
                    "<aqua>${messages.escape(online.name)}</aqua>",
                    rawLines("gui-trust-player-lore"),
                    messages,
                )
            ) { click ->
                val live = requireLiveManage(click.player, liveClaim.id) ?: return@set
                claimManager.setTrust(live, online.uniqueId.toString(), ClaimPermission.BUILD)
                openClaimTrustMenu(click.player, live, 0)
            }
        }

        if (safePage > 0) {
            window.set(45, MenuItems.item(Material.ARROW, rawText("ui-prev-page"), emptyList(), messages)) { click ->
                openTrustSelectPlayerMenu(click.player, liveClaim, safePage - 1)
            }
        }
        window.set(49, MenuItems.item(Material.OAK_DOOR, rawText("ui-back-trust"), emptyList(), messages)) { click ->
            openClaimTrustMenu(click.player, liveClaim, 0)
        }
        if (safePage + 1 < totalPages) {
            window.set(53, MenuItems.item(Material.ARROW, rawText("ui-next-page"), emptyList(), messages)) { click ->
                openTrustSelectPlayerMenu(click.player, liveClaim, safePage + 1)
            }
        }
        window.open(player)
    }

    fun openTransferSelectPlayerMenu(player: Player, claim: Claim, page: Int = 0) {
        val liveClaim = claimManager.getClaimById(claim.id) ?: return
        val candidates = Bukkit.getOnlinePlayers().filter { it.uniqueId != liveClaim.ownerId }.sortedBy { it.name }
        val pageSize = 28
        val totalPages = maxOf(1, (candidates.size + pageSize - 1) / pageSize)
        val safePage = page.coerceIn(0, totalPages - 1)

        val window = MenuWindow(
            messages.render("gui-transfer-select-title", mapOf("page" to safePage + 1, "total" to totalPages)),
            6
        )
        window.fillBorder(Material.GRAY_STAINED_GLASS_PANE)

        window.set(
            4,
            MenuItems.item(
                Material.NAME_TAG,
                rawText("gui-custom-player-input-name"),
                rawLines("gui-custom-player-input-lore"),
                messages,
            )
        ) { click ->
            val live = requireLiveManage(click.player, liveClaim.id, ownerOnly = true) ?: return@set
            click.player.closeInventory()
            chatPrompt.prompt(click.player, "chat-prompt-transfer") { p, input ->
                val refreshed = requireLiveManage(p, live.id, ownerOnly = true) ?: return@prompt
                val offline = resolveKnownPlayer(input)
                if (offline == null) {
                    messages.send(p, "player-not-found", mapOf("target" to input))
                } else if (claimManager.transferClaim(refreshed, offline.uniqueId)) {
                    messages.send(p, "claim-transferred", mapOf("target" to (offline.name ?: input)))
                }
            }
        }

        candidates.drop(safePage * pageSize).take(pageSize).forEachIndexed { idx, online ->
            window.set(
                MenuWindow.CONTENT_SLOTS[idx],
                MenuItems.playerHead(
                    online,
                    "<gold>${messages.escape(online.name)}</gold>",
                    rawLines("gui-transfer-player-lore"),
                    messages,
                )
            ) { click ->
                val liveTarget = requireLiveManage(click.player, liveClaim.id, ownerOnly = true) ?: return@set
                dialogKit.openConfirmationMenu(
                    click.player,
                    messages.raw("dialog-transfer-confirm-title"),
                    rawText("gui-transfer-confirm-body", mapOf("name" to liveTarget.name, "target" to online.name)),
                ) { p ->
                    val live = requireLiveManage(p, liveTarget.id, ownerOnly = true) ?: return@openConfirmationMenu
                    if (claimManager.transferClaim(live, online.uniqueId)) {
                        messages.send(p, "claim-transferred", mapOf("target" to online.name))
                    }
                }
            }
        }

        if (safePage > 0) {
            window.set(45, MenuItems.item(Material.ARROW, rawText("ui-prev-page"), emptyList(), messages)) { click ->
                openTransferSelectPlayerMenu(click.player, liveClaim, safePage - 1)
            }
        }
        window.set(49, MenuItems.item(Material.OAK_DOOR, rawText("ui-back-detail"), emptyList(), messages)) { click ->
            openClaimDetail(click.player, liveClaim)
        }
        if (safePage + 1 < totalPages) {
            window.set(53, MenuItems.item(Material.ARROW, rawText("ui-next-page"), emptyList(), messages)) { click ->
                openTransferSelectPlayerMenu(click.player, liveClaim, safePage + 1)
            }
        }
        window.open(player)
    }

    fun openAdminClaimBlocksMenu(player: Player, page: Int = 0) {
        if (!player.hasPermission("claims.admin")) return
        val players = Bukkit.getOnlinePlayers().sortedBy { it.name }
        val pageSize = 28
        val totalPages = maxOf(1, (players.size + pageSize - 1) / pageSize)
        val safePage = page.coerceIn(0, totalPages - 1)

        val window = MenuWindow(
            messages.render("gui-admin-blocks-menu-title", mapOf("page" to safePage + 1, "total" to totalPages)),
            6
        )
        window.fillBorder(Material.RED_STAINED_GLASS_PANE)

        players.drop(safePage * pageSize).take(pageSize).forEachIndexed { idx, online ->
            val data = claimManager.getOrCreatePlayerData(online.uniqueId)
            val avail = claimManager.getAvailableClaimBlocks(online.uniqueId)
            window.set(
                MenuWindow.CONTENT_SLOTS[idx],
                MenuItems.playerHead(
                    online,
                    "<aqua>${messages.escape(online.name)}</aqua>",
                    rawLines(
                        "gui-admin-blocks-player-lore",
                        mapOf("available" to avail, "bonus" to data.bonusBlocks)
                    ),
                    messages,
                )
            ) { click ->
                if (!click.player.hasPermission("claims.admin")) return@set
                val delta = if (click.clickType == ClickType.RIGHT) -500 else 500
                claimManager.addBonusBlocks(online.uniqueId, delta)
                openAdminClaimBlocksMenu(click.player, safePage)
            }
        }

        if (safePage > 0) {
            window.set(45, MenuItems.item(Material.ARROW, rawText("ui-prev-page"), emptyList(), messages)) { click ->
                openAdminClaimBlocksMenu(click.player, safePage - 1)
            }
        }
        window.set(49, MenuItems.item(Material.OAK_DOOR, rawText("ui-back-admin"), emptyList(), messages)) { click ->
            openAdminPanel(click.player)
        }
        if (safePage + 1 < totalPages) {
            window.set(53, MenuItems.item(Material.ARROW, rawText("ui-next-page"), emptyList(), messages)) { click ->
                openAdminClaimBlocksMenu(click.player, safePage + 1)
            }
        }
        window.open(player)
    }

    private fun canTeleport(player: Player): Boolean =
        configProvider().allowClaimTeleport || player.hasPermission("claims.teleport")

    private fun teleportToClaimCenter(player: Player, claim: Claim) {
        val world = Bukkit.getWorld(claim.bounds.worldName) ?: return
        val cx = (claim.bounds.minX + claim.bounds.maxX) / 2
        val cz = (claim.bounds.minZ + claim.bounds.maxZ) / 2
        teleportSafelyAsync(
            scheduler = scheduler,
            player = player,
            world = world,
            x = cx,
            z = cz,
            preferredY = 64,
            onFailure = { messages.send(player, "trapped-no-safe-spot") },
        )
    }
}
