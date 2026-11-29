package moe.celery.kenjatime

/** Contact eligibility is independent of guardability and attribute filters. */
internal object CoreHitFlags {
    private const val FLAG_H = 1
    private const val FLAG_L = 2
    private const val FLAG_M = 4
    private const val FLAG_A = 8
    private const val FLAG_F = 16
    private const val FLAG_D = 32
    private const val FLAG_P = 64
    private const val FLAG_PLUS = 128
    private const val FLAG_MINUS = 256
    private const val POSTURE_MASK = FLAG_H or FLAG_L or FLAG_M or FLAG_A or FLAG_F or FLAG_D or FLAG_P

    fun parse(raw: String?,errors: MutableSet<String>): String? {
        val flags=(raw ?: "MAF").filterNot { it.isWhitespace() }.uppercase()
        // P is a projectile-target flag. It can accompany ordinary fighter
        // postures without changing fighter eligibility.
        if(flags.none { it in "HLMAFDP" } || flags.any { it !in "HLMAFDP+-" } || '+' in flags && '-' in flags) {
            errors.add("Invalid hitflag: expected HLMAFDP flags with at most one of + or -")
            return null
        }
        return flags
    }

    internal fun parseMask(raw: String, errors: MutableSet<String>): Int {
        var mask = 0
        for (i in raw.indices) {
            val ch = raw[i]
            if (ch.isWhitespace()) continue
            val bit = when (ch) {
                'H', 'h' -> FLAG_H
                'L', 'l' -> FLAG_L
                'M', 'm' -> FLAG_M
                'A', 'a' -> FLAG_A
                'F', 'f' -> FLAG_F
                'D', 'd' -> FLAG_D
                'P', 'p' -> FLAG_P
                '+' -> FLAG_PLUS
                '-' -> FLAG_MINUS
                else -> {
                    errors.add("Invalid hitflag: expected HLMAFDP flags with at most one of + or -")
                    return 0
                }
            }
            mask = mask or bit
        }
        if (mask and POSTURE_MASK == 0 || (mask and FLAG_PLUS != 0 && mask and FLAG_MINUS != 0)) {
            errors.add("Invalid hitflag: expected HLMAFDP flags with at most one of + or -")
            return 0
        }
        return mask
    }

    fun allows(hit: HitDefinition,actor: FightingCharacter,errors: MutableSet<String>): Boolean {
        val mask=hit.flagMask(errors)
        if(mask == 0)return false
        val move = actor.moveType
        val gettingHit = move.length == 1 && move[0] == 'H'
        if(mask and FLAG_PLUS != 0) {
            // Guard common states also use MoveType H, but are not combo follow-ups.
            val state=actor.stateNo
            val guarding=state == 120 || state in 130..132 || state == 140 || state in 150..155
            if(!gettingHit || guarding)return false
        }
        if(mask and FLAG_MINUS != 0 && gettingHit)return false
        val type = actor.stateType
        if (type.length != 1) return false
        return when(type[0]) {
            'S' -> mask and (FLAG_H or FLAG_M) != 0
            'C' -> mask and (FLAG_L or FLAG_M) != 0
            'A' -> mask and FLAG_A != 0 && (!gettingHit || !actor.getHitData.fall || mask and FLAG_F != 0)
            'L' -> mask and FLAG_D != 0
            else -> false
        }
    }
}
