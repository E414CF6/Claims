package claims.api

import claims.modules.claim.BoundingBox
import claims.modules.claim.Claim
import claims.modules.claim.ClaimManager
import claims.modules.claim.ClaimPermission
import claims.modules.claim.ClaimResult
import org.bukkit.Location
import java.util.UUID

/**
 * Public API facade exposed via Bukkit's `ServicesManager` for third-party plugins
 * (e.g., companion plugins, economy/map hooks, or server extensions).
 */
interface ClaimsAPI {
    fun getClaimAt(location: Location): Claim?
    fun getTopLevelClaimAt(worldName: String, x: Int, z: Int): Claim?
    fun getClaimById(id: Long): Claim?
    fun getAllTopLevelClaims(): List<Claim>
    fun getPlayerClaims(playerId: UUID): List<Claim>
    fun getTrustedClaims(playerId: UUID): List<Claim>
    fun hasPermission(playerId: UUID, location: Location, required: ClaimPermission): Boolean
    fun getAvailableClaimBlocks(playerId: UUID): Int
    fun getUsedClaimBlocks(playerId: UUID): Int
    fun createClaim(ownerId: UUID?, bounds: BoundingBox, adminBypass: Boolean = false, name: String? = null): ClaimResult
    fun deleteClaim(claim: Claim): Int
}

internal class ClaimsApiImpl(private val claimManager: ClaimManager) : ClaimsAPI {
    override fun getClaimAt(location: Location): Claim? = claimManager.getClaimAt(location)

    override fun getTopLevelClaimAt(worldName: String, x: Int, z: Int): Claim? =
        claimManager.getTopLevelClaimAt(worldName, x, z)

    override fun getClaimById(id: Long): Claim? = claimManager.getClaimById(id)

    override fun getAllTopLevelClaims(): List<Claim> = claimManager.getAllTopLevelClaims()

    override fun getPlayerClaims(playerId: UUID): List<Claim> = claimManager.getPlayerClaims(playerId)

    override fun getTrustedClaims(playerId: UUID): List<Claim> = claimManager.getTrustedClaims(playerId)

    override fun hasPermission(playerId: UUID, location: Location, required: ClaimPermission): Boolean {
        val claim = claimManager.getClaimAt(location) ?: return true
        return claim.hasPermission(playerId, required, adminBypass = false)
    }

    override fun getAvailableClaimBlocks(playerId: UUID): Int = claimManager.getAvailableClaimBlocks(playerId)

    override fun getUsedClaimBlocks(playerId: UUID): Int = claimManager.getUsedClaimBlocks(playerId)

    override fun createClaim(
        ownerId: UUID?,
        bounds: BoundingBox,
        adminBypass: Boolean,
        name: String?,
    ): ClaimResult = claimManager.createClaim(ownerId, bounds, isAdminBypass = adminBypass, name = name)

    override fun deleteClaim(claim: Claim): Int = claimManager.deleteClaim(claim)
}
