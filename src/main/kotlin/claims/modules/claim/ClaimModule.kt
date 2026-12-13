package claims.modules.claim

import claims.core.ClaimsContext
import claims.core.command.CommandRegistry
import claims.core.module.FeatureModule
import claims.modules.claim.ui.ChatInputPrompt
import claims.modules.claim.ui.ClaimDialogs
import claims.modules.claim.ui.ClaimMenus
import org.bukkit.event.Listener

/**
 * Feature module providing land claims, hierarchical trusts, subclaims, boundary visualization,
 * ActionBar/BossBar territory HUDs, protection listeners, and `/claims` subcommands.
 */
class ClaimModule(private val ctx: ClaimsContext) : FeatureModule {
    override val id: String = "claim"
    override val description: String = "Land claims, trust matrix, subclaims, and territory protection"

    val repository = ClaimRepository(ctx.database)
    val claimManager = ClaimManager(ctx.scheduler, repository, ctx.plugin.logger) { ctx.config }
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
    val chatPrompt = ChatInputPrompt(ctx.scheduler, ctx.messages)

    val dialogs: ClaimDialogs = ClaimDialogs(
        { ctx.config },
        ctx.messages,
        claimManager,
        sessions,
        ctx.dialogs,
    ) { menus }

    val menus: ClaimMenus = ClaimMenus(
        scheduler = ctx.scheduler,
        configProvider = { ctx.config },
        messages = ctx.messages,
        claimManager = claimManager,
        visualizer = boundaryVisualizer,
        toolService = toolService,
        actionBar = ctx.actionBar,
        bossBar = ctx.bossBar,
        sessions = sessions,
        dialogKit = ctx.dialogs,
        chatPrompt = chatPrompt,
        reloadHandler = { ctx.reloadAll() },
        autoClaimHandler = { player -> commands.executeAutoClaim(player) },
        claimDialogsProvider = { dialogs },
    )

    val commands: ClaimCommands = ClaimCommands(
        ctx = ctx,
        claimManager = claimManager,
        boundaryVisualizer = boundaryVisualizer,
        sessions = sessions,
        toolService = toolService,
        dialogs = dialogs,
        menus = menus,
    )

    private val hudController = ClaimHudController(ctx, claimManager, boundaryVisualizer, sessions)

    override fun onEnable() {
        claimManager.loadAll()
        claimManager.startAccrualTask()

        // Keep BossBar territory banner, live preview, and entry/exit tracking active even if ActionBar HUD is off.
        ctx.actionBar.registerTickHook("claim_territory_sync") { player ->
            hudController.syncTerritoryState(player)
        }

        // Register claim tool & territory HUD providers into reusable ActionBarService
        ctx.actionBar.registerHudProvider("claim_tool", priority = 50) { player ->
            hudController.renderShovelHud(player)
        }
        ctx.actionBar.registerHudProvider("claim_territory", priority = 10) { player ->
            hudController.renderTerritoryHud(player)
        }
    }

    override fun onReload() {
        claimManager.startAccrualTask()
    }

    override fun onDisable() {
        ctx.actionBar.unregisterTickHook("claim_territory_sync")
        ctx.actionBar.unregisterHudProvider("claim_tool")
        ctx.actionBar.unregisterHudProvider("claim_territory")
        chatPrompt.clearAll()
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
        ),
        chatPrompt,
    )

    override fun registerSubcommands(registry: CommandRegistry) {
        commands.register(registry)
    }
}
