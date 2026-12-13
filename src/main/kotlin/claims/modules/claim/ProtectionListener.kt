package claims.modules.claim

import claims.core.config.ClaimsConfig
import claims.core.locale.MessageService
import claims.core.scheduler.PluginScheduler
import claims.core.ui.ActionBarService
import claims.core.ui.BossBarService
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.Block
import org.bukkit.block.data.type.Dispenser
import org.bukkit.entity.*
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.*
import org.bukkit.event.entity.*
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.hanging.HangingPlaceEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.*
import org.bukkit.event.vehicle.VehicleDamageEvent
import org.bukkit.event.vehicle.VehicleEnterEvent
import org.bukkit.event.world.PortalCreateEvent
import org.bukkit.event.world.StructureGrowEvent
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.InventoryHolder
import org.bukkit.potion.PotionEffect
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Enforces claim and subclaim protections across block, container, entity, explosion, fire,
 * liquid, piston, portal, and tree-growth events while honoring per-claim [ClaimFlag]s and
 * Folia-safe asynchronous teleports.
 */
class ProtectionListener(
    private val scheduler: PluginScheduler,
    private val configProvider: () -> ClaimsConfig,
    private val messages: MessageService,
    private val claimManager: ClaimManager,
    private val toolService: ClaimToolService,
    private val visualizer: BoundaryVisualizer,
    private val actionBar: ActionBarService,
    private val bossBar: BossBarService,
    private val sessions: ClaimSessionStore,
) : Listener {

    private val portalReturnLocations = ConcurrentHashMap<UUID, Location>()

    private fun isWorldActive(worldName: String?): Boolean =
        worldName != null && configProvider().isWorldEnabled(worldName)

    private fun isBypassing(player: Player): Boolean {
        val state = sessions.state(player.uniqueId)
        return state.adminBypass && player.hasPermission("claims.admin")
    }

    private fun checkPermission(player: Player, loc: Location, required: ClaimPermission): Boolean {
        if (!isWorldActive(loc.world?.name)) return true
        val claim = claimManager.getClaimAt(loc) ?: return true
        if (claim.hasPermission(player.uniqueId, required, isBypassing(player))) {
            return true
        }
        actionBar.sendDenial(player, required.denialKey, mapOf("owner" to claim.ownerName()))
        return false
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) {
        if (!checkPermission(event.player, event.block.location, ClaimPermission.BUILD)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) {
        if (!checkPermission(event.player, event.block.location, ClaimPermission.BUILD)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockMultiPlace(event: BlockMultiPlaceEvent) {
        for (state in event.replacedBlockStates) {
            if (!checkPermission(event.player, state.location, ClaimPermission.BUILD)) {
                event.isCancelled = true
                return
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onSignChange(event: SignChangeEvent) {
        if (!checkPermission(event.player, event.block.location, ClaimPermission.BUILD)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) {
        if (!checkPermission(event.player, event.block.location, ClaimPermission.BUILD)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) {
        if (!checkPermission(event.player, event.block.location, ClaimPermission.BUILD)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onPlayerInteract(event: PlayerInteractEvent) {
        val player = event.player
        val block = event.clickedBlock

        if (event.action == Action.PHYSICAL) {
            if (event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY || block == null) return
            if (block.type == Material.FARMLAND ||
                block.type == Material.TURTLE_EGG ||
                block.type == Material.SNIFFER_EGG
            ) {
                if (!checkPermission(player, block.location, ClaimPermission.BUILD)) {
                    event.isCancelled = true
                }
                return
            }
            if (!checkPermission(player, block.location, ClaimPermission.ACCESS)) {
                event.isCancelled = true
            }
            return
        }

        if (event.hand != EquipmentSlot.HAND && event.hand != EquipmentSlot.OFF_HAND) return
        val cfg = configProvider()

        if ((event.action == Action.RIGHT_CLICK_BLOCK || event.action == Action.RIGHT_CLICK_AIR) &&
            event.hand == EquipmentSlot.HAND
        ) {
            val mainHandType = player.inventory.itemInMainHand.type
            if (event.action == Action.RIGHT_CLICK_BLOCK && block != null &&
                mainHandType == cfg.claimTool && player.hasPermission("claims.claim")
            ) {
                event.isCancelled = true
                toolService.handleShovelRightClick(player, block.location)
                return
            }
            if (mainHandType == cfg.inspectTool && player.hasPermission("claims.use")) {
                val targetLoc = block?.location ?: player.location
                event.isCancelled = true
                toolService.handleInspectStick(player, targetLoc)
                return
            }
        }

        if (event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return
        if (block == null || event.action != Action.RIGHT_CLICK_BLOCK) return

        val required = classifyBlockInteraction(block) ?: classifyToolInteraction(block, event.item?.type) ?: return
        if (!checkPermission(player, block.location, required)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBedEnter(event: PlayerBedEnterEvent) {
        if (!checkPermission(event.player, event.bed.location, ClaimPermission.ACCESS)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onTakeLecternBook(event: PlayerTakeLecternBookEvent) {
        val loc = event.lectern?.location ?: return
        if (!checkPermission(event.player, loc, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onInventoryOpen(event: InventoryOpenEvent) {
        val player = event.player as? Player ?: return
        val holder = event.inventory.holder ?: return
        if (holder is Player) return
        val loc = inventoryHolderLocation(holder) ?: return
        if (!checkPermission(player, loc, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onInventoryMoveItem(event: InventoryMoveItemEvent) {
        val srcLoc = inventoryHolderLocation(event.source.holder) ?: return
        val dstLoc = inventoryHolderLocation(event.destination.holder) ?: return
        if (!isWorldActive(srcLoc.world?.name) && !isWorldActive(dstLoc.world?.name)) return
        val srcClaim = claimManager.getClaimAt(srcLoc)
        val dstClaim = claimManager.getClaimAt(dstLoc)
        if (srcClaim == null && dstClaim == null) return
        if (srcClaim == null || dstClaim == null) {
            event.isCancelled = true
            return
        }
        if (dstClaim.id == srcClaim.id) return
        val srcTop = srcClaim.parent ?: srcClaim
        val dstTop = dstClaim.parent ?: dstClaim
        if (srcTop.id != dstTop.id) {
            if (dstTop.ownerId != srcTop.ownerId || srcTop.ownerId == null) {
                event.isCancelled = true
            }
            return
        }
        if (srcClaim.inheritNothing || dstClaim.inheritNothing) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDispense(event: BlockDispenseEvent) {
        val fromBlock = event.block
        if (!isWorldActive(fromBlock.world.name)) return
        val dispenser = fromBlock.blockData as? Dispenser ?: return
        val toBlock = fromBlock.getRelative(dispenser.facing)
        val fromClaim = claimManager.getClaimAt(fromBlock.location)
        val toClaim = claimManager.getClaimAt(toBlock.location)
        if (isBorderProtected(fromClaim, toClaim)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onStructureGrow(event: StructureGrowEvent) {
        val cfg = configProvider()
        if (!cfg.limitTreeGrowth || !cfg.isWorldEnabled(event.world.name)) return
        val sourceClaim = claimManager.getClaimAt(event.location)
        val placer = event.player

        event.blocks.removeIf { blockState ->
            val targetClaim = claimManager.getClaimAt(blockState.location)
            if (!isBorderProtected(sourceClaim, targetClaim)) {
                false
            } else if (placer == null) {
                val srcTop = sourceClaim?.parent ?: sourceClaim
                val dstTop = targetClaim?.parent ?: targetClaim
                val sameOwner = srcTop?.ownerId != null && dstTop != null && srcTop.ownerId == dstTop.ownerId &&
                    sourceClaim?.inheritNothing != true && targetClaim?.inheritNothing != true
                !sameOwner
            } else {
                targetClaim != null && !targetClaim.hasPermission(placer.uniqueId, ClaimPermission.BUILD, isBypassing(placer))
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPortalCreate(event: PortalCreateEvent) {
        val cfg = configProvider()
        if (!cfg.isWorldEnabled(event.world.name)) return
        val player = event.entity as? Player
        if (player == null && !cfg.preventNonPlayerPortals) return

        for (blockState in event.blocks) {
            val claim = claimManager.getClaimAt(blockState.location) ?: continue
            if (player == null || !claim.hasPermission(player.uniqueId, ClaimPermission.BUILD, isBypassing(player))) {
                if (player != null) {
                    actionBar.sendDenial(player, "deny-build", mapOf("owner" to claim.ownerName()))
                }
                event.isCancelled = true
                return
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerPortal(event: PlayerPortalEvent) {
        val player = event.player
        val from = event.from.clone()
        val to: Location? = event.to
        if (to == null || !isWorldActive(to.world?.name)) return
        val destClaim = claimManager.getClaimAt(to) ?: return
        if (destClaim.hasPermission(player.uniqueId, ClaimPermission.ACCESS, isBypassing(player))) return

        portalReturnLocations[player.uniqueId] = from
        scheduler.runForEntityDelayed(player, 300L) {
            val returnLoc = portalReturnLocations.remove(player.uniqueId) ?: return@runForEntityDelayed
            if (!player.isOnline) return@runForEntityDelayed
            val blockType = player.location.block.type
            if (blockType == Material.NETHER_PORTAL || player.portalCooldown > 0) {
                val stillInClaim = claimManager.getClaimAt(player.location)
                if (stillInClaim != null && !stillInClaim.hasPermission(
                        player.uniqueId, ClaimPermission.ACCESS, isBypassing(player)
                    )
                ) {
                    player.teleportAsync(returnLoc).thenAccept { ok ->
                        if (ok && player.isOnline) {
                            messages.send(player, "portal-trap-rescued")
                        }
                    }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerJoin(event: PlayerJoinEvent) {
        val player = event.player
        claimManager.touchPlayerActivity(player.uniqueId)
        if (!isWorldActive(player.world.name)) return
        if (player.location.block.type == Material.NETHER_PORTAL) {
            val claim = claimManager.getClaimAt(player.location)
            if (claim != null && !claim.hasPermission(player.uniqueId, ClaimPermission.ACCESS, isBypassing(player))) {
                val b = claim.bounds
                val safeX = b.minX - 2
                val safeZ = player.location.blockZ
                val probeLoc = Location(player.world, safeX + 0.5, player.location.y, safeZ + 0.5)
                scheduler.runForEntityDelayed(player, 80L) {
                    if (player.isOnline && player.location.block.type == Material.NETHER_PORTAL) {
                        scheduler.runAtLocation(probeLoc) {
                            val safeLoc = findSafeTeleportLocation(player.world, safeX, safeZ, player.location.blockY)
                                ?: return@runAtLocation
                            player.teleportAsync(safeLoc).thenAccept { ok ->
                                if (ok && player.isOnline) {
                                    messages.send(player, "portal-trap-rescued")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPlayerFish(event: PlayerFishEvent) {
        val caught = event.caught ?: return
        if (caught is Enemy) return
        if (!checkPermission(event.player, caught.location, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onLeashEntity(event: PlayerLeashEntityEvent) {
        if (!checkPermission(event.player, event.entity.location, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onUnleashEntity(event: PlayerUnleashEntityEvent) {
        if (!checkPermission(event.player, event.entity.location, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityPlace(event: EntityPlaceEvent) {
        val player = event.player ?: return
        if (!checkPermission(player, event.block.location, ClaimPermission.BUILD)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockFertilize(event: BlockFertilizeEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val player = event.player
        if (player != null) {
            if (!checkPermission(player, event.block.location, ClaimPermission.BUILD)) {
                event.isCancelled = true
                return
            }
            event.blocks.removeIf { blockState ->
                val claim = claimManager.getClaimAt(blockState.location) ?: return@removeIf false
                !claim.hasPermission(player.uniqueId, ClaimPermission.BUILD, isBypassing(player))
            }
        } else {
            val sourceClaim = claimManager.getClaimAt(event.block.location)
            event.blocks.removeIf { blockState ->
                val targetClaim = claimManager.getClaimAt(blockState.location)
                isBorderProtected(sourceClaim, targetClaim)
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityInteract(event: EntityInteractEvent) {
        val entity = event.entity
        if (entity is Player) return
        if (!isWorldActive(event.block.world.name)) return
        val claim = claimManager.getClaimAt(event.block.location) ?: return

        if (entity is Projectile) {
            val shooter = entity.shooter as? Player
            if (shooter != null) {
                val required = if (event.block.type in PHYSICAL_BUILD_BLOCKS) {
                    ClaimPermission.BUILD
                } else {
                    ClaimPermission.ACCESS
                }
                if (!claim.hasPermission(shooter.uniqueId, required, isBypassing(shooter))) {
                    actionBar.sendDenial(shooter, required.denialKey, mapOf("owner" to claim.ownerName()))
                    event.isCancelled = true
                }
                return
            }
        }

        if (event.block.type in PHYSICAL_BUILD_BLOCKS &&
            !claim.flag(ClaimFlag.MOB_GRIEFING, configProvider().defaultFlags)
        ) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPotionSplash(event: PotionSplashEvent) {
        val thrower = event.potion.shooter as? Player ?: return
        val hasHarmful = event.potion.effects.any { isHarmfulEffect(it) }
        if (!hasHarmful) return
        val cfg = configProvider()
        for (entity in event.affectedEntities) {
            if (entity is Enemy) continue
            if (!isWorldActive(entity.world.name)) continue
            val claim = claimManager.getClaimAt(entity.location) ?: continue
            if (entity is Player && entity.uniqueId != thrower.uniqueId) {
                if (!claim.flag(ClaimFlag.PVP, cfg.defaultFlags) && !isBypassing(thrower)) {
                    event.setIntensity(entity, 0.0)
                }
            } else if (entity !is Player) {
                if (!claim.hasPermission(thrower.uniqueId, ClaimPermission.CONTAINER, isBypassing(thrower))) {
                    event.setIntensity(entity, 0.0)
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onAreaEffectCloudApply(event: AreaEffectCloudApplyEvent) {
        val thrower = event.entity.source as? Player ?: return
        val cloud = event.entity
        val hasHarmful = cloud.customEffects.any { isHarmfulEffect(it) } ||
            runCatching { cloud.basePotionType?.potionEffects?.any { isHarmfulEffect(it) } == true }.getOrDefault(false)
        if (!hasHarmful) return
        val cfg = configProvider()
        event.affectedEntities.removeIf { entity ->
            if (entity is Enemy) return@removeIf false
            if (!isWorldActive(entity.world.name)) return@removeIf false
            val claim = claimManager.getClaimAt(entity.location) ?: return@removeIf false
            if (entity is Player && entity.uniqueId != thrower.uniqueId) {
                !claim.flag(ClaimFlag.PVP, cfg.defaultFlags) && !isBypassing(thrower)
            } else if (entity !is Player) {
                !claim.hasPermission(thrower.uniqueId, ClaimPermission.CONTAINER, isBypassing(thrower))
            } else {
                false
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityBlockForm(event: EntityBlockFormEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val entity = event.entity
        val claim = claimManager.getClaimAt(event.block.location) ?: return
        if (entity is Player) {
            if (!claim.hasPermission(entity.uniqueId, ClaimPermission.BUILD, isBypassing(entity))) {
                event.isCancelled = true
            }
        } else if (!claim.flag(ClaimFlag.MOB_GRIEFING, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onInteractEntity(event: PlayerInteractEntityEvent) {
        val entity = event.rightClicked
        val required = when (entity) {
            is Animals, is ArmorStand, is Hanging, is Vehicle -> ClaimPermission.CONTAINER
            else -> ClaimPermission.ACCESS
        }
        if (!checkPermission(event.player, entity.location, required)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBucketEntity(event: PlayerBucketEntityEvent) {
        if (!checkPermission(event.player, event.entity.location, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onShearEntity(event: PlayerShearEntityEvent) {
        if (!checkPermission(event.player, event.entity.location, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onArmorStandManipulate(event: PlayerArmorStandManipulateEvent) {
        if (!checkPermission(event.player, event.rightClicked.location, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onHangingPlace(event: HangingPlaceEvent) {
        val player = event.player ?: return
        if (!checkPermission(player, event.entity.location, ClaimPermission.BUILD)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onHangingBreak(event: HangingBreakByEntityEvent) {
        if (!isWorldActive(event.entity.world.name)) return
        val claim = claimManager.getClaimAt(event.entity.location) ?: return
        val remover = resolvePlayerDamager(event.remover)
        if (remover != null) {
            if (!checkPermission(remover, event.entity.location, ClaimPermission.BUILD)) {
                event.isCancelled = true
            }
        } else if (!claim.flag(ClaimFlag.EXPLOSIONS, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onHangingBreakNonEntity(event: HangingBreakEvent) {
        if (event is HangingBreakByEntityEvent) return
        if (event.cause != HangingBreakEvent.RemoveCause.EXPLOSION) return
        if (!isWorldActive(event.entity.world.name)) return
        val claim = claimManager.getClaimAt(event.entity.location) ?: return
        if (!claim.flag(ClaimFlag.EXPLOSIONS, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onVehicleDamage(event: VehicleDamageEvent) {
        val attacker = resolvePlayerDamager(event.attacker) ?: return
        if (!checkPermission(attacker, event.vehicle.location, ClaimPermission.CONTAINER)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onVehicleEnter(event: VehicleEnterEvent) {
        val player = event.entered as? Player ?: return
        if (!checkPermission(player, event.vehicle.location, ClaimPermission.ACCESS)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityDamageByEntity(event: EntityDamageByEntityEvent) {
        val target = event.entity
        if (!isWorldActive(target.world.name)) return
        val attacker = resolvePlayerDamager(event.damager)
        val cfg = configProvider()

        if (target is Player && attacker != null && target.uniqueId != attacker.uniqueId) {
            val targetClaim = claimManager.getClaimAt(target.location)
            val attackerClaim = claimManager.getClaimAt(attacker.location)
            val pvpDenied = (targetClaim != null && !targetClaim.flag(
                ClaimFlag.PVP, cfg.defaultFlags
            )) || (attackerClaim != null && !attackerClaim.flag(ClaimFlag.PVP, cfg.defaultFlags))
            if (pvpDenied && !isBypassing(attacker)) {
                actionBar.sendDenial(attacker, "deny-pvp")
                event.isCancelled = true
                return
            }
        }

        if (target !is Enemy && target !is Player) {
            if (attacker != null) {
                if (!checkPermission(attacker, target.location, ClaimPermission.CONTAINER)) {
                    event.isCancelled = true
                }
                return
            }
            val isExplosion = event.cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION ||
                event.cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION ||
                event.damager is Explosive ||
                event.damager is Creeper
            if (isExplosion) {
                val claim = claimManager.getClaimAt(target.location)
                if (claim != null && !claim.flag(ClaimFlag.EXPLOSIONS, cfg.defaultFlags)) {
                    event.isCancelled = true
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityDamageByBlock(event: EntityDamageByBlockEvent) {
        if (event.cause != EntityDamageEvent.DamageCause.BLOCK_EXPLOSION) return
        val target = event.entity
        if (target is Enemy || target is Player) return
        if (!isWorldActive(target.world.name)) return
        val claim = claimManager.getClaimAt(target.location) ?: return
        if (!claim.flag(ClaimFlag.EXPLOSIONS, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onTNTPrime(event: TNTPrimeEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val claim = claimManager.getClaimAt(event.block.location) ?: return
        val player = resolvePlayerDamager(event.primingEntity)
        if (player != null) {
            if (!claim.hasPermission(player.uniqueId, ClaimPermission.BUILD, isBypassing(player))) {
                actionBar.sendDenial(player, "deny-build", mapOf("owner" to claim.ownerName()))
                event.isCancelled = true
            }
            return
        }
        if (!claim.flag(ClaimFlag.EXPLOSIONS, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onProjectileHit(event: ProjectileHitEvent) {
        val hitBlock = event.hitBlock ?: return
        if (!isWorldActive(hitBlock.world.name)) return
        val claim = claimManager.getClaimAt(hitBlock.location) ?: return
        val type = hitBlock.type
        val projectile = event.entity
        val shooter = projectile.shooter as? Player
        val defaults = configProvider().defaultFlags

        val required: ClaimPermission? = when {
            type in PROJECTILE_DESTRUCTIBLE_BLOCKS -> ClaimPermission.BUILD
            type == Material.CAMPFIRE || type == Material.SOUL_CAMPFIRE || isCandleBlock(type) ->
                ClaimPermission.BUILD
            type == Material.BELL || type == Material.TARGET || isButtonBlock(type) ||
                type == Material.LEVER || type == Material.TRIPWIRE -> ClaimPermission.ACCESS
            projectile is Fireball -> classifyBlockInteraction(hitBlock)
            else -> null
        }
        if (required == null) return

        if (shooter != null) {
            if (!claim.hasPermission(shooter.uniqueId, required, isBypassing(shooter))) {
                actionBar.sendDenial(shooter, required.denialKey, mapOf("owner" to claim.ownerName()))
                event.isCancelled = true
            }
            return
        }

        if (type == Material.TNT && !claim.flag(ClaimFlag.EXPLOSIONS, defaults)) {
            event.isCancelled = true
        } else if ((type in PROJECTILE_DESTRUCTIBLE_BLOCKS) && !claim.flag(ClaimFlag.MOB_GRIEFING, defaults)) {
            event.isCancelled = true
        } else if ((type == Material.CAMPFIRE || type == Material.SOUL_CAMPFIRE || isCandleBlock(type)) &&
            !claim.flag(ClaimFlag.FIRE_SPREAD, defaults)
        ) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onCreatureSpawn(event: CreatureSpawnEvent) {
        if (event.entity !is Enemy) return
        if (event.spawnReason.name !in HOSTILE_SPAWN_REASON_NAMES) return
        if (!isWorldActive(event.location.world?.name)) return
        val claim = claimManager.getClaimAt(event.location) ?: return
        if (!claim.flag(ClaimFlag.HOSTILE_SPAWNS, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityExplode(event: EntityExplodeEvent) {
        if (!isWorldActive(event.location.world?.name)) return
        val defaults = configProvider().defaultFlags
        event.blockList().removeIf { block ->
            val claim = claimManager.getClaimAt(block.location)
            claim != null && !claim.flag(ClaimFlag.EXPLOSIONS, defaults)
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val defaults = configProvider().defaultFlags
        event.blockList().removeIf { block ->
            val claim = claimManager.getClaimAt(block.location)
            claim != null && !claim.flag(ClaimFlag.EXPLOSIONS, defaults)
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onEntityChangeBlock(event: EntityChangeBlockEvent) {
        val entity = event.entity
        if (entity is FallingBlock) return
        if (!isWorldActive(event.block.world.name)) return
        if (entity is Player) {
            if (!checkPermission(entity, event.block.location, ClaimPermission.BUILD)) {
                event.isCancelled = true
            }
            return
        }
        val claim = claimManager.getClaimAt(event.block.location) ?: return
        if (entity is Projectile) {
            val shooter = entity.shooter as? Player
            if (shooter != null) {
                if (!claim.hasPermission(shooter.uniqueId, ClaimPermission.BUILD, isBypassing(shooter))) {
                    actionBar.sendDenial(shooter, "deny-build", mapOf("owner" to claim.ownerName()))
                    event.isCancelled = true
                }
                return
            }
        }
        if (!claim.flag(ClaimFlag.MOB_GRIEFING, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockBurn(event: BlockBurnEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val claim = claimManager.getClaimAt(event.block.location) ?: return
        if (!claim.flag(ClaimFlag.FIRE_SPREAD, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockSpread(event: BlockSpreadEvent) {
        if (event.source.type != Material.FIRE) return
        if (!isWorldActive(event.block.world.name)) return
        val claim = claimManager.getClaimAt(event.block.location) ?: return
        if (!claim.flag(ClaimFlag.FIRE_SPREAD, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockIgnite(event: BlockIgniteEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val player = event.player
        if (player != null) {
            if (!checkPermission(player, event.block.location, ClaimPermission.BUILD)) {
                event.isCancelled = true
            }
            return
        }
        val claim = claimManager.getClaimAt(event.block.location) ?: return
        if (!claim.flag(ClaimFlag.FIRE_SPREAD, configProvider().defaultFlags)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onLiquidFlow(event: BlockFromToEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val fromClaim = claimManager.getClaimAt(event.block.location)
        val toClaim = claimManager.getClaimAt(event.toBlock.location)
        if (isBorderProtected(fromClaim, toClaim)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPistonExtend(event: BlockPistonExtendEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val affected = buildList {
            add(event.block.getRelative(event.direction))
            for (b in event.blocks) {
                add(b)
                add(b.getRelative(event.direction))
            }
        }
        checkPistonBoundary(event.block, affected) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPistonRetract(event: BlockPistonRetractEvent) {
        if (!isWorldActive(event.block.world.name)) return
        val affected = buildList {
            for (b in event.blocks) {
                add(b)
                if (event.isSticky) {
                    add(b.getRelative(event.direction))
                }
            }
        }
        checkPistonBoundary(event.block, affected) {
            event.isCancelled = true
        }
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        val player = event.player
        portalReturnLocations.remove(player.uniqueId)
        visualizer.clear(player)
        bossBar.hideAll(player)
        actionBar.clearSession(player.uniqueId)
        sessions.clear(player.uniqueId)
        claimManager.clearTracking(player.uniqueId)
    }

    private fun isBorderProtected(fromClaim: Claim?, toClaim: Claim?): Boolean {
        if (toClaim == null) return false
        if (fromClaim != null && fromClaim.id == toClaim.id) return false
        val fromTop = fromClaim?.parent ?: fromClaim
        val toTop = toClaim.parent ?: toClaim
        if (fromTop?.id != toTop.id) {
            if (toClaim.inheritNothing || fromClaim?.inheritNothing == true) return true
            return !(fromTop != null && fromTop.ownerId != null && fromTop.ownerId == toTop.ownerId)
        }
        return toClaim.inheritNothing || (fromClaim != null && fromClaim.inheritNothing)
    }

    private inline fun checkPistonBoundary(piston: Block, affected: List<Block>, cancel: () -> Unit) {
        val defaults = configProvider().defaultFlags
        val pistonClaim = claimManager.getClaimAt(piston.location)
        for (b in affected) {
            val targetClaim = claimManager.getClaimAt(b.location)
            if (targetClaim != null && isBorderProtected(pistonClaim, targetClaim)) {
                if (!targetClaim.flag(ClaimFlag.PISTON_CROSS_BORDER, defaults)) {
                    cancel()
                    return
                }
            }
        }
    }

    private fun resolvePlayerDamager(entity: Entity?, depth: Int = 0): Player? {
        if (depth > 3) return null
        return when (entity) {
            is Player -> entity
            is Projectile -> entity.shooter as? Player
            is TNTPrimed -> resolvePlayerDamager(entity.source, depth + 1)
            is Tameable -> entity.owner as? Player
            else -> null
        }
    }

    private fun inventoryHolderLocation(holder: InventoryHolder?): Location? = when (holder) {
        is BlockInventoryHolder -> holder.block.location
        is Entity -> holder.location
        else -> null
    }

    internal fun isHarmfulEffectKey(key: String): Boolean =
        key.lowercase() in HARMFUL_EFFECT_KEYS

    private fun isHarmfulEffect(effect: PotionEffect): Boolean {
        if (isHarmfulEffectKey(effect.type.key().value())) return true
        return runCatching {
            val cat = runCatching { effect.type.javaClass.getMethod("getEffectCategory").invoke(effect.type) }
                .getOrNull()
                ?: runCatching { effect.type.javaClass.getMethod("getCategory").invoke(effect.type) }.getOrNull()
            cat?.toString()?.equals("HARMFUL", ignoreCase = true) == true
        }.getOrDefault(false)
    }

    private fun hasServerTags(): Boolean {
        val srv: org.bukkit.Server? = runCatching { org.bukkit.Bukkit.getServer() }.getOrNull()
        return srv != null
    }

    private fun isBedBlock(type: Material): Boolean =
        if (hasServerTags()) Tag.BEDS.isTagged(type) else type.name.endsWith("_BED")

    private fun isDoorBlock(type: Material): Boolean =
        if (hasServerTags()) Tag.DOORS.isTagged(type) else type.name.endsWith("_DOOR")

    private fun isTrapdoorBlock(type: Material): Boolean =
        if (hasServerTags()) Tag.TRAPDOORS.isTagged(type) else type.name.endsWith("_TRAPDOOR")

    private fun isFenceGateBlock(type: Material): Boolean =
        if (hasServerTags()) Tag.FENCE_GATES.isTagged(type) else type.name.endsWith("_FENCE_GATE")

    private fun isButtonBlock(type: Material): Boolean =
        if (hasServerTags()) Tag.BUTTONS.isTagged(type) else type.name.endsWith("_BUTTON")

    private fun isCandleBlock(type: Material): Boolean =
        if (hasServerTags()) Tag.CANDLES.isTagged(type) || Tag.CANDLE_CAKES.isTagged(type)
        else type.name.endsWith("CANDLE") || type.name.endsWith("CANDLE_CAKE")

    private fun isLogBlock(type: Material): Boolean =
        if (hasServerTags()) Tag.LOGS.isTagged(type) else type.name.endsWith("_LOG") || type.name.endsWith("_WOOD")

    private fun isFlowerPotBlock(type: Material): Boolean =
        if (hasServerTags()) type == Material.FLOWER_POT || Tag.FLOWER_POTS.isTagged(type)
        else type == Material.FLOWER_POT || type.name.startsWith("POTTED_")

    private fun classifyBlockInteraction(block: Block): ClaimPermission? {
        val type = block.type
        if (block.state is BlockInventoryHolder) return ClaimPermission.CONTAINER
        if (type == Material.ENDER_CHEST) return null
        if (isBedBlock(type) || isDoorBlock(type) || isTrapdoorBlock(type) ||
            isFenceGateBlock(type) || isButtonBlock(type) ||
            type == Material.LEVER || type == Material.REPEATER || type == Material.COMPARATOR ||
            type == Material.DAYLIGHT_DETECTOR || type == Material.NOTE_BLOCK || type == Material.BELL
        ) {
            return ClaimPermission.ACCESS
        }
        if (type == Material.ANVIL || type == Material.CHIPPED_ANVIL || type == Material.DAMAGED_ANVIL ||
            type == Material.BEACON || type == Material.LECTERN || isFlowerPotBlock(type) ||
            type == Material.CAULDRON || type == Material.WATER_CAULDRON ||
            type == Material.LAVA_CAULDRON || type == Material.POWDER_SNOW_CAULDRON ||
            type == Material.JUKEBOX || type == Material.SWEET_BERRY_BUSH ||
            type == Material.COMPOSTER || type == Material.CAMPFIRE || type == Material.SOUL_CAMPFIRE ||
            type == Material.RESPAWN_ANCHOR || type == Material.BEEHIVE || type == Material.BEE_NEST ||
            type == Material.CAVE_VINES || type == Material.CAVE_VINES_PLANT ||
            type == Material.CAKE || type == Material.DECORATED_POT || type == Material.CHISELED_BOOKSHELF ||
            type == Material.DRAGON_EGG || isCandleBlock(type)
        ) {
            return ClaimPermission.CONTAINER
        }
        return null
    }

    private fun classifyToolInteraction(block: Block, itemType: Material?): ClaimPermission? {
        if (itemType == null || itemType == Material.AIR) return null
        val itemName = itemType.name
        val blockType = block.type
        val blockName = blockType.name
        return when {
            itemName.endsWith("_AXE") && (isLogBlock(blockType) || blockType == Material.BAMBOO_BLOCK ||
                blockName.contains("COPPER") || blockName.contains("SIGN")) -> ClaimPermission.BUILD
            itemName.endsWith("_HOE") && blockType in TILLABLE_BLOCKS -> ClaimPermission.BUILD
            itemName.endsWith("_SHOVEL") && (blockType in TILLABLE_BLOCKS ||
                blockType == Material.CAMPFIRE || blockType == Material.SOUL_CAMPFIRE) -> ClaimPermission.BUILD
            itemType == Material.HONEYCOMB && (blockName.contains("COPPER") || blockName.contains("SIGN")) ->
                ClaimPermission.BUILD
            itemType == Material.SHEARS && blockType == Material.PUMPKIN -> ClaimPermission.BUILD
            itemType == Material.BRUSH && (blockType == Material.SUSPICIOUS_SAND ||
                blockType == Material.SUSPICIOUS_GRAVEL) -> ClaimPermission.BUILD
            itemType == Material.BONE_MEAL -> ClaimPermission.BUILD
            (itemType == Material.INK_SAC || itemType == Material.GLOW_INK_SAC || itemName.endsWith("_DYE")) &&
                blockName.contains("SIGN") -> ClaimPermission.BUILD
            itemType == Material.FLINT_AND_STEEL || itemType == Material.FIRE_CHARGE -> ClaimPermission.BUILD
            itemType == Material.END_CRYSTAL || itemType == Material.ARMOR_STAND ||
                itemName.endsWith("_SPAWN_EGG") || itemName.endsWith("_BOAT") ||
                itemName.endsWith("_CHEST_BOAT") || itemName.endsWith("_RAFT") ||
                itemName.endsWith("MINECART") -> ClaimPermission.BUILD
            else -> null
        }
    }

    companion object {
        private val PHYSICAL_BUILD_BLOCKS = setOf(
            Material.FARMLAND,
            Material.TURTLE_EGG,
            Material.SNIFFER_EGG,
        )

        private val PROJECTILE_DESTRUCTIBLE_BLOCKS = setOf(
            Material.DECORATED_POT,
            Material.CHORUS_FLOWER,
            Material.POINTED_DRIPSTONE,
            Material.TNT,
        )

        private val HOSTILE_SPAWN_REASON_NAMES = setOf(
            "NATURAL",
            "JOCKEY",
            "CHUNK_GEN",
            "SPAWNER",
            "REINFORCEMENTS",
            "PATROL",
            "RAID",
            "VILLAGE_INVASION",
            "NETHER_PORTAL",
            "SILVERFISH_BLOCK",
            "TRIAL_SPAWNER",
        )

        private val TILLABLE_BLOCKS = setOf(
            Material.DIRT,
            Material.GRASS_BLOCK,
            Material.COARSE_DIRT,
            Material.ROOTED_DIRT,
            Material.DIRT_PATH,
            Material.MYCELIUM,
            Material.PODZOL,
        )

        private val HARMFUL_EFFECT_KEYS = setOf(
            "poison",
            "instant_damage",
            "harm",
            "wither",
            "slowness",
            "slow",
            "weakness",
            "mining_fatigue",
            "slow_digging",
            "blindness",
            "darkness",
            "hunger",
            "nausea",
            "confusion",
            "levitation",
            "bad_omen",
            "raid_omen",
            "trial_omen",
            "unluck",
            "oozing",
            "weaving",
            "wind_charged",
            "infested",
        )
    }
}
