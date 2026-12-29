package diary.lib.security

/**
 * Argon2id (RFC 9106, version 0x13): turns a password into a key at a cost in memory as well as time.
 * The lanes are computed one after the other; their number only shapes the result.
 *
 * As the RFC defines it, which memory is read depends on the password from the third quarter of the
 * first pass on. Someone who can observe that is on this machine, where the DB can be read anyway.
 */
internal object Argon2id {
    private const val WORDS = 128 // of 8 bytes, in a block
    private const val VERSION = 0x13
    private const val TYPE = 2

    fun derive(
        password: ByteArray, salt: ByteArray, memoryKiB: Int, passes: Int, lanes: Int, outBytes: Int,
        secret: ByteArray = ByteArray(0), data: ByteArray = ByteArray(0),
    ): ByteArray {
        require(lanes >= 1 && passes >= 1 && outBytes >= 4 && memoryKiB / 8 >= lanes) { "bad Argon2 parameters" }
        val h0 = Blake2b(64).update(lanes).update(outBytes).update(memoryKiB).update(passes).update(VERSION).update(TYPE)
        for (x in listOf(password, salt, secret, data)) h0.update(x.size).update(x)
        val seed = h0.digest()
        val segment = memoryKiB / (4 * lanes)
        val memory = Memory(lanes, segment, passes)
        for (lane in 0 until lanes) for (column in 0..1) {
            val b = longHash(seed + le32(column) + le32(lane), WORDS * 8)
            for (k in 0 until WORDS) memory.words[memory.at(lane, column) + k] = Blake2b.le64(b, 8 * k)
        }
        for (pass in 0 until passes) for (slice in 0 until 4) for (lane in 0 until lanes) memory.fill(pass, slice, lane)
        val last = LongArray(WORDS)
        for (lane in 0 until lanes) for (k in 0 until WORDS) last[k] = last[k] xor memory.words[memory.at(lane, 4 * segment - 1) + k]
        memory.words.fill(0)
        return longHash(ByteArray(WORDS * 8) { (last[it / 8] ushr (8 * (it % 8))).toByte() }, outBytes)
    }

    private fun le32(n: Int) = ByteArray(4) { (n ushr (8 * it)).toByte() }

    /** H' of the RFC: BLAKE2b with an output of any length. */
    private fun longHash(input: ByteArray, outBytes: Int): ByteArray {
        if (outBytes <= 64) return Blake2b(outBytes).update(outBytes).update(input).digest()
        val out = ByteArray(outBytes)
        var v = Blake2b(64).update(outBytes).update(input).digest()
        var at = 0
        while (true) {
            v.copyInto(out, at, 0, 32)
            at += 32
            val left = outBytes - at
            v = Blake2b(minOf(left, 64)).update(v).digest()
            if (left <= 64) return out.also { v.copyInto(it, at) }
        }
    }

    /** The blocks: [lanes] rows of four slices of [segment] columns. */
    private class Memory(private val lanes: Int, private val segment: Int, private val passes: Int) {
        private val columns = 4 * segment
        val words = LongArray(Math.multiplyExact(lanes * columns, WORDS))
        private val z = LongArray(WORDS)

        fun at(lane: Int, column: Int) = (lane * columns + column) * WORDS

        fun fill(pass: Int, slice: Int, lane: Int) {
            // The first half of the first pass reads places that do not depend on the password.
            val addresses = if (pass == 0 && slice < 2) LongArray(WORDS) else null
            val counter = LongArray(WORDS)
            counter[0] = pass.toLong(); counter[1] = lane.toLong(); counter[2] = slice.toLong()
            counter[3] = (lanes * columns).toLong(); counter[4] = passes.toLong(); counter[5] = TYPE.toLong()
            for (i in 0 until segment) {
                if (addresses != null && i % WORDS == 0) {
                    counter[6]++
                    counter.copyInto(addresses)
                    repeat(2) { permute(addresses) }
                }
                if (pass == 0 && slice == 0 && i < 2) continue
                val column = slice * segment + i
                val previous = at(lane, if (column == 0) columns - 1 else column - 1)
                val random = if (addresses != null) addresses[i % WORDS] else words[previous]
                val other = if (pass == 0 && slice == 0) lane else ((random ushr 32) % lanes).toInt()
                // What may be read: the finished slices, and of the same lane also this one so far, without the previous block.
                val finished = if (pass == 0) slice * segment else columns - segment
                val area = finished + (if (other == lane) i - 1 else if (i == 0) -1 else 0)
                val x = (random and MASK).let { (it * it) ushr 32 }
                val back = area - 1 - ((area * x) ushr 32).toInt()
                val start = if (pass == 0) 0 else (slice + 1) * segment
                mix(previous, at(other, (start + back) % columns), at(lane, column), add = pass > 0)
            }
        }

        /** The block at [to] becomes G of the blocks at [a] and [b], XORed to what was there if [add]. */
        private fun mix(a: Int, b: Int, to: Int, add: Boolean) {
            val w = words
            for (k in 0 until WORDS) z[k] = w[a + k] xor w[b + k]
            rounds(z)
            if (add) for (k in 0 until WORDS) w[to + k] = w[to + k] xor z[k] xor w[a + k] xor w[b + k]
            else for (k in 0 until WORDS) w[to + k] = z[k] xor w[a + k] xor w[b + k]
        }

        /** G of a block of zeros and [b], in place. */
        private fun permute(b: LongArray) {
            b.copyInto(z)
            rounds(z)
            for (k in 0 until WORDS) b[k] = b[k] xor z[k]
        }
    }

    private const val MASK = 0xFFFFFFFFL

    private fun rounds(v: LongArray) {
        for (r in 0 until 8) round(v, 16 * r, 2)
        for (c in 0 until 8) round(v, 2 * c, 16)
    }

    /** P of the RFC on eight pairs of words, [step] apart, from [o]. */
    private fun round(v: LongArray, o: Int, step: Int) {
        val o1 = o + step; val o2 = o1 + step; val o3 = o2 + step
        val o4 = o3 + step; val o5 = o4 + step; val o6 = o5 + step; val o7 = o6 + step
        quarter(v, o, o2, o4, o6)
        quarter(v, o + 1, o2 + 1, o4 + 1, o6 + 1)
        quarter(v, o1, o3, o5, o7)
        quarter(v, o1 + 1, o3 + 1, o5 + 1, o7 + 1)
        quarter(v, o, o2 + 1, o5, o7 + 1)
        quarter(v, o + 1, o3, o5 + 1, o6)
        quarter(v, o1, o3 + 1, o4, o6 + 1)
        quarter(v, o1 + 1, o2, o4 + 1, o7)
    }

    private fun quarter(v: LongArray, ia: Int, ib: Int, ic: Int, id: Int) {
        var a = v[ia]; var b = v[ib]; var c = v[ic]; var d = v[id]
        a += b + 2 * (a and MASK) * (b and MASK)
        d = (d xor a).rotateRight(32)
        c += d + 2 * (c and MASK) * (d and MASK)
        b = (b xor c).rotateRight(24)
        a += b + 2 * (a and MASK) * (b and MASK)
        d = (d xor a).rotateRight(16)
        c += d + 2 * (c and MASK) * (d and MASK)
        b = (b xor c).rotateRight(63)
        v[ia] = a; v[ib] = b; v[ic] = c; v[id] = d
    }
}
