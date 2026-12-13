package claims

import claims.core.command.CommandRegistry
import claims.core.config.ClaimsConfig
import claims.core.locale.MessageService
import claims.core.scheduler.PluginScheduler
import claims.core.storage.DatabaseManager
import claims.core.ui.ActionBarService
import claims.core.ui.BossBarService
import claims.modules.claim.*
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.*
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class ClaimToolAndCommandTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `deleteClaim is idempotent, cascades subclaims in SQLite, and respects inheritNothing for flags`() {
        val db = DatabaseManager(File(tempDir.toFile(), "cascade_test.db"), poolSize = 4, poolName = "Claims-Cascade")
        try {
            val cfg = ClaimSystemTest.defaultTestConfig().copy(abandonRefundRatio = 0.5)
            val repo = ClaimRepository(db)
            val manager = ClaimManager(null, repo) { cfg }.apply { loadAll() }

            val owner = UUID.randomUUID()
            val stranger = UUID.randomUUID()
            val parent = assertInstanceOf(
                ClaimResult.Success::class.java,
                manager.createClaim(owner, BoundingBox.ofCorners("world", 0, -64, 0, 19, 319, 19))
            ).claim

            manager.setFlag(parent, ClaimFlag.PVP, true)
            manager.setFlag(parent, ClaimFlag.PUBLIC_ACCESS, true)
            assertTrue(manager.getTrustedClaims(stranger).isEmpty(), "Public-access claim must not appear in getTrustedClaims")

            val isolatedSub = assertInstanceOf(
                ClaimResult.Success::class.java,
                manager.createSubclaim(
                    parent,
                    BoundingBox.ofCorners("world", 2, 60, 2, 8, 70, 8),
                    inheritNothing = true
                )
            ).claim
            assertFalse(
                isolatedSub.flag(ClaimFlag.PVP, cfg.defaultFlags),
                "Isolated subclaim must not inherit parent PVP=true flag"
            )

            // Double deleteClaim must refund/penalize only once
            val firstRefund = manager.deleteClaim(parent)
            val secondRefund = manager.deleteClaim(parent)
            assertEquals(200, firstRefund)
            assertEquals(0, secondRefund)
            assertEquals(200, manager.getAvailableClaimBlocks(owner))

            // Verify SQLite ON DELETE CASCADE removed both parent and subclaim rows
            db.withConnection { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT COUNT(*) FROM cl_claims").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(0, rs.getInt(1))
                    }
                    st.executeQuery("SELECT COUNT(*) FROM cl_claim_flags").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(0, rs.getInt(1))
                    }
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `DatabaseManager handles concurrent multi-threaded SQLite writes without SQLITE_BUSY`() {
        val db = DatabaseManager(File(tempDir.toFile(), "concurrency.db"), poolSize = 4, poolName = "Claims-Concurrent")
        try {
            val cfg = ClaimSystemTest.defaultTestConfig()
            val repo = ClaimRepository(db)
            val manager = ClaimManager(null, repo) { cfg }.apply { loadAll() }

            val pool = Executors.newFixedThreadPool(8)
            try {
                val tasks = (0 until 16).map { idx ->
                    Callable {
                        val owner = UUID.randomUUID()
                        val minX = idx * 30
                        val res = manager.createClaim(
                            owner,
                            BoundingBox.ofCorners("world", minX, -64, 0, minX + 9, 319, 9)
                        )
                        val claim = assertInstanceOf(ClaimResult.Success::class.java, res).claim
                        manager.setTrust(claim, UUID.randomUUID().toString(), ClaimPermission.BUILD)
                        manager.setFlag(claim, ClaimFlag.PVP, true)
                        manager.addBonusBlocks(owner, 100)
                        manager.touchPlayerActivity(owner)
                        manager.flushDirtyPlayerData()
                        claim.id
                    }
                }
                val futures = pool.invokeAll(tasks)
                val ids = futures.map { it.get() }.toSet()
                assertEquals(16, ids.size)
                assertEquals(16, manager.getAllTopLevelClaims().size)
            } finally {
                pool.shutdownNow()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `ClaimToolService clears stale resize state across worlds and resizes corners properly`() {
        val db = DatabaseManager(File(tempDir.toFile(), "tool_test.db"), poolSize = 2, poolName = "Claims-Tool")
        try {
            val cfg = ClaimSystemTest.defaultTestConfig()
            val repo = ClaimRepository(db)
            val manager = ClaimManager(null, repo) { cfg }.apply { loadAll() }

            val fakePlugin = sun.misc.Unsafe::class.java
                .getDeclaredField("theUnsafe")
                .apply { isAccessible = true }
                .get(null)
                .let { (it as sun.misc.Unsafe).allocateInstance(Claims::class.java) as Claims }

            val scheduler = PluginScheduler(null)
            val messages = MessageService(fakePlugin)
            val bossBar = BossBarService(scheduler) { false }
            val actionBar = ActionBarService(scheduler, { cfg.actionBarSettings() }, messages)
            val visualizer = BoundaryVisualizer(scheduler) { cfg }
            val sessions = ClaimSessionStore()
            val toolService = ClaimToolService({ cfg }, messages, manager, visualizer, actionBar, bossBar, sessions)

            val worldA = proxyWorld("world")
            val worldB = proxyWorld("world_nether")
            val ownerId = UUID.randomUUID()
            val owner = proxyPlayer(ownerId, "Owner", worldA)

            val claim = assertInstanceOf(
                ClaimResult.Success::class.java,
                manager.createClaim(ownerId, BoundingBox.ofCorners("world", 0, -64, 0, 9, 319, 9))
            ).claim

            // Click corner (0, 0) in worldA to start resizing
            toolService.handleShovelRightClick(owner, Location(worldA, 0.0, 64.0, 0.0))
            assertEquals(claim.id, sessions.state(ownerId).resizingClaim?.id)

            // Teleport to worldB and click; stale resizingClaim from worldA must be cleared, not retained
            toolService.handleShovelRightClick(owner, Location(worldB, 100.0, 64.0, 100.0))
            assertNull(sessions.state(ownerId).resizingClaim)
            assertNotNull(sessions.state(ownerId).pendingCorner1)

            // Complete new claim in worldB
            toolService.handleShovelRightClick(owner, Location(worldB, 109.0, 64.0, 109.0))
            val worldBClaim = manager.getTopLevelClaimAt("world_nether", 105, 105)
            assertNotNull(worldBClaim)
            assertEquals(100, worldBClaim!!.bounds.area)

            // Resize original claim in worldA by clicking (9, 9) -> (14, 9)
            toolService.handleShovelRightClick(owner, Location(worldA, 9.0, 64.0, 9.0))
            toolService.handleShovelRightClick(owner, Location(worldA, 14.0, 64.0, 9.0))
            assertEquals(14, claim.bounds.maxX)
            assertEquals(150, claim.bounds.area)
        } finally {
            db.close()
        }
    }

    @Test
    fun `subclaim auto-full-height 2D vs 3D sneaking, switchMode reset, and stale resize corner guard`() {
        val db = DatabaseManager(File(tempDir.toFile(), "subclaim_tool_test.db"), poolSize = 2, poolName = "Claims-SubTool")
        try {
            val cfg = ClaimSystemTest.defaultTestConfig()
            val repo = ClaimRepository(db)
            val manager = ClaimManager(null, repo) { cfg }.apply { loadAll() }

            val fakePlugin = sun.misc.Unsafe::class.java
                .getDeclaredField("theUnsafe")
                .apply { isAccessible = true }
                .get(null)
                .let { (it as sun.misc.Unsafe).allocateInstance(Claims::class.java) as Claims }

            val scheduler = PluginScheduler(null)
            val messages = MessageService(fakePlugin)
            val bossBar = BossBarService(scheduler) { false }
            val actionBar = ActionBarService(scheduler, { cfg.actionBarSettings() }, messages)
            val visualizer = BoundaryVisualizer(scheduler) { cfg }
            val sessions = ClaimSessionStore()
            val toolService = ClaimToolService({ cfg }, messages, manager, visualizer, actionBar, bossBar, sessions)

            val world = proxyWorld("world")
            val ownerId = UUID.randomUUID()
            var sneaking = false
            val owner = proxyPlayer(ownerId, "Owner", world) { sneaking }

            val parent = assertInstanceOf(
                ClaimResult.Success::class.java,
                manager.createClaim(ownerId, BoundingBox.ofCorners("world", 0, -64, 0, 30, 319, 30), isAdminBypass = true)
            ).claim

            // 1. Same Y click without sneaking -> 2D full parent height (-64..319)
            toolService.switchMode(owner, ShovelMode.SUBDIVIDE)
            toolService.handleShovelRightClick(owner, Location(world, 2.0, 64.0, 2.0))
            toolService.handleShovelRightClick(owner, Location(world, 8.0, 64.0, 8.0))
            val sub2d = manager.getClaimAt(Location(world, 5.0, 120.0, 5.0))
            assertNotNull(sub2d)
            assertTrue(sub2d!!.isSubclaim)
            assertEquals(-64, sub2d.bounds.minY)
            assertEquals(319, sub2d.bounds.maxY)

            // 2. Same Y click WHILE sneaking -> 3D Y-bounded (64..64)
            sneaking = true
            toolService.handleShovelRightClick(owner, Location(world, 12.0, 64.0, 12.0))
            toolService.handleShovelRightClick(owner, Location(world, 18.0, 64.0, 18.0))
            val sub3dAt64 = manager.getClaimAt(Location(world, 15.0, 64.0, 15.0))
            val sub3dAt100 = manager.getClaimAt(Location(world, 15.0, 100.0, 15.0))
            assertNotNull(sub3dAt64)
            assertTrue(sub3dAt64!!.isSubclaim)
            assertEquals(64, sub3dAt64.bounds.minY)
            assertEquals(64, sub3dAt64.bounds.maxY)
            assertEquals(parent.id, sub3dAt100!!.id, "Above 3D subclaim Y range should fall back to parent")

            // 3. switchMode clears pending corner1
            sneaking = false
            toolService.switchMode(owner, ShovelMode.BASIC)
            toolService.handleShovelRightClick(owner, Location(world, 100.0, 64.0, 100.0))
            assertNotNull(sessions.state(ownerId).pendingCorner1)
            toolService.switchMode(owner, ShovelMode.SUBDIVIDE)
            assertNull(sessions.state(ownerId).pendingCorner1)

            // 4. Stale resize corner guard when bounds changed externally
            toolService.switchMode(owner, ShovelMode.BASIC)
            toolService.handleShovelRightClick(owner, Location(world, 30.0, 64.0, 30.0))
            assertEquals(parent.id, sessions.state(ownerId).resizingClaim?.id)
            manager.extendClaimInDirection(parent, org.bukkit.block.BlockFace.EAST, 5, isAdminBypass = true)
            // Corner (30, 30) is no longer a corner (maxX is now 35); finishResize must reject cleanly
            toolService.handleShovelRightClick(owner, Location(world, 40.0, 64.0, 30.0))
            assertEquals(35, parent.bounds.maxX)
        } finally {
            db.close()
        }
    }

    @Test
    fun `CommandRegistry supports nonStandaloneAliases and ClaimsConfig defaults allowClaimTeleport to false`() {
        val registry = CommandRegistry()
        registry.registerSubcommand(
            name = "extend",
            description = "Extend claim",
            permission = "claims.claim",
            aliases = listOf("extendclaim", "expand"),
            nonStandaloneAliases = listOf("extend", "expand")
        ) { _, _ -> true }

        val sub = registry.getSubcommand("extend")!!
        assertTrue(sub.standaloneByDefault)
        assertTrue("extend" in sub.nonStandaloneAliases)
        assertTrue("expand" in sub.nonStandaloneAliases)
        assertFalse("extendclaim" in sub.nonStandaloneAliases)
        assertFalse(ClaimsConfig().allowClaimTeleport)
    }

    private fun proxyWorld(name: String): World =
        Proxy.newProxyInstance(
            World::class.java.classLoader,
            arrayOf(World::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> name
                "getMinHeight" -> -64
                "getMaxHeight" -> 320
                "isChunkLoaded" -> false
                "hashCode" -> name.hashCode()
                "equals" -> false
                else -> null
            }
        } as World

    private fun proxyPlayer(
        uuid: UUID,
        name: String,
        world: World,
        sneakingProvider: () -> Boolean = { false },
    ): Player {
        val loc = Location(world, 0.0, 64.0, 0.0)
        return Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getUniqueId" -> uuid
                "getName" -> name
                "getWorld" -> world
                "getLocation" -> loc
                "isSneaking" -> sneakingProvider()
                "hasPermission" -> false
                "isOnline" -> true
                "hashCode" -> uuid.hashCode()
                "equals" -> false
                else -> null
            }
        } as Player
    }
}
