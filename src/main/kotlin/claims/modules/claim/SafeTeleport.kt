package claims.modules.claim

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World

/**
 * Finds a safe standing location at block column `(x, z)` in [world], avoiding the Nether
 * bedrock roof (`Y >= 127`), lava/fire, and void columns.
 */
fun findSafeTeleportLocation(world: World, x: Int, z: Int, preferredY: Int): Location? {
    val minY = world.minHeight
    val maxY = world.maxHeight - 2
    if (minY > maxY) return null

    if (world.environment == World.Environment.NETHER) {
        val ceilingCap = minOf(122, maxY)
        val clampedPref = preferredY.coerceIn(minY + 1, ceilingCap)
        // Search outward from preferredY first, then full scan below Nether roof.
        for (delta in 0..32) {
            val up = clampedPref + delta
            if (up <= ceilingCap && isSafeStandingY(world, x, up, z)) {
                return Location(world, x + 0.5, up.toDouble(), z + 0.5)
            }
            if (delta > 0) {
                val down = clampedPref - delta
                if (down > minY && isSafeStandingY(world, x, down, z)) {
                    return Location(world, x + 0.5, down.toDouble(), z + 0.5)
                }
            }
        }
        for (y in ceilingCap downTo (minY + 1)) {
            if (isSafeStandingY(world, x, y, z)) {
                return Location(world, x + 0.5, y.toDouble(), z + 0.5)
            }
        }
        return null
    }

    val highest = world.getHighestBlockYAt(x, z)
    if (highest <= minY) return null
    val standY = (highest + 1).coerceIn(minY + 1, maxY)
    val ground = world.getBlockAt(x, standY - 1, z)
    if (ground.isLiquid || ground.type == Material.MAGMA_BLOCK || ground.type == Material.CAMPFIRE || ground.type == Material.SOUL_CAMPFIRE) {
        return null
    }
    return Location(world, x + 0.5, standY.toDouble(), z + 0.5)
}

private fun isSafeStandingY(world: World, x: Int, y: Int, z: Int): Boolean {
    val ground = world.getBlockAt(x, y - 1, z)
    if (!ground.isSolid || ground.isLiquid) return false
    if (ground.type == Material.MAGMA_BLOCK || ground.type == Material.CAMPFIRE || ground.type == Material.SOUL_CAMPFIRE) {
        return false
    }
    val feet = world.getBlockAt(x, y, z)
    val head = world.getBlockAt(x, y + 1, z)
    return feet.isPassable && !feet.isLiquid && feet.type != Material.FIRE && feet.type != Material.SOUL_FIRE &&
        head.isPassable && !head.isLiquid && head.type != Material.FIRE && head.type != Material.SOUL_FIRE
}
