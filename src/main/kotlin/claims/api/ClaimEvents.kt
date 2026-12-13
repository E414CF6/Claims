package claims.api

import claims.modules.claim.BoundingBox
import claims.modules.claim.Claim
import claims.modules.claim.ClaimFlag
import claims.modules.claim.ClaimPermission
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import java.util.UUID

/** Base class for all Bukkit events emitted by Claims, supporting Paper and Folia async/region contexts. */
abstract class BaseClaimEvent : Event(
    runCatching { !Bukkit.isPrimaryThread() }.getOrDefault(false)
)

/** Fired before a new top-level claim or subclaim is persisted. Cancelling prevents creation. */
class ClaimCreateEvent(
    val ownerId: UUID?,
    val bounds: BoundingBox,
    val parent: Claim? = null,
) : BaseClaimEvent(), Cancellable {
    private var cancelled = false
    override fun isCancelled(): Boolean = cancelled
    override fun setCancelled(cancel: Boolean) { cancelled = cancel }
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}

/** Fired after a claim or subclaim has been created and indexed. */
class ClaimCreatedEvent(val claim: Claim) : BaseClaimEvent() {
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}

/** Fired before an existing claim or subclaim is resized. Cancelling preserves original bounds. */
class ClaimResizeEvent(
    val claim: Claim,
    val oldBounds: BoundingBox,
    val newBounds: BoundingBox,
) : BaseClaimEvent(), Cancellable {
    private var cancelled = false
    override fun isCancelled(): Boolean = cancelled
    override fun setCancelled(cancel: Boolean) { cancelled = cancel }
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}

/** Fired before a claim or subclaim is deleted. Cancelling keeps the claim intact. */
class ClaimDeleteEvent(val claim: Claim) : BaseClaimEvent(), Cancellable {
    private var cancelled = false
    override fun isCancelled(): Boolean = cancelled
    override fun setCancelled(cancel: Boolean) { cancelled = cancel }
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}

/** Fired before a trust entry is added, updated, or removed (`newPermission == null` means removal). */
class ClaimTrustChangeEvent(
    val claim: Claim,
    val targetKey: String,
    val oldPermission: ClaimPermission?,
    val newPermission: ClaimPermission?,
) : BaseClaimEvent(), Cancellable {
    private var cancelled = false
    override fun isCancelled(): Boolean = cancelled
    override fun setCancelled(cancel: Boolean) { cancelled = cancel }
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}

/** Fired before a per-claim [ClaimFlag] value is changed. */
class ClaimFlagChangeEvent(
    val claim: Claim,
    val flag: ClaimFlag,
    val newValue: Boolean,
) : BaseClaimEvent(), Cancellable {
    private var cancelled = false
    override fun isCancelled(): Boolean = cancelled
    override fun setCancelled(cancel: Boolean) { cancelled = cancel }
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}

/** Fired before a claim's ownership is transferred. */
class ClaimTransferEvent(
    val claim: Claim,
    val oldOwnerId: UUID?,
    val newOwnerId: UUID?,
) : BaseClaimEvent(), Cancellable {
    private var cancelled = false
    override fun isCancelled(): Boolean = cancelled
    override fun setCancelled(cancel: Boolean) { cancelled = cancel }
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}

/** Fired when a player enters a claim (or transitions from [fromClaim] to [claim]). */
class ClaimEnterEvent(
    val player: Player,
    val claim: Claim,
    val fromClaim: Claim?,
) : BaseClaimEvent() {
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}

/** Fired when a player exits [claim] (to wilderness or [toClaim]). */
class ClaimExitEvent(
    val player: Player,
    val claim: Claim,
    val toClaim: Claim?,
) : BaseClaimEvent() {
    override fun getHandlers(): HandlerList = handlerList

    companion object {
        @JvmStatic val handlerList = HandlerList()
    }
}
