package diary.server.entries

/** Go's `strconv` where the original relied on its exact behaviour (PLAN.md 1.5). */
object GoStrconv {
    /**
     * `n, _ := strconv.Atoi(s)` with the error ignored, as the original's list handler does. Follows
     * `ParseInt(s, 10, 64)` step by step: an optional sign, then decimal digits read as an unsigned
     * 64-bit number. A non-digit gives 0, unless the unsigned value already overflowed before it, in
     * which case (as for any out-of-range value) the result is clamped to `math.MinInt64` /
     * `math.MaxInt64` — Atoi returns the clamped value along with its error.
     */
    fun atoiIgnoringError(s: String): Long {
        if (s.isEmpty()) return 0
        var i = 0
        val neg = s[0] == '-'
        if (s[0] == '+' || s[0] == '-') i = 1
        if (i == s.length) return 0
        val clamped = if (neg) Long.MIN_VALUE else Long.MAX_VALUE
        var n = 0UL
        val cutoff = ULong.MAX_VALUE / 10UL + 1UL
        while (i < s.length) {
            val c = s[i]
            if (c !in '0'..'9') return 0
            if (n >= cutoff) return clamped
            val n1 = n * 10UL + (c - '0').toULong()
            if (n1 < n) return clamped
            n = n1
            i++
        }
        val limit = 1UL shl 63
        return when {
            !neg && n >= limit -> Long.MAX_VALUE
            neg && n > limit -> Long.MIN_VALUE
            neg -> (0UL - n).toLong()
            else -> n.toLong()
        }
    }
}
