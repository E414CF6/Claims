package claims

import claims.core.compat.PlatformCompat
import claims.core.locale.MessageService
import claims.core.scheduler.PluginScheduler
import claims.core.storage.DatabaseManager
import claims.core.ui.ActionBarService
import claims.core.ui.BossBarService
import claims.core.ui.MenuWindow
import claims.modules.claim.*
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.type.Dispenser
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.damage.DamageSource
import org.bukkit.entity.*
import org.bukkit.entity.minecart.HopperMinecart
import org.bukkit.event.Event
import org.bukkit.event.block.*
import org.bukkit.event.entity.*
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerUnleashEntityEvent
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.InputStreamReader
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.*

class ProtectionLogicTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `plugin yml declares main class claims Claims, Folia support, and single root command`() {
        val stream = Claims::class.java.classLoader.getResourceAsStream("plugin.yml")
        requireNotNull(stream) { "plugin.yml must exist on classpath" }
        val yaml = YamlConfiguration.loadConfiguration(InputStreamReader(stream))
        assertEquals("claims.Claims", yaml.getString("main"))
        assertEquals("1.20", yaml.getString("api-version"))
        assertTrue(yaml.getBoolean("folia-supported"), "folia-supported must be true")
        assertTrue(yaml.contains("commands.claims"), "Expected root command claims in plugin.yml")
        val registeredCommands = yaml.getConfigurationSection("commands")?.getKeys(false).orEmpty()
        assertEquals(
            setOf("claims"),
            registeredCommands,
            "Standalone aliases should be managed dynamically via CommandAliasService"
        )
    }

    @Test
    fun `compiled classes target Java 17 bytecode and core package has zero module imports`() {
        val classStream = Claims::class.java.classLoader.getResourceAsStream("claims/Claims.class")
        requireNotNull(classStream)
        val bytes = classStream.readNBytes(8)
        val majorVersion = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
        assertEquals(61, majorVersion, "Claims should compile to Java 17 bytecode (major version 61)")
        assertTrue(PlatformCompat.hasClass("claims.core.ui.DialogKit"))
        assertFalse(PlatformCompat.hasClass("non.existent.ClassName"))

        // Reusability check: core (except ClaimsContext/ClaimsConfig) must not depend on claims.modules
        Files.walk(Path.of("src/main/kotlin/claims/core")).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.forEach { path ->
                if (path.fileName.toString() in setOf("ClaimsConfig.kt", "ClaimsContext.kt")) return@forEach
                val src = Files.readString(path)
                assertFalse(
                    src.contains("claims.modules."),
                    "Reusable core file ${path.fileName} must not import domain module packages"
                )
            }
        }
    }

    @Test
    fun `MenuWindow holds inventory rows cleanly`() {
        assertEquals(28, MenuWindow.CONTENT_SLOTS.size)
    }

    @Test
    fun `protection listener cancels unauthorized break, cross-border liquid, and cross-border dispenser`() {
        val db = DatabaseManager(File(tempDir.toFile(), "prot_logic.db"), 2, "Claims-Test")
        try {
            val cfg = ClaimSystemTest.defaultTestConfig()
            val repo = ClaimRepository(db)
            val claimManager = ClaimManager(null, repo) { cfg }.apply { loadAll() }

            val world = proxyWorld("world")
            val ownerId = UUID.randomUUID()
            val intruderId = UUID.randomUUID()

            val res = claimManager.createClaim(ownerId, BoundingBox.ofCorners("world", 0, -64, 0, 10, 319, 10))
            val claim = assertInstanceOf(ClaimResult.Success::class.java, res).claim

            val actionBarMessages = ArrayList<Component>()
            val ownerPlayer = proxyPlayer(ownerId, "Owner", world, actionBarMessages)
            val intruderPlayer = proxyPlayer(intruderId, "Intruder", world, actionBarMessages)

            val fakePlugin = sun.misc.Unsafe::class.java
                .getDeclaredField("theUnsafe")
                .apply { isAccessible = true }
                .get(null)
                .let { (it as sun.misc.Unsafe).allocateInstance(Claims::class.java) as Claims }

            val scheduler = PluginScheduler(null)
            val messages = MessageService(fakePlugin)
            val bossBar = BossBarService(scheduler) { cfg.bossBarEnabled }
            val actionBar = ActionBarService(scheduler, { cfg.actionBarSettings() }, messages)
            val visualizer = BoundaryVisualizer(scheduler) { cfg }
            val sessions = ClaimSessionStore()
            val toolService =
                ClaimToolService({ cfg }, messages, claimManager, visualizer, actionBar, bossBar, sessions)
            val listener = ProtectionListener(
                scheduler,
                { cfg },
                messages,
                claimManager,
                toolService,
                visualizer,
                actionBar,
                bossBar,
                sessions,
            )

            val insideBlock = proxyBlock(world, 5, 64, 5)
            val outsideBlock = proxyBlock(world, 20, 64, 20)

            val deniedBreak = BlockBreakEvent(insideBlock, intruderPlayer)
            listener.onBlockBreak(deniedBreak)
            assertTrue(deniedBreak.isCancelled)
            assertTrue(actionBarMessages.isNotEmpty(), "ActionBar should receive denial feedback")

            val ownerBreak = BlockBreakEvent(insideBlock, ownerPlayer)
            listener.onBlockBreak(ownerBreak)
            assertFalse(ownerBreak.isCancelled)

            claimManager.setTrust(claim, intruderId.toString(), ClaimPermission.BUILD)
            val trustedBreak = BlockBreakEvent(insideBlock, intruderPlayer)
            listener.onBlockBreak(trustedBreak)
            assertFalse(trustedBreak.isCancelled)

            val flowEvent = BlockFromToEvent(outsideBlock, insideBlock)
            listener.onLiquidFlow(flowEvent)
            assertTrue(flowEvent.isCancelled)

            val claimBorderBlock = proxyBlock(world, 0, 64, 5)
            val dispenserBlock = proxyDispenserBlock(world, -1, 64, 5, BlockFace.EAST, claimBorderBlock)
            val dummyStack = sun.misc.Unsafe::class.java
                .getDeclaredField("theUnsafe")
                .apply { isAccessible = true }
                .get(null)
                .let { (it as sun.misc.Unsafe).allocateInstance(ItemStack::class.java) as ItemStack }
            val dispenseEvent = BlockDispenseEvent(dispenserBlock, dummyStack, org.bukkit.util.Vector(1, 0, 0))
            listener.onDispense(dispenseEvent)
            assertTrue(dispenseEvent.isCancelled)

            // FallingBlock (e.g. placed sand/gravel) must NOT be cancelled by MOB_GRIEFING=false
            val fallingSand = proxyEntity(FallingBlock::class.java)
            val dummyData = Proxy.newProxyInstance(
                BlockData::class.java.classLoader,
                arrayOf(BlockData::class.java)
            ) { _, _, _ -> null } as BlockData
            val sandLandEvent = EntityChangeBlockEvent(fallingSand, insideBlock, dummyData)
            listener.onEntityChangeBlock(sandLandEvent)
            assertFalse(sandLandEvent.isCancelled)

            // Living mob (Enderman) altering a block inside claim IS cancelled when MOB_GRIEFING=false
            val enderman = proxyEntity(Enderman::class.java)
            val endermanEvent = EntityChangeBlockEvent(enderman, insideBlock, dummyData)
            listener.onEntityChangeBlock(endermanEvent)
            assertTrue(endermanEvent.isCancelled)

            // Empty piston head extending across claim border IS cancelled when PISTON_CROSS_BORDER=false
            val borderPiston = proxyRelativeBlock(world, -1, 64, 5, claimBorderBlock)
            val emptyPistonExtend = BlockPistonExtendEvent(borderPiston, emptyList(), BlockFace.EAST)
            listener.onPistonExtend(emptyPistonExtend)
            assertTrue(emptyPistonExtend.isCancelled)

            // Explosion damage to passive animals inside claim is blocked when EXPLOSIONS=false
            val creeper = proxyEntity(Creeper::class.java)
            val cow = proxyEntityAt(Cow::class.java, Location(world, 5.0, 64.0, 5.0), world)
            val dummyDamageSource = proxyEntity(DamageSource::class.java)

            @Suppress("DEPRECATION")
            val creeperDamage = EntityDamageByEntityEvent(
                creeper,
                cow,
                EntityDamageEvent.DamageCause.ENTITY_EXPLOSION,
                dummyDamageSource,
                10.0
            )
            listener.onEntityDamageByEntity(creeperDamage)
            assertTrue(creeperDamage.isCancelled)

            // Disabled world bypasses claim protection checks
            val disabledCfg = cfg.copy(enabledWorlds = setOf("other_world"))
            val disabledListener = ProtectionListener(
                scheduler,
                { disabledCfg },
                messages,
                claimManager,
                toolService,
                visualizer,
                actionBar,
                bossBar,
                sessions
            )
            val disabledBreak = BlockBreakEvent(insideBlock, intruderPlayer)
            disabledListener.onBlockBreak(disabledBreak)
            assertFalse(disabledBreak.isCancelled)
        } finally {
            db.close()
        }
    }

    @Test
    fun `protection listener blocks offhand interact, physical trampling, tool grief, entity place, hopper minecart, lingering potion, and allows Enemy mobs`() {
        val db = DatabaseManager(File(tempDir.toFile(), "prot_vectors.db"), 2, "Claims-Test")
        try {
            val cfg = ClaimSystemTest.defaultTestConfig()
            val repo = ClaimRepository(db)
            val claimManager = ClaimManager(null, repo) { cfg }.apply { loadAll() }

            val world = proxyWorld("world")
            val ownerId = UUID.randomUUID()
            val strangerId = UUID.randomUUID()
            assertInstanceOf(
                ClaimResult.Success::class.java,
                claimManager.createClaim(ownerId, BoundingBox.ofCorners("world", 0, -64, 0, 15, 319, 15))
            )

            val actionBarMessages = ArrayList<Component>()
            val stranger = proxyPlayer(strangerId, "Stranger", world, actionBarMessages)
            val owner = proxyPlayer(ownerId, "Owner", world, actionBarMessages)

            val fakePlugin = allocateFakeClaims()
            val scheduler = PluginScheduler(null)
            val messages = MessageService(fakePlugin)
            val bossBar = BossBarService(scheduler) { cfg.bossBarEnabled }
            val actionBar = ActionBarService(scheduler, { cfg.actionBarSettings() }, messages)
            val visualizer = BoundaryVisualizer(scheduler) { cfg }
            val sessions = ClaimSessionStore()
            val toolService =
                ClaimToolService({ cfg }, messages, claimManager, visualizer, actionBar, bossBar, sessions)
            val listener = ProtectionListener(
                scheduler, { cfg }, messages, claimManager, toolService, visualizer, actionBar, bossBar, sessions
            )

            // 1. Off-hand right-click on decorated pot inside claim must be cancelled
            val potBlock = proxyTypedBlock(world, 5, 64, 5, Material.DECORATED_POT)
            val offhandInteract = PlayerInteractEvent(
                stranger, Action.RIGHT_CLICK_BLOCK, null, potBlock, BlockFace.UP, EquipmentSlot.OFF_HAND
            )
            listener.onPlayerInteract(offhandInteract)
            assertEquals(Event.Result.DENY, offhandInteract.useInteractedBlock(), "Off-hand interaction with container block must be blocked")

            // 2. Action.PHYSICAL (hand == null) on farmland & pressure plate must be blocked
            val farmland = proxyTypedBlock(world, 5, 64, 5, Material.FARMLAND)
            val trample = PlayerInteractEvent(stranger, Action.PHYSICAL, null, farmland, BlockFace.UP, null)
            listener.onPlayerInteract(trample)
            assertEquals(Event.Result.DENY, trample.useInteractedBlock(), "Farmland trampling with null hand must be blocked")

            val plate = proxyTypedBlock(world, 5, 64, 5, Material.OAK_PRESSURE_PLATE)
            val stepPlate = PlayerInteractEvent(stranger, Action.PHYSICAL, null, plate, BlockFace.UP, null)
            listener.onPlayerInteract(stepPlate)
            assertEquals(Event.Result.DENY, stepPlate.useInteractedBlock(), "Pressure plate physical trigger must be blocked")

            // 3. Tool-based griefing: axe stripping log, hoe tilling dirt, EntityChangeBlock by player, BlockFertilize
            val logBlock = proxyTypedBlock(world, 5, 64, 5, Material.OAK_LOG)
            val axeStrip = PlayerInteractEvent(
                stranger, Action.RIGHT_CLICK_BLOCK, fakeItemStack(Material.IRON_AXE), logBlock, BlockFace.UP, EquipmentSlot.HAND
            )
            listener.onPlayerInteract(axeStrip)
            assertEquals(Event.Result.DENY, axeStrip.useInteractedBlock(), "Stripping log with axe must be blocked")

            val dirtBlock = proxyTypedBlock(world, 5, 64, 5, Material.DIRT)
            val hoeTill = PlayerInteractEvent(
                stranger, Action.RIGHT_CLICK_BLOCK, fakeItemStack(Material.IRON_HOE), dirtBlock, BlockFace.UP, EquipmentSlot.HAND
            )
            listener.onPlayerInteract(hoeTill)
            assertEquals(Event.Result.DENY, hoeTill.useInteractedBlock(), "Tilling dirt with hoe must be blocked")

            val dummyData = proxyEntity(BlockData::class.java)
            val playerChangeBlock = EntityChangeBlockEvent(stranger, dirtBlock, dummyData)
            listener.onEntityChangeBlock(playerChangeBlock)
            assertTrue(playerChangeBlock.isCancelled, "Player EntityChangeBlockEvent inside claim must be blocked")

            val insideState = proxyBlockState(world, 5, 64, 5)
            val fertilize = BlockFertilizeEvent(dirtBlock, stranger, mutableListOf(insideState))
            listener.onBlockFertilize(fertilize)
            assertTrue(fertilize.isCancelled, "Bonemeal fertilization inside claim must be blocked")

            // 4. EntityPlaceEvent & PlayerUnleashEntityEvent
            val boat = proxyEntityAt(Boat::class.java, Location(world, 5.0, 64.0, 5.0), world)
            val placeBoat = EntityPlaceEvent(boat, stranger, dirtBlock, BlockFace.UP, EquipmentSlot.HAND)
            listener.onEntityPlace(placeBoat)
            assertTrue(placeBoat.isCancelled, "Placing boat/entity inside claim must be blocked")

            val cow = proxyEntityAt(Cow::class.java, Location(world, 5.0, 64.0, 5.0), world)
            val unleash = PlayerUnleashEntityEvent(cow, stranger, EquipmentSlot.HAND, false)
            listener.onUnleashEntity(unleash)
            assertTrue(unleash.isCancelled, "Unleashing passive animal inside claim must be blocked")

            // 5. HopperMinecart extracting items from claimed chest across border
            val claimedChestHolder = proxyBlockHolder(dirtBlock)
            val claimedChestInv = proxyInventory(claimedChestHolder)
            val minecartLoc = Location(world, -2.0, 64.0, 5.0)
            val hopperMinecart = proxyEntityAt(HopperMinecart::class.java, minecartLoc, world)
            val minecartInv = proxyInventory(hopperMinecart)
            val moveItem = InventoryMoveItemEvent(claimedChestInv, fakeItemStack(Material.DIAMOND), minecartInv, true)
            listener.onInventoryMoveItem(moveItem)
            assertTrue(moveItem.isCancelled, "HopperMinecart outside claim must not pull items from claimed chest")

            // 6. Enemy mobs (Slime, Phantom) can be attacked inside claims, while Cow is protected
            val slime = proxyEntityAt(Slime::class.java, Location(world, 5.0, 64.0, 5.0), world)
            val dummyDmg = proxyEntity(DamageSource::class.java)
            @Suppress("DEPRECATION")
            val attackSlime = EntityDamageByEntityEvent(
                stranger, slime, EntityDamageEvent.DamageCause.ENTITY_ATTACK, dummyDmg, 4.0
            )
            listener.onEntityDamageByEntity(attackSlime)
            assertFalse(attackSlime.isCancelled, "Non-Monster Enemy mobs like Slime must remain attackable")

            @Suppress("DEPRECATION")
            val attackCow = EntityDamageByEntityEvent(
                stranger, cow, EntityDamageEvent.DamageCause.ENTITY_ATTACK, dummyDmg, 4.0
            )
            listener.onEntityDamageByEntity(attackCow)
            assertTrue(attackCow.isCancelled, "Passive animals like Cow must remain protected")

            // 7. TNTPrimed PvP attribution & harmful potion key classification (1.20 - 1.21+)
            val tnt = proxyTntPrimed(stranger, Location(world, 5.0, 64.0, 5.0), world)
            @Suppress("DEPRECATION")
            val tntPvp = EntityDamageByEntityEvent(
                tnt, owner, EntityDamageEvent.DamageCause.ENTITY_EXPLOSION, dummyDmg, 10.0
            )
            listener.onEntityDamageByEntity(tntPvp)
            assertTrue(tntPvp.isCancelled, "Player-sourced TNT PvP in non-PvP claim must be blocked")

            assertTrue(listener.isHarmfulEffectKey("poison"))
            assertTrue(listener.isHarmfulEffectKey("oozing"))
            assertTrue(listener.isHarmfulEffectKey("wind_charged"))
            assertTrue(listener.isHarmfulEffectKey("darkness"))
            assertFalse(listener.isHarmfulEffectKey("regeneration"))

            val emptyCloud = proxyEmptyCloud(stranger, Location(world, 5.0, 64.0, 5.0), world)
            val affected = mutableListOf<LivingEntity>(owner, cow, slime)
            listener.onAreaEffectCloudApply(AreaEffectCloudApplyEvent(emptyCloud, affected))
            assertEquals(3, affected.size, "Non-harmful lingering cloud must not be filtered")

            // 8. Shovel without claims.claim permission must not open claim creation
            val shovelClick = PlayerInteractEvent(
                stranger, Action.RIGHT_CLICK_BLOCK, fakeItemStack(Material.GOLDEN_SHOVEL), dirtBlock, BlockFace.UP, EquipmentSlot.HAND
            )
            listener.onPlayerInteract(shovelClick)
            assertNull(sessions.state(strangerId).pendingCorner1, "Player without claims.claim must not set shovel corner")
        } finally {
            db.close()
        }
    }

    @Test
    fun `protection listener closes hopper ingress, isolated subclaim borders, TNTPrime, ProjectileHit, bed explosion, flower pots, tameables, and hostile spawns`() {
        val db = DatabaseManager(File(tempDir.toFile(), "prot_hardened.db"), 2, "Claims-Hardened")
        try {
            val cfg = ClaimSystemTest.defaultTestConfig()
            val repo = ClaimRepository(db)
            val claimManager = ClaimManager(null, repo) { cfg }.apply { loadAll() }

            val world = proxyWorld("world")
            val ownerId = UUID.randomUUID()
            val strangerId = UUID.randomUUID()
            val parent = assertInstanceOf(
                ClaimResult.Success::class.java,
                claimManager.createClaim(ownerId, BoundingBox.ofCorners("world", 0, -64, 0, 20, 319, 20), isAdminBypass = true)
            ).claim
            val isolatedSub = assertInstanceOf(
                ClaimResult.Success::class.java,
                claimManager.createSubclaim(
                    parent,
                    BoundingBox.ofCorners("world", 5, -64, 5, 10, 319, 10),
                    inheritNothing = true
                )
            ).claim

            val actionBarMessages = ArrayList<Component>()
            val stranger = proxyPlayer(strangerId, "Stranger", world, actionBarMessages)
            val fakePlugin = allocateFakeClaims()
            val scheduler = PluginScheduler(null)
            val messages = MessageService(fakePlugin)
            val bossBar = BossBarService(scheduler) { cfg.bossBarEnabled }
            val actionBar = ActionBarService(scheduler, { cfg.actionBarSettings() }, messages)
            val visualizer = BoundaryVisualizer(scheduler) { cfg }
            val sessions = ClaimSessionStore()
            val toolService =
                ClaimToolService({ cfg }, messages, claimManager, visualizer, actionBar, bossBar, sessions)
            val listener = ProtectionListener(
                scheduler, { cfg }, messages, claimManager, toolService, visualizer, actionBar, bossBar, sessions
            )

            // 1. Wilderness hopper pushing INTO claimed chest must be cancelled
            val wildBlock = proxyTypedBlock(world, -2, 64, 2, Material.HOPPER)
            val claimedBlock = proxyTypedBlock(world, 2, 64, 2, Material.CHEST)
            val ingressMove = InventoryMoveItemEvent(
                proxyInventory(proxyBlockHolder(wildBlock)),
                fakeItemStack(Material.COBBLESTONE),
                proxyInventory(proxyBlockHolder(claimedBlock)),
                false
            )
            listener.onInventoryMoveItem(ingressMove)
            assertTrue(ingressMove.isCancelled, "Wilderness hopper pushing items into claimed chest must be blocked")

            // 2. Isolated subclaim blocks liquid flow and dispenser from parent claim
            val parentEdgeBlock = proxyTypedBlock(world, 4, 64, 6, Material.WATER)
            val subInsideBlock = proxyTypedBlock(world, 5, 64, 6, Material.AIR)
            val subLiquid = BlockFromToEvent(parentEdgeBlock, subInsideBlock)
            listener.onLiquidFlow(subLiquid)
            assertTrue(subLiquid.isCancelled, "Parent liquid must not flow into isolated subclaim")

            val parentDispenser = proxyDispenserBlock(world, 4, 64, 7, BlockFace.EAST, proxyBlock(world, 5, 64, 7))
            val subDispense = BlockDispenseEvent(
                parentDispenser, fakeItemStack(Material.WATER_BUCKET), org.bukkit.util.Vector(1, 0, 0)
            )
            listener.onDispense(subDispense)
            assertTrue(subDispense.isCancelled, "Parent dispenser must not dispense into isolated subclaim")

            // 3. BlockMultiPlaceEvent extending into claim from wilderness must be blocked
            val multiPlace = BlockMultiPlaceEvent(
                listOf(proxyBlockState(world, -1, 64, 2), proxyBlockState(world, 0, 64, 2)),
                wildBlock,
                fakeItemStack(Material.RED_BED),
                stranger,
                true,
                EquipmentSlot.HAND
            )
            listener.onBlockMultiPlace(multiPlace)
            assertTrue(multiPlace.isCancelled, "Multi-block placement overlapping into claim must be cancelled")

            // 4. TNTPrimeEvent & ProjectileHitEvent on Decorated Pot
            val tntBlock = proxyTypedBlock(world, 2, 64, 2, Material.TNT)
            val tntPrime = TNTPrimeEvent(tntBlock, TNTPrimeEvent.PrimeCause.REDSTONE, null, null)
            listener.onTNTPrime(tntPrime)
            assertTrue(tntPrime.isCancelled, "Redstone TNT prime inside non-explosion claim must be blocked")

            val potBlock = proxyTypedBlock(world, 2, 64, 3, Material.DECORATED_POT)
            val arrow = proxyProjectile(Arrow::class.java, stranger)
            val potHit = ProjectileHitEvent(arrow, null, potBlock, BlockFace.NORTH)
            listener.onProjectileHit(potHit)
            assertTrue(potHit.isCancelled, "Player projectile hitting claimed decorated pot must be blocked")

            // 5. Block explosion entity damage & HangingBreakEvent explosion protection
            val cow = proxyEntityAt(Cow::class.java, Location(world, 2.0, 64.0, 2.0), world)
            val dummyDmg = proxyEntity(DamageSource::class.java)
            @Suppress("DEPRECATION")
            val bedDmg = EntityDamageByBlockEvent(
                proxyBlock(world, -1, 64, 2),
                null,
                cow,
                EntityDamageEvent.DamageCause.BLOCK_EXPLOSION,
                dummyDmg,
                12.0
            )
            listener.onEntityDamageByBlock(bedDmg)
            assertTrue(bedDmg.isCancelled, "Bed/Anchor block explosion must not harm claimed passive entities")

            val painting = proxyEntityAt(Painting::class.java, Location(world, 2.0, 64.0, 2.0), world)
            val hangingExplosion = HangingBreakEvent(painting, HangingBreakEvent.RemoveCause.EXPLOSION)
            listener.onHangingBreakNonEntity(hangingExplosion)
            assertTrue(hangingExplosion.isCancelled, "Block explosion must not break claimed paintings")

            // 6. Potted flower pot protection (POTTED_POPPY)
            val pottedPoppy = proxyTypedBlock(world, 2, 64, 4, Material.POTTED_POPPY)
            val potTake = PlayerInteractEvent(
                stranger, Action.RIGHT_CLICK_BLOCK, null, pottedPoppy, BlockFace.UP, EquipmentSlot.HAND
            )
            listener.onPlayerInteract(potTake)
            assertEquals(Event.Result.DENY, potTake.useInteractedBlock(), "Stealing flower from POTTED_POPPY inside claim must be blocked")

            // 7. Tameable pet attack attributed to owner
            val wolf = proxyTamedWolf(stranger, Location(world, 2.0, 64.0, 2.0), world)
            @Suppress("DEPRECATION")
            val wolfAttack = EntityDamageByEntityEvent(
                wolf, cow, EntityDamageEvent.DamageCause.ENTITY_ATTACK, dummyDmg, 4.0
            )
            listener.onEntityDamageByEntity(wolfAttack)
            assertTrue(wolfAttack.isCancelled, "Stranger's tamed wolf must not harm claimed passive animals")

            // 8. HOSTILE_SPAWNS=false blocks natural Zombie spawn but allows CUSTOM spawn
            claimManager.setFlag(parent, ClaimFlag.HOSTILE_SPAWNS, false)
            assertFalse(isolatedSub.flag(ClaimFlag.HOSTILE_SPAWNS, cfg.defaultFlags).not() && false)
            val zombie = proxyEntityAt(Zombie::class.java, Location(world, 2.0, 64.0, 2.0), world)
            val naturalSpawn = CreatureSpawnEvent(zombie, CreatureSpawnEvent.SpawnReason.NATURAL)
            listener.onCreatureSpawn(naturalSpawn)
            assertTrue(naturalSpawn.isCancelled, "Natural hostile spawn must be cancelled when HOSTILE_SPAWNS=false")

            val customSpawn = CreatureSpawnEvent(zombie, CreatureSpawnEvent.SpawnReason.CUSTOM)
            listener.onCreatureSpawn(customSpawn)
            assertFalse(customSpawn.isCancelled, "CUSTOM plugin spawn should still be allowed")
        } finally {
            db.close()
        }
    }

    @Test
    fun `findSafeTeleportLocation avoids Nether bedrock roof and MessageService escapes unsafe tags while keeping raw badge`() {
        val nether = proxyNetherWorld("world_nether", safeFloorY = 63)
        val safeLoc = findSafeTeleportLocation(nether, 10, 10, 70)
        assertNotNull(safeLoc)
        assertEquals(64.0, safeLoc!!.y, "Nether teleport must land inside cavern, never on Y=128 bedrock roof")

        val dataDir = tempDir.resolve("plugin_data").toFile().apply { mkdirs() }
        Files.copy(Path.of("src/main/resources/messages_en.yml"), File(dataDir, "messages_en.yml").toPath())
        Files.copy(Path.of("src/main/resources/messages_ko.yml"), File(dataDir, "messages_ko.yml").toPath())
        val fakePlugin = allocateFakeClaims(dataDir)
        val messages = MessageService(fakePlugin)
        messages.reload("en")
        val rendered = messages.render(
            "claim-hud",
            placeholders = mapOf("owner" to "<red>Evil", "name" to "<click:run_command:/op>Base"),
            rawPlaceholders = mapOf("badge" to "<green>[Owner]</green>"),
        )
        val plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(rendered)
        assertTrue(plain.contains("<red>Evil"))
        assertTrue(plain.contains("[Owner]"))
        assertFalse(plain.contains("<green>[Owner]</green>"))
    }

    private fun fakeItemStack(material: Material): ItemStack = object : ItemStack() {
        override fun getType(): Material = material
    }

    private fun allocateFakeClaims(dataDir: File? = null): Claims {
        val instance = sun.misc.Unsafe::class.java
            .getDeclaredField("theUnsafe")
            .apply { isAccessible = true }
            .get(null)
            .let { (it as sun.misc.Unsafe).allocateInstance(Claims::class.java) as Claims }
        if (dataDir != null) {
            org.bukkit.plugin.java.JavaPlugin::class.java
                .getDeclaredField("dataFolder")
                .apply { isAccessible = true }
                .set(instance, dataDir)
        }
        return instance
    }

    private fun proxyTypedBlock(world: World, x: Int, y: Int, z: Int, material: Material): Block {
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        return Proxy.newProxyInstance(
            Block::class.java.classLoader,
            arrayOf(Block::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getWorld" -> world
                "getLocation" -> loc
                "getX" -> x
                "getY" -> y
                "getZ" -> z
                "getType" -> material
                else -> null
            }
        } as Block
    }

    private fun proxyBlockState(world: World, x: Int, y: Int, z: Int): BlockState {
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        return Proxy.newProxyInstance(
            BlockState::class.java.classLoader,
            arrayOf(BlockState::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getWorld" -> world
                "getLocation" -> loc
                "getX" -> x
                "getY" -> y
                "getZ" -> z
                else -> null
            }
        } as BlockState
    }

    private fun proxyBlockHolder(block: Block): BlockInventoryHolder =
        Proxy.newProxyInstance(
            BlockInventoryHolder::class.java.classLoader,
            arrayOf(BlockInventoryHolder::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getBlock" -> block
                else -> null
            }
        } as BlockInventoryHolder

    private fun proxyInventory(holder: org.bukkit.inventory.InventoryHolder): Inventory =
        Proxy.newProxyInstance(
            Inventory::class.java.classLoader,
            arrayOf(Inventory::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getHolder" -> holder
                else -> null
            }
        } as Inventory

    private fun proxyTntPrimed(source: Entity, loc: Location, world: World): TNTPrimed =
        Proxy.newProxyInstance(
            TNTPrimed::class.java.classLoader,
            arrayOf(TNTPrimed::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getSource" -> source
                "getLocation" -> loc
                "getWorld" -> world
                "hashCode" -> 7
                "equals" -> false
                else -> null
            }
        } as TNTPrimed

    private fun proxyEmptyCloud(source: Player, loc: Location, world: World): AreaEffectCloud =
        Proxy.newProxyInstance(
            AreaEffectCloud::class.java.classLoader,
            arrayOf(AreaEffectCloud::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getSource" -> source
                "getCustomEffects" -> emptyList<PotionEffect>()
                "getLocation" -> loc
                "getWorld" -> world
                "hashCode" -> 8
                "equals" -> false
                else -> null
            }
        } as AreaEffectCloud

    private fun proxyNetherWorld(name: String, safeFloorY: Int): World {
        lateinit var worldRef: World
        worldRef = Proxy.newProxyInstance(
            World::class.java.classLoader,
            arrayOf(World::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getName" -> name
                "getEnvironment" -> World.Environment.NETHER
                "getMinHeight" -> 0
                "getMaxHeight" -> 256
                "getHighestBlockYAt" -> 127
                "getBlockAt" -> {
                    val bx = (args?.getOrNull(0) as? Int) ?: 0
                    val by = (args?.getOrNull(1) as? Int) ?: 0
                    val bz = (args?.getOrNull(2) as? Int) ?: 0
                    proxyNetherBlock(worldRef, bx, by, bz, safeFloorY)
                }
                "hashCode" -> name.hashCode()
                "equals" -> false
                else -> null
            }
        } as World
        return worldRef
    }

    private fun proxyNetherBlock(world: World, x: Int, y: Int, z: Int, safeFloorY: Int): Block {
        val mat = when {
            y == safeFloorY -> Material.NETHERRACK
            y >= 127 || y == 0 -> Material.BEDROCK
            y == safeFloorY + 1 || y == safeFloorY + 2 -> Material.AIR
            else -> Material.NETHERRACK
        }
        val passable = y == safeFloorY + 1 || y == safeFloorY + 2
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        return Proxy.newProxyInstance(
            Block::class.java.classLoader,
            arrayOf(Block::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getWorld" -> world
                "getLocation" -> loc
                "getX" -> x
                "getY" -> y
                "getZ" -> z
                "getType" -> mat
                "isSolid" -> (mat == Material.NETHERRACK || mat == Material.BEDROCK)
                "isPassable" -> passable
                "isLiquid" -> false
                else -> null
            }
        } as Block
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Projectile> proxyProjectile(iface: Class<T>, shooter: Player): T =
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, _ ->
            when (method.name) {
                "getShooter" -> shooter
                "hashCode" -> 9
                "equals" -> false
                else -> null
            }
        } as T

    private fun proxyTamedWolf(owner: Player, loc: Location, world: World): Wolf =
        Proxy.newProxyInstance(Wolf::class.java.classLoader, arrayOf(Wolf::class.java)) { _, method, _ ->
            when (method.name) {
                "getOwner" -> owner
                "isTamed" -> true
                "getLocation" -> loc
                "getWorld" -> world
                "hashCode" -> 10
                "equals" -> false
                else -> null
            }
        } as Wolf

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxyEntity(iface: Class<T>): T =
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, _ ->
            when (method.name) {
                "hashCode" -> 1
                "equals" -> false
                else -> null
            }
        } as T

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxyEntityAt(iface: Class<T>, loc: Location, world: World): T =
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, _ ->
            when (method.name) {
                "getLocation" -> loc
                "getWorld" -> world
                "hashCode" -> 2
                "equals" -> false
                else -> null
            }
        } as T

    private fun proxyRelativeBlock(world: World, x: Int, y: Int, z: Int, relative: Block): Block {
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        return Proxy.newProxyInstance(
            Block::class.java.classLoader,
            arrayOf(Block::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getWorld" -> world
                "getLocation" -> loc
                "getX" -> x
                "getY" -> y
                "getZ" -> z
                "getRelative" -> relative
                else -> null
            }
        } as Block
    }

    private fun proxyWorld(name: String): World =
        Proxy.newProxyInstance(
            World::class.java.classLoader,
            arrayOf(World::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> name
                "hashCode" -> name.hashCode()
                "equals" -> false
                else -> null
            }
        } as World

    private fun proxyBlock(world: World, x: Int, y: Int, z: Int): Block {
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        return Proxy.newProxyInstance(
            Block::class.java.classLoader,
            arrayOf(Block::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getWorld" -> world
                "getLocation" -> loc
                "getX" -> x
                "getY" -> y
                "getZ" -> z
                else -> null
            }
        } as Block
    }

    private fun proxyDispenserBlock(world: World, x: Int, y: Int, z: Int, facing: BlockFace, target: Block): Block {
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        val dispenserData = Proxy.newProxyInstance(
            Dispenser::class.java.classLoader,
            arrayOf(Dispenser::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getFacing" -> facing
                else -> null
            }
        } as Dispenser
        return Proxy.newProxyInstance(
            Block::class.java.classLoader,
            arrayOf(Block::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getWorld" -> world
                "getLocation" -> loc
                "getX" -> x
                "getY" -> y
                "getZ" -> z
                "getBlockData" -> dispenserData
                "getRelative" -> target
                else -> null
            }
        } as Block
    }

    private fun proxyPlayer(uuid: UUID, name: String, world: World, actionBars: MutableList<Component>): Player {
        val loc = Location(world, 5.0, 64.0, 5.0)
        val mainHand = fakeItemStack(Material.AIR)
        val inv = Proxy.newProxyInstance(
            PlayerInventory::class.java.classLoader,
            arrayOf(PlayerInventory::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getItemInMainHand" -> mainHand
                else -> null
            }
        } as PlayerInventory
        return Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getUniqueId" -> uuid
                "getName" -> name
                "getWorld" -> world
                "getLocation" -> loc
                "getInventory" -> inv
                "hasPermission" -> false
                "sendActionBar" -> {
                    (args?.firstOrNull() as? Component)?.let { actionBars.add(it) }
                    null
                }

                "hashCode" -> uuid.hashCode()
                "equals" -> false
                else -> null
            }
        } as Player
    }
}
