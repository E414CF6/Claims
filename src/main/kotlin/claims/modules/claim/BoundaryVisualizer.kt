package claims.modules.claim

import claims.core.config.ClaimsConfig
import claims.core.scheduler.PluginScheduler
import claims.core.scheduler.TaskHandle
import org.bukkit.*
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Renders temporary client-side perimeter marker blocks (`sendBlockChange`) and corner
 * particles for claims without modifying real world blocks.
 */
class BoundaryVisualizer(
    private val scheduler: PluginScheduler,
    private val configProvider: () -> ClaimsConfig
) {
    private data class MarkerBlock(
        val location: Location,
        val originalData: BlockData?,
    )

    private data class ActiveVisualization(
        val markers: List<MarkerBlock>,
        val task: TaskHandle?,
    )

    private val active = ConcurrentHashMap<UUID, ActiveVisualization>()

    fun showClaim(player: Player, claim: Claim, accentMaterial: Material = Material.GOLD_BLOCK) {
        val is3D = claim.isSubclaim &&
            claim.parent?.let { p -> claim.bounds.minY > p.bounds.minY || claim.bounds.maxY < p.bounds.maxY } == true
        showBounds(
            player = player,
            bounds = claim.bounds,
            cornerMaterial = accentMaterial,
            edgeMaterial = if (claim.isSubclaim) Material.IRON_BLOCK else Material.GLOWSTONE,
            is3DSubclaim = is3D,
        )
    }

    fun showBounds(
        player: Player,
        bounds: BoundingBox,
        cornerMaterial: Material = Material.GOLD_BLOCK,
        edgeMaterial: Material = Material.GLOWSTONE,
        is3DSubclaim: Boolean = false,
    ) {
        clear(player)
        val world = runCatching { Bukkit.getWorld(bounds.worldName) }.getOrNull() ?: return
        val refY = if (is3DSubclaim) {
            player.location.blockY.coerceIn(bounds.minY, bounds.maxY)
        } else {
            player.location.blockY
        }
        val points = collectPerimeterPoints(world, bounds, refY, preferRefY = is3DSubclaim)
        if (points.isEmpty()) return

        val markers = ArrayList<MarkerBlock>(points.size)
        for ((loc, isCorner) in points) {
            val mat = if (isCorner) cornerMaterial else edgeMaterial
            val original = runCatching {
                if (world.isChunkLoaded(loc.blockX shr 4, loc.blockZ shr 4)) loc.block.blockData else null
            }.getOrNull()
            runCatching {
                player.sendBlockChange(loc, mat.createBlockData())
                markers.add(MarkerBlock(loc, original))
            }
        }

        val yLevels = if (is3DSubclaim) {
            listOf(bounds.minY + 0.5, bounds.maxY + 0.5).distinct()
        } else {
            listOf(player.location.y + 1.0)
        }
        for (py in yLevels) {
            val corners = listOf(
                Location(world, bounds.minX + 0.5, py, bounds.minZ + 0.5),
                Location(world, bounds.maxX + 0.5, py, bounds.minZ + 0.5),
                Location(world, bounds.minX + 0.5, py, bounds.maxZ + 0.5),
                Location(world, bounds.maxX + 0.5, py, bounds.maxZ + 0.5)
            )
            for (c in corners) {
                runCatching { player.spawnParticle(Particle.END_ROD, c, 8, 0.1, 1.0, 0.1, 0.01) }
            }
        }

        val durationTicks = configProvider().visualizationDurationSeconds * 20L
        val task = scheduler.runForEntityDelayed(player, durationTicks) {
            clear(player)
        }
        active[player.uniqueId] = ActiveVisualization(markers, task)
    }

    /**
     * Renders lightweight client-side preview particles along the pending selection perimeter
     * between [corner1] and [current] without modifying block packets.
     */
    fun renderSelectionPreview(player: Player, corner1: Location, current: Location) {
        val world = current.world ?: return
        if (corner1.world?.name != world.name) return
        val minX = minOf(corner1.blockX, current.blockX)
        val maxX = maxOf(corner1.blockX, current.blockX)
        val minZ = minOf(corner1.blockZ, current.blockZ)
        val maxZ = maxOf(corner1.blockZ, current.blockZ)
        val width = (maxX - minX) + 1
        val length = (maxZ - minZ) + 1
        if (width > 512 || length > 512) return

        val py = current.y + 0.35
        val step = maxOf(2, maxOf(width, length) / 10)
        var x = minX
        while (x <= maxX) {
            runCatching {
                player.spawnParticle(Particle.END_ROD, x + 0.5, py, minZ + 0.5, 1, 0.0, 0.0, 0.0, 0.0)
                if (maxZ != minZ) {
                    player.spawnParticle(Particle.END_ROD, x + 0.5, py, maxZ + 0.5, 1, 0.0, 0.0, 0.0, 0.0)
                }
            }
            x += step
        }
        var z = minZ + step
        while (z < maxZ) {
            runCatching {
                player.spawnParticle(Particle.END_ROD, minX + 0.5, py, z + 0.5, 1, 0.0, 0.0, 0.0, 0.0)
                if (maxX != minX) {
                    player.spawnParticle(Particle.END_ROD, maxX + 0.5, py, z + 0.5, 1, 0.0, 0.0, 0.0, 0.0)
                }
            }
            z += step
        }
    }

    fun clear(player: Player) {
        val prev = active.remove(player.uniqueId) ?: return
        prev.task?.cancel()
        if (!player.isOnline) return
        for (marker in prev.markers) {
            val loc = marker.location
            val original = marker.originalData
            if (original != null) {
                runCatching { player.sendBlockChange(loc, original) }
            } else if (loc.world != null) {
                scheduler.runAtLocation(loc) {
                    if (player.isOnline && loc.world.isChunkLoaded(loc.blockX shr 4, loc.blockZ shr 4)) {
                        runCatching { player.sendBlockChange(loc, loc.block.blockData) }
                    }
                }
            }
        }
    }

    fun clearAll() {
        for (uuid in active.keys.toList()) {
            runCatching { Bukkit.getPlayer(uuid) }.getOrNull()?.let { clear(it) }
                ?: active.remove(uuid)?.task?.cancel()
        }
    }

    private fun collectPerimeterPoints(
        world: World,
        bounds: BoundingBox,
        refY: Int,
        preferRefY: Boolean = false,
    ): List<Pair<Location, Boolean>> {
        val points = ArrayList<Pair<Location, Boolean>>()
        val step = maxOf(1, maxOf(bounds.width, bounds.length) / 24)

        fun surfaceAt(x: Int, z: Int): Location {
            if (preferRefY) {
                return Location(world, x.toDouble(), refY.coerceIn(world.minHeight, world.maxHeight - 1).toDouble(), z.toDouble())
            }
            // Guarded with isChunkLoaded and runCatching so Paper avoids sync chunk loads and Folia cross-region lookups fall back to refY.
            val y = runCatching {
                if (world.isChunkLoaded(x shr 4, z shr 4)) {
                    world.getHighestBlockYAt(x, z).coerceIn(world.minHeight, world.maxHeight - 1)
                } else {
                    refY.coerceIn(world.minHeight, world.maxHeight - 1)
                }
            }.getOrElse {
                refY.coerceIn(world.minHeight, world.maxHeight - 1)
            }
            val chosenY = if (kotlin.math.abs(y - refY) > 16) refY.coerceIn(world.minHeight, world.maxHeight - 1) else y
            return Location(world, x.toDouble(), chosenY.toDouble(), z.toDouble())
        }

        val corners = setOf(
            bounds.minX to bounds.minZ,
            bounds.maxX to bounds.minZ,
            bounds.minX to bounds.maxZ,
            bounds.maxX to bounds.maxZ
        )

        var x = bounds.minX
        while (x <= bounds.maxX) {
            points.add(surfaceAt(x, bounds.minZ) to ((x to bounds.minZ) in corners))
            if (bounds.maxZ != bounds.minZ) {
                points.add(surfaceAt(x, bounds.maxZ) to ((x to bounds.maxZ) in corners))
            }
            x += step
        }
        var z = bounds.minZ + step
        while (z < bounds.maxZ) {
            points.add(surfaceAt(bounds.minX, z) to false)
            if (bounds.maxX != bounds.minX) {
                points.add(surfaceAt(bounds.maxX, z) to false)
            }
            z += step
        }
        for ((cx, cz) in corners) {
            points.add(surfaceAt(cx, cz) to true)
        }
        return points.distinctBy { "${it.first.blockX},${it.first.blockZ}" }
    }
}
