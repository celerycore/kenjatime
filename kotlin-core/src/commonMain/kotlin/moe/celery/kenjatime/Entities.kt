package moe.celery.kenjatime

/** Immutable requests dispatched in deterministic actor order after the controller phase. */
sealed class EntityRequest {
    data class Helper(
        val owner: FightingCharacter, val helperId: Int, val state: Int,
        val offsetX: Int, val offsetY: Int, val face: Int, val keyControl: Boolean,
        val bindTime: Int,val ownPalette: Boolean=false,
        val pauseMoves: CorePauseMoves = CorePauseMoves(),
        val controllerState: Int = owner.stateNo
    ) : EntityRequest()
    data class Projectile(
        val owner: FightingCharacter, val projectileId: Int, val animation: Int,
        val offsetX: Int, val offsetY: Int, val vx: Int, val vy: Int,
        val lifeTime: Int, val hit: HitDefinition,
        val facingRight: Boolean = owner.facingRight,
        val accelerationX: Int = 0,val accelerationY: Int = 0,
        val multiplierX: Double = 1.0,val multiplierY: Double = 1.0,
        val stageBound: Int = 40*Fixed.ONE,
        val heightTop: Int = -240*Fixed.ONE,val heightBottom: Int = Fixed.ONE,
        val removeOnHit: Boolean = true,val hits: Int = 1,val missTime: Int = 0,
        val priority: Int = 1,val scaleX: Double = 1.0,val scaleY: Double = 1.0,
        val attackMultiplier: Double = hit.capturedAttackMultiplier ?: owner.attackMultiplier,
        val spritePriority: Int = 3,val ownPalette: Boolean=false,
        val pauseMoves: CorePauseMoves = CorePauseMoves(),
        val removal: ProjectileRemoval? = null,
        val origin: ProjectileOrigin? = null
    ) : EntityRequest()
}

data class ProjectileRemoval(val hit: Int, val expired: Int, val cancelled: Int, val vx: Int, val vy: Int)

data class ProjectileOrigin(val x: Int, val y: Int) {
    internal companion object {
        fun capture(actor: FightingCharacter, postype: String, issues: MutableSet<String>): ProjectileOrigin {
            val x = when (postype) {
                "p1" -> actor.posX
                "p2" -> {
                    val opponent = actor.opponent
                    if (opponent != null && !opponent.destroyed) opponent.posX else {
                        issues.add("Projectile P2 is unavailable; using P1")
                        actor.posX
                    }
                }
                // MUGEN 1.1b1 applies these offsets from the camera center.
                "left", "right", "front", "back" -> Fixed.of(actor.world?.camera?.x ?: 0.0)
                else -> throw IllegalArgumentException("Unsupported postype: $postype")
            }
            return ProjectileOrigin(x, actor.posY)
        }
    }
}

/** Helpers reuse the immutable FighterDefinition, never re-decode or copy sprite resources. */
data class HelperEntity(
    val owner: FightingCharacter,
    val actor: FightingCharacter,
    val helperId: Int,
    val keyControl: Boolean
) {
    internal val root = owner.rootActor()
}

data class ProjectileClash(
    val first: Int,val second: Int,val firstCancelled: Boolean,val secondCancelled: Boolean
)

/** Authored trajectory and finite hit allowance. Positive life permits that
 * many active updates after birth; -1 persists until contact/removal. */
class CoreProjectile(
    val owner: FightingCharacter,
    val entityId: Int,
    val projectileId: Int,
    action: AirAnimationPlayer,
    hit: HitDefinition,
    var x: Int, var y: Int,
    var vx: Int, var vy: Int,
    var ticksLeft: Int,
    /** Projectile orientation belongs to the projectile, not its creator's
     * later turns or custom-state facing changes. */
    val facingRight: Boolean = owner.facingRight,
    val accelerationX: Int = 0,val accelerationY: Int = 0,
    val multiplierX: Double = 1.0,val multiplierY: Double = 1.0,
    val stageBound: Int = 40*Fixed.ONE,
    val heightTop: Int = -240*Fixed.ONE,val heightBottom: Int = Fixed.ONE,
    val removeOnHit: Boolean = true,hits: Int = 1,val missTime: Int = 0,priority: Int = 1,
    /** Captured effective scale: projscale, optionally multiplied by own Size. */
    val scaleX: Double = 1.0,val scaleY: Double = 1.0,val spritePriority: Int = 3,val ownPalette: Boolean=false,
    val pauseMoves: CorePauseMoves = CorePauseMoves(),
    private val removal: ProjectileRemoval? = null
) {
    var action = action
        private set
    internal val paletteEffects=if(ownPalette)owner.paletteEffects.copyRemaps() else owner.paletteEffects
    val hit=hit.copy(capturedAttackMultiplier=hit.capturedAttackMultiplier ?: owner.attackMultiplier)
    internal val validGuardAttribute = CoreGuardDistance.validProjectileAttribute(this.hit.attr)
    companion object {
        const val MAX_SCALE = 64.0
        // FighterDefinition bounds its fixed-point Size factors to 256.
        private const val MAX_EFFECTIVE_SCALE = MAX_SCALE*256.0
    }
    init { require(ticksLeft >= -1 && multiplierX.isFinite() && multiplierY.isFinite() &&
        stageBound >= 0 && heightTop <= heightBottom && hits >= 0 && missTime >= 0 && priority >= 1 &&
        scaleX in -MAX_EFFECTIVE_SCALE..MAX_EFFECTIVE_SCALE && scaleY in -MAX_EFFECTIVE_SCALE..MAX_EFFECTIVE_SCALE) }
    var priority = priority
        private set
    var cancelled = false
        private set
    var hitsLeft = hits
        private set
    var missTimeLeft = 0
        private set
    var hitPauseLeft = 0
        private set
    internal var advancedInContactPhase = false
    private var advancedOnce = false
    private var removedByHit = false
    private var timerExpired = ticksLeft == 0
    private var nextRemovalAction: AirAction? = null
    private var finalFrameOnly = false
    private var mixedHitTicksLeft = -1L
    private var collisionFrame: AirFrame? = null
    private var attackBoxes: List<ScaledBoxOffsets> = emptyList()
    private var clashBoxOffsets: List<ScaledBoxOffsets> = emptyList()
    private var attackBounds: ScaledBoxOffsets? = null
    private var attackBoxCount = 0
    private var clashBoundsOffset: ScaledBoxOffsets? = null
    private var clashBoxCount = 0
    internal val singleClashBox: Boolean get() = clashBoxCount == 1
    val alive: Boolean get() = ticksLeft != 0
    /** False for every frozen tick, including the last one. An active final
     * lifetime update may still contact before the collection retires it. */
    fun step(): Boolean {
        if(!alive)return false
        if(hitPauseLeft > 0) {
            hitPauseLeft--
            if (owner.definition.mugen11Timing) {
                // MUGEN 1.1b1 keeps advancing the flight AIR during projectile hitpause
                // and lets a zero-missTime shot re-contact on pause expiry without moving.
                if (!owner.definition.authoredCns || advancedOnce) action.advance()
                advancedOnce = true
                return hitPauseLeft == 0
            }
            return false
        }
        if(missTimeLeft > 0)missTimeLeft--
        advanceFlight()
        if (!owner.definition.authoredCns || advancedOnce) action.advance()
        advancedOnce = true
        if (ticksLeft > 0 && --ticksLeft == 0) timerExpired = true
        return true
    }
    private fun advanceFlight() {
        move()
        if (accelerationX != 0 || multiplierX != 1.0)
            vx = ((vx.toLong() + accelerationX).toDouble() * multiplierX).toInt()
        if (accelerationY != 0 || multiplierY != 1.0)
            vy = ((vy.toLong() + accelerationY).toDouble() * multiplierY).toInt()
    }
    private fun move() {
        if (vx != 0) x = (x.toLong() + vx).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        if (vy != 0) y = (y.toLong() + vy).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    }
    private fun syncCollisionBoxes() {
        val frame = action.frame
        val previous = collisionFrame
        if (frame === previous) return
        collisionFrame = frame
        val source = frame?.boxes
        if (source === previous?.boxes) return
        attackBounds = null
        attackBoxCount = 0
        clashBoundsOffset = null
        clashBoxCount = 0
        if (source.isNullOrEmpty()) {
            attackBoxes = emptyList()
            clashBoxOffsets = emptyList()
            return
        }
        val coordinates = owner.definition.coordinates
        var attacks: MutableList<ScaledBoxOffsets>? = null
        var clashes: MutableList<ScaledBoxOffsets>? = null
        for (i in source.indices) {
            val box = source[i]
            val offsets = coordinates.scaledBoxOffsets(box.rect, facingRight, scaleX, scaleY)
            if (!offsets.hasArea) continue
            if (box.attack) {
                attackBounds = attackBounds?.union(offsets) ?: offsets
                attackBoxCount++
                if (attacks == null) attacks = ArrayList()
                attacks.add(offsets)
            } else {
                clashBoundsOffset = clashBoundsOffset?.union(offsets) ?: offsets
                clashBoxCount++
                if (clashes == null) clashes = ArrayList()
                clashes.add(offsets)
            }
        }
        attackBoxes = attacks ?: emptyList()
        clashBoxOffsets = clashes ?: emptyList()
    }
    private fun boxes(source: List<ScaledBoxOffsets>): List<MugenRect> = buildList(source.size) {
        for (i in source.indices) {
            source[i].translate(x, y) { left, top, right, bottom ->
                if (left < right && top < bottom) add(MugenRect(left, top, right, bottom))
            }
        }
    }
    fun hitBoxes(): List<MugenRect> { syncCollisionBoxes(); return boxes(attackBoxes) }
    fun clashBoxes(): List<MugenRect> { syncCollisionBoxes(); return boxes(clashBoxOffsets) }
    internal fun writeClashBounds(out: ClashBody): Boolean {
        syncCollisionBoxes()
        val offsets = clashBoundsOffset ?: return false
        return offsets.translate(x, y) { left, top, right, bottom ->
            if (left < right && top < bottom) {
                out.x1 = left; out.y1 = top; out.x2 = right; out.y2 = bottom
                true
            } else false
        }
    }
    private fun overlapsHurtBox(offsets: ScaledBoxOffsets, hurtBoxes: List<MugenRect>): Boolean =
        offsets.translate(x, y) { left, top, right, bottom ->
            if (left < right && top < bottom) {
                for (i in hurtBoxes.indices) {
                    if (hurtBoxes[i].intersects(left, top, right, bottom)) return true
                }
            }
            false
        }

    internal fun connects(hurtBoxes: List<MugenRect>): Boolean {
        if (hurtBoxes.isEmpty()) return false
        val first = hurtBoxes[0]
        var left = first.x1; var top = first.y1; var right = first.x2; var bottom = first.y2
        for (i in 1 until hurtBoxes.size) {
            val b = hurtBoxes[i]
            if (b.x1 < left) left = b.x1
            if (b.y1 < top) top = b.y1
            if (b.x2 > right) right = b.x2
            if (b.y2 > bottom) bottom = b.y2
        }
        return connects(hurtBoxes, left, top, right, bottom, hurtBoxes.size == 1)
    }

    internal fun connects(
        hurtBoxes: List<MugenRect>, hurtLeft: Int, hurtTop: Int, hurtRight: Int, hurtBottom: Int, singleHurt: Boolean
    ): Boolean {
        if (hurtBoxes.isEmpty()) return false
        syncCollisionBoxes()
        val bounds = attackBounds ?: return false
        if (!bounds.overlaps(x, y, hurtLeft, hurtTop, hurtRight, hurtBottom)) return false
        // A single attack box is exact. Multiple boxes can leave gaps inside their bounds.
        if (attackBoxCount == 1) return singleHurt || overlapsHurtBox(bounds, hurtBoxes)
        for (i in attackBoxes.indices) {
            val offsets = attackBoxes[i]
            if (singleHurt) {
                if (offsets.overlaps(x, y, hurtLeft, hurtTop, hurtRight, hurtBottom)) return true
            } else if (overlapsHurtBox(offsets, hurtBoxes)) {
                return true
            }
        }
        return false
    }
    fun canHit(id: Int): Boolean = !cancelled && id != owner.id && hitsLeft > 0 && missTimeLeft == 0 && hitPauseLeft == 0
    internal fun canClash(): Boolean = !cancelled && hitsLeft > 0
    internal fun clash(otherPriority: Int) {
        if(priority > otherPriority)priority-- else hitsLeft--
        if(hitsLeft == 0) {
            cancelled=true;ticksLeft=0;hitPauseLeft=0
        } else hitPauseLeft=maxOf(hitPauseLeft,hit.hitPause.coerceAtLeast(0))
    }
    internal fun onContact(guarded: Boolean) {
        // Delay is measured between active contact phases. Zero and one both
        // permit the next active tick; projectile hitpause freezes this clock.
        hitsLeft--
        missTimeLeft=missTime
        // MUGEN 1.1b1 projectiles always pause for pausetime.p1, even on guard.
        hitPauseLeft=(if(guarded && !owner.definition.mugen11Timing)hit.guardPause else hit.hitPause).coerceAtLeast(0)
        if(removeOnHit && hitsLeft == 0) {
            removedByHit = true
            ticksLeft = 0
        }
        if(!alive)hitPauseLeft=0
    }
    internal fun beginRemoval(errors: MutableSet<String>): Boolean {
        val animation = when {
            cancelled -> removal?.cancelled
            removedByHit -> removal?.hit
            else -> removal?.expired
        } ?: -1
        val timedExpiry = owner.definition.mugen11Timing && timerExpired && !cancelled && !removedByHit
        if (animation < 0) {
            finalFrameOnly = timedExpiry && advancedOnce
            return finalFrameOnly
        }
        val next = owner.definition.animations[animation]
        if (next == null || next.frames.isEmpty()) {
            errors.add("Projectile removal animation missing: $animation")
            return false
        }
        val nativeHit = owner.definition.mugen11Timing && removedByHit
        val distinctCancel = owner.definition.mugen11Timing && cancelled && next !== action.action
        // A contact action ending in a hold leaves only the impact pose visible.
        val heldContact = (nativeHit || distinctCancel) && next.frames.last().duration < 0
        if (heldContact || (timedExpiry && next.timing.duration == null)) {
            finalFrameOnly = advancedOnce
            return finalFrameOnly
        }
        if (nativeHit && next !== action.action && next.timing.duration == null) {
            mixedHitTicksLeft = next.timing.contactRemovalEnd.coerceAtLeast(0)
        }
        // The finite hit action keeps its element clock when reused, but the
        // first surviving removal pose still moves at flight velocity.
        val finiteHit = nativeHit && next.timing.duration != null
        nextRemovalAction = next.takeIf { timedExpiry || finiteHit || it !== action.action }
        if (timerExpired && !advancedOnce && nextRemovalAction != null) return advanceRemoval()
        if (nextRemovalAction == null) useRemovalVelocity()
        return nextRemovalAction != null || !action.finished
    }
    private fun useRemovalVelocity() {
        val velocity = checkNotNull(removal)
        vx = velocity.vx
        vy = velocity.vy
    }
    internal fun advanceRemoval(): Boolean {
        if (finalFrameOnly || mixedHitTicksLeft == 0L) return false
        if (mixedHitTicksLeft > 0) mixedHitTicksLeft--
        nextRemovalAction?.let { next ->
            if (next === action.action) {
                // Reused AIR actions carry their element clock into removal.
                // A zero-lifetime shot has not yet shown its first element.
                if (advancedOnce) action.advance()
                if (action.finished) return false
            } else {
                action = AirAnimationPlayer(next)
                skipInteriorHitHolds()
            }
            // The first 1.1 removal sprite is one flight step past a hit,
            // or two past timed expiry, including acceleration between them.
            if (owner.definition.mugen11Timing && !cancelled) {
                if (removedByHit) move()
                else if (timerExpired) {
                    advanceFlight()
                    move()
                }
            }
            useRemovalVelocity()
            nextRemovalAction = null
            return true
        }
        action.advance()
        if (action.finished) return false
        skipInteriorHitHolds()
        move()
        return true
    }
    private fun skipInteriorHitHolds() {
        if (mixedHitTicksLeft < 0) return
        val frames = action.action.frames
        var index = action.index
        // This path has a finite last element. A preceding hold has no visible pose.
        while (frames[index].duration < 0) index++
        if (index != action.index) action.selectElement(index + 1)
    }
    fun outside(arena: ArenaRules): Boolean =
        vx < 0 && x.toLong() < arena.left.toLong()-stageBound ||
        vx > 0 && x.toLong() > arena.right.toLong()+stageBound ||
        vy < 0 && y.toLong() < arena.ground.toLong()+heightTop ||
        vy > 0 && y.toLong() > arena.ground.toLong()+heightBottom
}

internal class ClashBody {
    lateinit var projectile: CoreProjectile
    var x1 = 0
    var y1 = 0
    var x2 = 0
    var y2 = 0
    var leftSide = false
    // The sweep tests bounding rectangles first; expand multi-box shots only for overlapping pairs.
    private var boxes: List<MugenRect>? = null
    fun reset(p: CoreProjectile, left: Boolean) {
        projectile = p
        leftSide = left
        boxes = null
    }
    fun intersectsBounds(other: ClashBody): Boolean =
        x1 < other.x2 && x2 > other.x1 && y1 < other.y2 && y2 > other.y1
    private fun exactBoxes() = boxes ?: projectile.clashBoxes().also { boxes = it }
    fun overlaps(other: ClashBody): Boolean {
        if (projectile.singleClashBox) {
            if (other.projectile.singleClashBox) return true
            val ob = other.exactBoxes()
            for (i in ob.indices) if (ob[i].intersects(x1, y1, x2, y2)) return true
            return false
        }
        if (other.projectile.singleClashBox) {
            val ab = exactBoxes()
            for (i in ab.indices) if (ab[i].intersects(other.x1, other.y1, other.x2, other.y2)) return true
            return false
        }
        val ab = exactBoxes()
        val ob = other.exactBoxes()
        for (i in ab.indices) {
            val a = ab[i]
            for (j in ob.indices) if (a.intersects(ob[j])) return true
        }
        return false
    }
}

private class TargetHurt {
    var valid = false
    var boxes: List<MugenRect> = emptyList()
    var x1 = 0; var y1 = 0; var x2 = 0; var y2 = 0
    fun invalidate() { valid = false; boxes = emptyList() }
    fun load(target: FightingCharacter): TargetHurt {
        if (valid) return this
        val list = target.hurtBoxes()
        boxes = list
        if (list.isNotEmpty()) {
            val first = list[0]
            var left = first.x1; var top = first.y1; var right = first.x2; var bottom = first.y2
            for (i in 1 until list.size) {
                val b = list[i]
                if (b.x1 < left) left = b.x1
                if (b.y1 < top) top = b.y1
                if (b.x2 > right) right = b.x2
                if (b.y2 > bottom) bottom = b.y2
            }
            x1 = left; y1 = top; x2 = right; y2 = bottom
        }
        valid = true
        return this
    }
}

private val CLASH_X1_ORDER = Comparator<ClashBody> { a, b -> a.x1.compareTo(b.x1) }

/**
 * Separate owning collection. Never shares mutable input, variables or state
 * across clones. Limits are intentionally conservative for mobile browsers.
 */
class CoreEntities(private val match: DeterministicFight) {
    val helpers: MutableList<HelperEntity> = ArrayList()
    val projectiles: MutableList<CoreProjectile> = ArrayList()
    internal val projectileRemovals: MutableList<CoreProjectile> = ArrayList()
    val clashes: MutableList<ProjectileClash> = ArrayList()
    private var nextId = 3
    var maxHelpers = 56
    var maxProjectiles = 256
    private val pendingRequests = mutableListOf<EntityRequest>()
    private val activeShots = ArrayList<CoreProjectile>()
    private val clashPool = ArrayList<ClashBody>()
    private val activeClashBodies = ArrayList<ClashBody>()
    private val clashPairs = ArrayList<ClashPair>()
    private val p1Hurt = TargetHurt()
    private val p2Hurt = TargetHurt()
    private data class BlockedHelper(val side: Int, val actor: Int, val controllerState: Int, val id: Int, val startState: Int)
    private var blockedHelperSpawns = 0L
    private var lastBlockedHelper: BlockedHelper? = null

    internal fun countHelpers(actor: FightingCharacter, id: Int = 0): Int {
        val root = actor.rootActor()
        return helpers.count { it.root === root && !it.actor.destroyed && (id <= 0 || it.helperId == id) }
    }

    internal fun isHelper(actor: FightingCharacter, id: Int): Boolean =
        helpers.any { it.actor === actor && !it.actor.destroyed && it.helperId == id }

    internal fun findHelper(actor: FightingCharacter, id: Int): FightingCharacter? {
        val root = actor.rootActor()
        return helpers.firstOrNull { it.root === root && !it.actor.destroyed && (id <= 0 || it.helperId == id) }?.actor
    }

    internal fun destroyHelper(actor: FightingCharacter, recursive: Boolean, removeExplods: Boolean) {
        actor.destroyed = true
        if (removeExplods) match.effects.remove(actor)
        if (!recursive) return
        for (helper in helpers) {
            val descendants = generateSequence(helper.owner) { it.parent }.take(helpers.size + 1)
            if (descendants.any { it === actor }) {
                helper.actor.destroyed = true
                if (removeExplods) match.effects.remove(helper.actor)
            }
        }
    }

    internal fun helperDiagnosticsJson(): String {
        val groups = helpers.filterNot { it.actor.destroyed }
            .groupingBy { Triple(it.root.id, it.helperId, it.actor.stateNo) }.eachCount()
        val active = groups.entries.joinToString(prefix = "[", postfix = "]") { (group, count) ->
            val (side, id, state) = group
            "{\"side\":$side,\"id\":$id,\"state\":$state,\"count\":$count}"
        }
        val blocked = lastBlockedHelper?.let {
            "{\"side\":${it.side},\"actor\":${it.actor}," +
                "\"controllerState\":${it.controllerState},\"id\":${it.id},\"startState\":${it.startState}}"
        } ?: "null"
        return "{\"limit\":$maxHelpers,\"blockedSpawns\":$blockedHelperSpawns,\"lastBlocked\":$blocked,\"active\":$active}"
    }

    fun add(requests: List<EntityRequest>, errors: MutableSet<String>) {
        for (request in requests) when (request) {
            is EntityRequest.Helper -> {
                val owner = request.owner
                if (owner.destroyed) continue
                if (request.state < 0 || request.state != 0 && request.state !in owner.definition.states) {
                    errors.add("Missing Helper start state: ${request.state}")
                    continue
                }
                if (helpers.size >= maxHelpers) {
                    errors.add("Helper resource limit exceeded")
                    blockedHelperSpawns++
                    lastBlockedHelper = BlockedHelper(owner.rootActor().id, owner.id, request.controllerState,
                        request.helperId, request.state)
                    continue
                }
                val actor = FightingCharacter(owner.definition, nextId++, if (request.keyControl) owner.rootActor().commands else emptyList())
                actor.parent = owner
                actor.ownPalette=request.ownPalette
                actor.pauseMoves = request.pauseMoves
                actor.paletteEffects = if (request.ownPalette) owner.paletteEffects.copyRemaps() else owner.paletteEffects
                actor.world = match
                actor.posX = owner.posX + request.offsetX * if (owner.facingRight) 1 else -1
                actor.posY = owner.posY + request.offsetY
                actor.facingRight = if (request.face >= 0) owner.facingRight else !owner.facingRight
                actor.changeState(request.state)
                actor.opponent = if (owner.id == match.p1.id || owner.opponent === match.p2) match.p2 else match.p1
                if (request.bindTime != 0) {
                    if(request.bindTime >= -1 && actor.canBindTo(owner,owner))
                        actor.bindTo(owner,request.offsetX,request.offsetY,request.bindTime)
                    else errors.add("Unsupported initial helper binding")
                }
                helpers.add(HelperEntity(owner, actor, request.helperId, request.keyControl))
            }
            is EntityRequest.Projectile -> {
                val owner = request.owner
                val scaleX=request.scaleX*if(owner.definition.projectileDoScale)owner.definition.xScale.toDouble()/Fixed.ONE else 1.0
                val scaleY=request.scaleY*if(owner.definition.projectileDoScale)owner.definition.yScale.toDouble()/Fixed.ONE else 1.0
                if(request.lifeTime < -1 || !request.multiplierX.isFinite() || !request.multiplierY.isFinite() ||
                    request.stageBound < 0 || request.heightTop > request.heightBottom || request.hits < 0 || request.missTime < 0 || request.priority < 1 ||
                    request.scaleX !in -CoreProjectile.MAX_SCALE..CoreProjectile.MAX_SCALE ||
                    request.scaleY !in -CoreProjectile.MAX_SCALE..CoreProjectile.MAX_SCALE || !scaleX.isFinite() || !scaleY.isFinite() ||
                    request.attackMultiplier !in 0.0..Float.MAX_VALUE.toDouble()) {
                    errors.add("Invalid Projectile motion, lifetime, hit allowance, priority, scale or attack multiplier")
                    continue
                }
                if (request.lifeTime == 0) {
                    val expiry = request.removal?.expired ?: -1
                    if (!owner.definition.mugen11Timing || expiry < 0) continue
                    val animations = owner.definition.animations
                    val end = animations[expiry]
                    val missingReusedAction = end == null && expiry == request.animation
                    val invisibleAtLaunch = end != null && end.timing.duration == null && request.animation in animations
                    if (missingReusedAction || invisibleAtLaunch) continue
                }
                if (projectiles.size + projectileRemovals.size >= maxProjectiles) {
                    errors.add("Projectile resource limit exceeded")
                    continue
                }
                val action = request.owner.definition.animations[request.animation]
                if (action == null) {
                    errors.add("Projectile animation missing: " + request.animation)
                    continue
                }
                fun bounded(value: Long)=value.coerceIn(Int.MIN_VALUE.toLong(),Int.MAX_VALUE.toLong()).toInt()
                fun facing(value: Int)=bounded(value.toLong()*if(request.facingRight)1 else -1)
                projectiles.add(CoreProjectile(owner, nextId++, request.projectileId,
                    AirAnimationPlayer(action), request.hit.copy(capturedAttackMultiplier=request.attackMultiplier),
                    bounded((request.origin?.x ?: owner.posX).toLong()+facing(request.offsetX)),
                    bounded((request.origin?.y ?: owner.posY).toLong()+request.offsetY),
                    facing(request.vx),request.vy,request.lifeTime,request.facingRight,
                    facing(request.accelerationX),request.accelerationY,request.multiplierX,request.multiplierY,
                    request.stageBound,request.heightTop,request.heightBottom,
                    request.removeOnHit,request.hits,request.missTime,request.priority,scaleX,scaleY,request.spritePriority,
                    request.ownPalette,request.pauseMoves,request.removal?.let { it.copy(vx = facing(it.vx)) }))
            }
        }
    }
    fun clearHelperInputs() {
        for(helper in helpers) {
            helper.actor.pendingAssertedInput=InputFrame()
            helper.actor.pauseCommands.clear()
            helper.actor.input.clear()
        }
    }
    fun advanceHelpers(errors: MutableSet<String>,p1Input: InputFrame=InputFrame(),p2Input: InputFrame=InputFrame()) {
        pendingRequests.clear()
        for (helper in helpers.toList()) {
            if (helper.actor.destroyed) continue
            val physical=if(!helper.keyControl)InputFrame() else if(helper.actor.rootActor() === match.p1)p1Input else p2Input
            helper.actor.roundState=match.p1.roundState
            match.pauses.tickActor(helper.actor, physical, true, errors, helperKeyControl = helper.keyControl)
            if (!helper.actor.destroyed) pendingRequests.addAll(helper.actor.flushEntityRequests())
        }
    }
    private fun dispatchLaunchProjectiles(requests: List<EntityRequest>, errors: MutableSet<String>): List<EntityRequest> {
        if (requests.isEmpty()) return requests
        val (projectiles, deferred) = requests.partition {
            it is EntityRequest.Projectile && it.owner.definition.mugen11Timing
        }
        if (projectiles.isEmpty()) return requests
        add(projectiles, errors)
        return deferred
    }

    internal fun addLaunchProjectiles(roots: List<EntityRequest>, errors: MutableSet<String>): List<EntityRequest> {
        // MUGEN 1.1 projectiles move and can hit in the same tick as their controller.
        val deferred = dispatchLaunchProjectiles(pendingRequests, errors)
        if (deferred !== pendingRequests) {
            pendingRequests.clear()
            pendingRequests.addAll(deferred)
        }
        return dispatchLaunchProjectiles(roots, errors)
    }

    fun resolveContacts(errors: MutableSet<String>) {
        if (projectileRemovals.isNotEmpty()) {
            projectileRemovals.removeAll { !match.pauses.entityFrozen(it.pauseMoves) && !it.advanceRemoval() }
        }
        if (helpers.isEmpty() && projectiles.isEmpty()) return
        // Special moves can have dozens of helpers/projectiles against the
        // same victim. Reuse its immutable world-space hurtboxes *within this
        // one tick* and invalidate immediately when a hit changes its state.
        // This does not cache across movement, ticks or hit-state transitions.
        p1Hurt.invalidate()
        p2Hurt.invalidate()
        var extraHurt: MutableMap<FightingCharacter, TargetHurt>? = null
        fun hurtFor(target: FightingCharacter): TargetHurt = when {
            target === match.p1 -> p1Hurt.load(target)
            target === match.p2 -> p2Hurt.load(target)
            else -> (extraHurt ?: mutableMapOf<FightingCharacter, TargetHurt>().also { extraHurt = it })
                .getOrPut(target) { TargetHurt() }.load(target)
        }
        fun invalidateHurt(target: FightingCharacter) {
            when {
                target === match.p1 -> p1Hurt.invalidate()
                target === match.p2 -> p2Hurt.invalidate()
                else -> extraHurt?.remove(target)
            }
        }
        if (helpers.isNotEmpty()) {
            val current = helpers.toList()
            for (helper in current) {
                if (helper.actor.destroyed || helper.actor.globalPauseThisTick) continue
                val enemy = helper.actor.opponent ?: match.p2
                val hit = helper.actor.activeHitDef
                if (hit != null && !helper.actor.hitPauseThisTick && helper.actor.hitPauseLeft == 0 && enemy.canReceive(hit) &&
                    helper.actor.canHit(enemy.id) &&
                    helper.actor.attackBoxes().any { a -> hurtFor(enemy).boxes.any { a.intersects(it) } }) {
                    val guarded = enemy.blocks(hit)
                    helper.actor.markHit(enemy.id)
                    helper.actor.recordMoveContact(guarded)
                    helper.actor.hitPauseLeft = if (guarded) hit.guardPause else hit.hitPause
                    match.contacts.add(FightContact(helper.actor.id, enemy.id, guarded,
                        CoreDamage.contact(hit,helper.actor,enemy,guarded)))
                    enemy.receiveHit(hit, helper.actor.facingRight, guarded, helper.actor)
                    invalidateHurt(enemy) // Next helper sees the new hit animation.
                }
            }
        }
        var anyDeadProjectile = false
        var activeSides = 0
        val shots = activeShots
        shots.clear()
        val arena = match.arena
        val paused = match.pauses.active
        for (i in projectiles.indices) {
            val projectile = projectiles[i]
            if (!projectile.alive) {
                anyDeadProjectile = true
                continue
            }
            if (paused && match.pauses.entityFrozen(projectile.pauseMoves)) continue
            if (projectile.hitPauseLeft == 0 && arena != null && projectile.outside(arena)) {
                projectile.ticksLeft = 0
                anyDeadProjectile = true
                continue
            }
            projectile.advancedInContactPhase = projectile.step()
            if (!projectile.alive) anyDeadProjectile = true
            if (projectile.canClash()) activeSides = activeSides or (if (projectile.owner.opponent === match.p2) 1 else 2)
            shots.add(projectile)
        }
        if (activeSides == 3 && resolveClashes(shots)) anyDeadProjectile = true
        if (activeSides != 0) {
            val noHelpers = helpers.isEmpty()
            for (i in shots.indices) {
                if (noHelpers) {
                    val needP2 = activeSides and 1 != 0 && !match.p2.inGuardDistance
                    val needP1 = activeSides and 2 != 0 && !match.p1.inGuardDistance
                    if (!needP1 && !needP2) break
                }
                val shot = shots[i]
                CoreGuardDistance.projectile(match, shot, shot.advancedInContactPhase)
            }
        }
        for (i in shots.indices) {
            val projectile = shots[i]
            if (!projectile.advancedInContactPhase) continue
            val enemy = projectile.owner.opponent ?: match.p2
            if (!projectile.canHit(enemy.id) || !enemy.canReceive(projectile.hit)) continue
            val target = hurtFor(enemy)
            if (projectile.connects(target.boxes, target.x1, target.y1, target.x2, target.y2, target.boxes.size == 1)) {
                val guarded = enemy.blocks(projectile.hit)
                match.contacts.add(FightContact(projectile.entityId, enemy.id, guarded,
                    CoreDamage.contact(projectile.hit,projectile.owner,enemy,guarded)))
                projectile.owner.projectileHistory.record(projectile.projectileId,
                    if(guarded)ProjectileContactKind.GUARDED else ProjectileContactKind.HIT,match.frame,errors)
                enemy.receiveHit(projectile.hit, projectile.facingRight, guarded, projectile.owner, projectile)
                invalidateHurt(enemy)
                projectile.onContact(guarded)
                if (!projectile.alive) anyDeadProjectile = true
            }
        }
        shots.clear()
        p1Hurt.invalidate()
        p2Hurt.invalidate()
        if (helpers.isNotEmpty()) helpers.removeAll { it.actor.destroyed }
        if (anyDeadProjectile) {
            projectiles.removeAll {
                if (it.alive) false else {
                    if (it.beginRemoval(errors)) projectileRemovals.add(it)
                    true
                }
            }
        }
        if (pendingRequests.isNotEmpty()) {
            val previousProjectiles = projectiles.size
            val previousHelpers = helpers.size
            add(pendingRequests, errors)
            pendingRequests.clear()
            val start = if (helpers.size != previousHelpers) 0 else previousProjectiles
            for (i in start until projectiles.size) {
                val shot = projectiles[i]
                if (!match.pauses.entityFrozen(shot.pauseMoves)) CoreGuardDistance.projectile(match, shot)
            }
        }
    }

    private data class ClashPair(val a: ClashBody,val b: ClashBody,val distance: Double)

    private fun resolveClashes(shots: List<CoreProjectile>): Boolean {
        val bodies = activeClashBodies
        bodies.clear()
        var poolIndex = 0
        for (i in shots.indices) {
            val p = shots[i]
            if (!p.canClash()) continue
            val body = if (poolIndex < clashPool.size) clashPool[poolIndex] else ClashBody().also { clashPool.add(it) }
            body.reset(p, p.owner.opponent === match.p2)
            if (p.writeClashBounds(body)) {
                bodies.add(body)
                poolIndex++
            }
        }
        if (bodies.size < 2) {
            bodies.clear()
            return false
        }
        bodies.sortWith(CLASH_X1_ORDER)
        val pairs = clashPairs
        pairs.clear()
        for (i in bodies.indices) {
            val a = bodies[i]
            val ax2 = a.x2
            for (j in i + 1 until bodies.size) {
                val b = bodies[j]
                // Every later left edge is at least this far right.
                if (b.x1 >= ax2) break
                if (a.leftSide == b.leftSide || !a.intersectsBounds(b)) continue
                if (!a.overlaps(b)) continue
                // Double distance avoids Long overflow at opposite fixed-point limits.
                val dx = a.projectile.x.toDouble() - b.projectile.x
                val dy = a.projectile.y.toDouble() - b.projectile.y
                val distance = dx * dx + dy * dy
                // Range order must not change the contact IDs or distance tie-breaks.
                pairs.add(if (a.projectile.entityId < b.projectile.entityId) ClashPair(a, b, distance) else ClashPair(b, a, distance))
            }
        }
        var anyCancelled = false
        if (pairs.isNotEmpty()) {
            if (pairs.size > 1) {
                pairs.sortWith(compareBy<ClashPair> { it.distance }
                    .thenBy { it.a.projectile.entityId }.thenBy { it.b.projectile.entityId })
            }
            for (i in pairs.indices) {
                val pair = pairs[i]
                val a = pair.a.projectile; val b = pair.b.projectile
                if (!a.canClash() || !b.canClash()) continue
                val ap = a.priority; val bp = b.priority
                a.clash(bp); b.clash(ap)
                if (a.cancelled) {
                    anyCancelled = true
                    a.owner.projectileHistory.record(a.projectileId, ProjectileContactKind.CANCEL, match.frame, match.issues)
                }
                if (b.cancelled) {
                    anyCancelled = true
                    b.owner.projectileHistory.record(b.projectileId, ProjectileContactKind.CANCEL, match.frame, match.issues)
                }
                clashes.add(ProjectileClash(a.entityId, b.entityId, a.cancelled, b.cancelled))
            }
            pairs.clear()
        }
        bodies.clear()
        return anyCancelled
    }
}
