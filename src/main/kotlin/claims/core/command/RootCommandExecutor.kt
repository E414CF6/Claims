package claims.core.command

import claims.core.CoreHost
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import java.util.*

/**
 * Reusable root command executor routing subcommands via [CommandRegistry] and honoring
 * `base-disabled` rules from [CommandAliasService].
 */
class RootCommandExecutor(
    private val host: CoreHost,
    private val commandAliases: CommandAliasService,
    private val userPermission: String,
    private val openDashboard: (Player) -> Unit,
    private val openAdminPanel: (Player) -> Unit,
    private val statusReporter: (CommandSender) -> Unit,
) : CommandExecutor, TabCompleter {

    /** Registers core administrative and navigation subcommands (`help`, `menu`, `admin`, `status`, `aliases`, `alias`, `reload`). */
    fun registerCoreSubcommands() {
        val reg = host.commandRegistry
        val root = host.rootCommandName
        val short = host.rootAliases.firstOrNull() ?: root

        reg.registerSubcommand(
            name = "help",
            description = "Show available /$root subcommands",
            permission = userPermission,
            aliases = listOf("?"),
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-help",
        ) { sender, args ->
            val visible = host.commandRegistry.allSubcommands()
                .filter { !commandAliases.isBaseDisabled(it.name) }
                .filter { it.permission == null || sender.hasPermission(it.permission) }

            val pageSize = 10
            val totalPages = maxOf(1, (visible.size + pageSize - 1) / pageSize)
            val showAll = args.firstOrNull()?.equals("all", ignoreCase = true) == true
            val page = if (showAll) 1 else (args.firstOrNull()?.toIntOrNull() ?: 1).coerceIn(1, totalPages)
            val slice = if (showAll) visible else visible.drop((page - 1) * pageSize).take(pageSize)

            host.messages.send(
                sender,
                "help-header",
                mapOf("plugin" to host.pluginDisplayName, "cmd" to short, "page" to page, "total" to totalPages)
            )
            for (sub in slice) {
                val desc = sub.descriptionKey?.let { key ->
                    val raw = host.messages.raw(key)
                    if (raw == key) sub.description else raw
                } ?: sub.description
                val suggest = "/$short ${sub.name} "
                val hoverHint = host.messages.escape(host.messages.raw("help-click-hint"))
                val safeDesc = host.messages.escape(desc)
                val line = "<click:suggest_command:'$suggest'><hover:show_text:'<gray>$hoverHint</gray>'><aqua>/$short ${sub.name}</aqua> <dark_gray>-</dark_gray> <gray>$safeDesc</gray></hover></click>"
                host.messages.sendRaw(sender, line, withPrefix = false)
            }
            if (!showAll && totalPages > 1) {
                val prevBtn = if (page > 1) {
                    "<click:run_command:'/$short help ${page - 1}'><aqua>${host.messages.raw("help-prev")}</aqua></click>"
                } else {
                    "<dark_gray>${host.messages.raw("help-prev")}</dark_gray>"
                }
                val nextBtn = if (page < totalPages) {
                    "<click:run_command:'/$short help ${page + 1}'><aqua>${host.messages.raw("help-next")}</aqua></click>"
                } else {
                    "<dark_gray>${host.messages.raw("help-next")}</dark_gray>"
                }
                host.messages.sendRaw(
                    sender,
                    host.messages.raw("help-footer")
                        .replace("{prev}", prevBtn)
                        .replace("{next}", nextBtn)
                        .replace("{page}", page.toString())
                        .replace("{total}", totalPages.toString()),
                    withPrefix = false
                )
            }
            true
        }

        reg.registerSubcommand(
            name = "menu",
            description = "Open the ${host.pluginDisplayName} Dashboard GUI",
            permission = userPermission,
            aliases = listOf("gui"),
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-menu",
        ) { sender, _ ->
            val player = sender as? Player ?: run {
                host.messages.send(sender, "player-only")
                return@registerSubcommand true
            }
            openDashboard(player)
            true
        }

        reg.registerSubcommand(
            name = "admin",
            description = "Open the Admin Control Panel GUI",
            permission = host.adminPermission,
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-admin",
        ) { sender, _ ->
            val player = sender as? Player ?: run {
                host.messages.send(sender, "player-only")
                return@registerSubcommand true
            }
            openAdminPanel(player)
            true
        }

        reg.registerSubcommand(
            name = "status",
            description = "View ${host.pluginDisplayName} module and service status",
            permission = host.adminPermission,
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-status",
        ) { sender, _ ->
            statusReporter(sender)
            true
        }

        reg.registerSubcommand(
            name = "aliases",
            description = "List active standalone and custom aliases",
            permission = host.adminPermission,
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-aliases",
        ) { sender, _ ->
            val regular = commandAliases.getRegularAliases()
            val custom = commandAliases.getCustomAliases()
            val enabledRegular = regular.values.count { it.enabled }
            host.messages.send(
                sender,
                "aliases-summary",
                mapOf("enabled" to enabledRegular, "total" to regular.size, "custom" to custom.size)
            )
            if (custom.isNotEmpty()) {
                for ((k, cmds) in custom) {
                    host.messages.sendRaw(
                        sender,
                        "<gray>- /$k -></gray> <white>${host.messages.escape(cmds.joinToString(" | "))}</white>",
                        withPrefix = false
                    )
                }
            }
            true
        }

        reg.registerSubcommand(
            name = "alias",
            description = "Manage custom command aliases (add/remove/list)",
            permission = host.adminPermission,
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-alias",
            tabCompleter = SubcommandTabCompleter { _, args ->
                when (args.size) {
                    0, 1 -> listOf("add", "remove", "list")
                        .filter { it.startsWith(args.firstOrNull().orEmpty(), ignoreCase = true) }

                    2 -> if (args[0].equals("remove", ignoreCase = true)) {
                        commandAliases.getCustomAliases().keys.filter { it.startsWith(args[1], ignoreCase = true) }
                    } else emptyList()

                    else -> emptyList()
                }
            },
        ) { sender, args ->
            if (args.isEmpty() || args[0].equals("list", ignoreCase = true)) {
                val custom = commandAliases.getCustomAliases()
                host.messages.send(
                    sender,
                    "alias-list",
                    mapOf("count" to custom.size, "items" to custom.keys.joinToString(", ").ifEmpty { "-" })
                )
                return@registerSubcommand true
            }
            when (args[0].lowercase(Locale.ROOT)) {
                "add" -> {
                    if (args.size < 3) {
                        host.messages.send(sender, "usage-alias-add", mapOf("cmd" to short))
                        return@registerSubcommand true
                    }
                    val aliasName = args[1]
                    val targetCmd = args.drop(2).joinToString(" ")
                    commandAliases.setCustomAlias(aliasName, listOf(targetCmd))
                    host.messages.send(
                        sender,
                        "alias-added",
                        mapOf("alias" to aliasName, "target" to targetCmd)
                    )
                }

                "remove", "del", "delete" -> {
                    if (args.size < 2) {
                        host.messages.send(sender, "usage-alias-remove", mapOf("cmd" to short))
                        return@registerSubcommand true
                    }
                    val aliasName = args[1]
                    if (commandAliases.removeCustomAlias(aliasName)) {
                        host.messages.send(sender, "alias-removed", mapOf("alias" to aliasName))
                    } else {
                        host.messages.send(sender, "alias-not-found", mapOf("alias" to aliasName))
                    }
                }

                else -> host.messages.send(sender, "usage-alias", mapOf("cmd" to short))
            }
            true
        }

        reg.registerSubcommand(
            name = "reload",
            description = "Reload ${host.pluginDisplayName} config, messages, modules, and command aliases",
            permission = host.adminPermission,
            standaloneByDefault = false,
            descriptionKey = "cmd-desc-reload",
        ) { sender, _ ->
            host.reloadAll()
            host.messages.send(sender, "reload-done")
            true
        }
    }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (args.isEmpty()) {
            if (!sender.hasPermission(userPermission)) {
                host.messages.send(sender, "no-permission")
                return true
            }
            val player = sender as? Player ?: run {
                host.messages.send(sender, "player-only")
                return true
            }
            openDashboard(player)
            return true
        }

        val subKey = args[0].lowercase(Locale.ROOT)
        val sub = host.commandRegistry.getSubcommand(subKey)
        if (sub == null) {
            val short = host.rootAliases.firstOrNull() ?: host.rootCommandName
            val available = host.commandRegistry.allSubcommands()
                .filter { !commandAliases.isBaseDisabled(it.name) }
                .filter { it.permission == null || sender.hasPermission(it.permission) }
                .joinToString(", ") { it.name }
            host.messages.send(
                sender,
                "unknown-subcommand",
                mapOf("cmd" to short, "available" to available)
            )
            return true
        }

        if (commandAliases.isBaseDisabled(sub.name)) {
            host.messages.send(sender, "command-disabled", mapOf("command" to sub.name))
            return true
        }

        if (sub.permission != null && !sender.hasPermission(sub.permission)) {
            host.messages.send(sender, "no-permission")
            return true
        }

        val subArgs = args.drop(1).toTypedArray()
        return sub.executor.execute(sender, subArgs)
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>
    ): List<String> {
        if (args.size <= 1) {
            val prefix = args.firstOrNull().orEmpty()
            return host.commandRegistry.allSubcommands()
                .filter { !commandAliases.isBaseDisabled(it.name) }
                .filter { it.permission == null || sender.hasPermission(it.permission) }
                .map { it.name }
                .filter { it.startsWith(prefix, ignoreCase = true) }
        }

        val sub = host.commandRegistry.getSubcommand(args[0]) ?: return emptyList()
        if (commandAliases.isBaseDisabled(sub.name)) return emptyList()
        if (sub.permission != null && !sender.hasPermission(sub.permission)) return emptyList()
        return sub.tabCompleter?.complete(sender, args.drop(1).toTypedArray()).orEmpty()
    }
}
