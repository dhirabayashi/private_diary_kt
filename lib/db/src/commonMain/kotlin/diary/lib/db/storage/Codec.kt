package diary.lib.db.storage

import diary.lib.collections.PersistentSortedMap
import diary.lib.db.DbCorruptException
import diary.lib.db.SqlValue
import diary.lib.zip.Crc32

/** A growable byte buffer with big-endian and varint writers. */
class ByteWriter(initial: Int = 256) {
    private var buf = ByteArray(initial)
    var size = 0
        private set

    private fun ensure(n: Int) {
        if (size + n <= buf.size) return
        var cap = buf.size * 2
        while (cap < size + n) cap *= 2
        buf = buf.copyOf(cap)
    }

    fun byte(b: Int) {
        ensure(1)
        buf[size++] = b.toByte()
    }

    fun bytes(b: ByteArray) {
        ensure(b.size)
        b.copyInto(buf, size)
        size += b.size
    }

    fun u32(v: Long) {
        ensure(4)
        for (s in 24 downTo 0 step 8) buf[size++] = (v ushr s).toByte()
    }

    fun i64(v: Long) {
        ensure(8)
        for (s in 56 downTo 0 step 8) buf[size++] = (v ushr s).toByte()
    }

    /** Unsigned LEB128. */
    fun varint(v: Long) {
        require(v >= 0) { "negative varint" }
        var x = v
        while (x >= 0x80) {
            byte(((x and 0x7F) or 0x80).toInt())
            x = x ushr 7
        }
        byte(x.toInt())
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)

    /** Overwrites 4 bytes at [at] (to fill in a length after the fact). */
    fun putU32At(at: Int, v: Long) {
        for ((k, s) in (24 downTo 0 step 8).withIndex()) buf[at + k] = (v ushr s).toByte()
    }

    fun crc(from: Int, to: Int = size): Long = Crc32.of(buf, from, to - from)
}

/** Reads what [ByteWriter] wrote; every overrun or impossible value is reported as corruption. */
class ByteReader(private val buf: ByteArray, var pos: Int = 0, private val end: Int = buf.size) {
    val remaining: Int get() = end - pos

    private fun need(n: Int) {
        if (n < 0 || pos + n > end) throw DbCorruptException("unexpected end of data")
    }

    fun byte(): Int {
        need(1)
        return buf[pos++].toInt() and 0xFF
    }

    fun bytes(n: Int): ByteArray {
        need(n)
        return buf.copyOfRange(pos, pos + n).also { pos += n }
    }

    fun u32(): Long {
        need(4)
        var v = 0L
        repeat(4) { v = (v shl 8) or (buf[pos++].toLong() and 0xFF) }
        return v
    }

    fun i64(): Long {
        need(8)
        var v = 0L
        repeat(8) { v = (v shl 8) or (buf[pos++].toLong() and 0xFF) }
        return v
    }

    fun varint(): Long {
        var shift = 0
        var v = 0L
        while (true) {
            if (shift > 63) throw DbCorruptException("varint too long")
            val b = byte()
            v = v or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return v
            shift += 7
        }
    }

    fun count(): Int {
        val v = varint()
        // A varint of ten bytes can be negative.
        if (v < 0 || v > remaining) throw DbCorruptException("count larger than the data")
        return v.toInt()
    }
}

/** Binary encoding of values, operations, WAL records and snapshots. Format version 1. */
object Codec {
    private const val T_NULL = 0
    private const val T_INT = 1
    private const val T_TEXT = 2
    private const val T_BLOB = 3
    private const val T_FALSE = 4
    private const val T_TRUE = 5

    private const val OP_CREATE = 1
    private const val OP_DROP = 2
    private const val OP_PUT = 3
    private const val OP_DELETE = 4
    private const val OP_COUNTER = 5

    /** First 8 bytes of a snapshot (the main DB file). */
    val SNAPSHOT_MAGIC: ByteArray = "PDKTDB\u0000\u0001".encodeToByteArray()

    /** First 8 bytes of the WAL file. */
    val WAL_MAGIC: ByteArray = "PDKTWAL\u0001".encodeToByteArray()

    /** First 16 bytes of every SQLite 3 database file. */
    val SQLITE_MAGIC: ByteArray = "SQLite format 3\u0000".encodeToByteArray()

    fun writeValue(w: ByteWriter, v: SqlValue) {
        when (v) {
            SqlValue.Null -> w.byte(T_NULL)
            is SqlValue.Int -> { w.byte(T_INT); w.i64(v.value) }
            is SqlValue.Text -> {
                val b = v.value.encodeToByteArray()
                w.byte(T_TEXT); w.varint(b.size.toLong()); w.bytes(b)
            }
            is SqlValue.Blob -> { w.byte(T_BLOB); w.varint(v.size.toLong()); w.bytes(v.raw) }
            is SqlValue.Bool -> w.byte(if (v.value) T_TRUE else T_FALSE)
        }
    }

    fun readValue(r: ByteReader): SqlValue = when (val t = r.byte()) {
        T_NULL -> SqlValue.Null
        T_INT -> SqlValue.Int(r.i64())
        T_TEXT -> {
            val b = r.bytes(r.count())
            val s = try {
                b.decodeToString(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                throw DbCorruptException("invalid UTF-8 in stored text")
            }
            SqlValue.Text(s)
        }
        T_BLOB -> SqlValue.Blob(r.bytes(r.count()))
        T_FALSE -> SqlValue.FALSE
        T_TRUE -> SqlValue.TRUE
        else -> throw DbCorruptException("unknown value tag $t")
    }

    fun writeValues(w: ByteWriter, vs: List<SqlValue>) {
        w.varint(vs.size.toLong())
        for (v in vs) writeValue(w, v)
    }

    fun readValues(r: ByteReader): List<SqlValue> {
        val n = r.count()
        return List(n) { readValue(r) }
    }

    private fun writeDirections(w: ByteWriter, d: List<Boolean>) {
        w.varint(d.size.toLong())
        for (b in d) w.byte(if (b) 1 else 0)
    }

    private fun readDirections(r: ByteReader): List<Boolean> {
        val n = r.count()
        return List(n) {
            when (r.byte()) {
                0 -> false
                1 -> true
                else -> throw DbCorruptException("bad key direction")
            }
        }
    }

    fun writeOp(w: ByteWriter, op: Op) {
        when (op) {
            is Op.CreateTree -> { w.byte(OP_CREATE); w.varint(op.tree.toLong()); writeDirections(w, op.descending) }
            is Op.DropTree -> { w.byte(OP_DROP); w.varint(op.tree.toLong()) }
            is Op.Put -> { w.byte(OP_PUT); w.varint(op.tree.toLong()); writeValues(w, op.key); writeValues(w, op.row) }
            is Op.Delete -> { w.byte(OP_DELETE); w.varint(op.tree.toLong()); writeValues(w, op.key) }
            is Op.SetCounter -> { w.byte(OP_COUNTER); w.varint(op.tree.toLong()); w.i64(op.value) }
        }
    }

    private fun treeId(r: ByteReader): Int {
        val v = r.varint()
        if (v < 1 || v > Int.MAX_VALUE) throw DbCorruptException("bad tree id")
        return v.toInt()
    }

    fun readOp(r: ByteReader): Op = when (val t = r.byte()) {
        OP_CREATE -> Op.CreateTree(treeId(r), readDirections(r))
        OP_DROP -> Op.DropTree(treeId(r))
        OP_PUT -> Op.Put(treeId(r), readValues(r), readValues(r))
        OP_DELETE -> Op.Delete(treeId(r), readValues(r))
        OP_COUNTER -> Op.SetCounter(treeId(r), r.i64())
        else -> throw DbCorruptException("unknown operation $t")
    }

    // --- WAL ---

    /** One record: [payload length u32][CRC-32 of payload u32][payload: seq i64, op count varint, ops]. */
    fun encodeWalRecord(seq: Long, ops: List<Op>): ByteArray {
        val w = ByteWriter()
        w.u32(0); w.u32(0)
        w.i64(seq)
        w.varint(ops.size.toLong())
        for (op in ops) writeOp(w, op)
        val len = w.size - 8
        w.putU32At(0, len.toLong())
        w.putU32At(4, w.crc(8))
        return w.toByteArray()
    }

    class WalRecord(val seq: Long, val ops: List<Op>, val end: Int)

    /**
     * Reads records from [bytes] starting at [from] (just after the magic). Stops at the first record
     * that is incomplete or fails its checksum: a crash can leave a torn record only at the end,
     * because each commit is fsynced before the next starts. [WalScan.validEnd] is where it stopped.
     */
    fun scanWal(bytes: ByteArray, from: Int): WalScan {
        val out = ArrayList<WalRecord>()
        var pos = from
        while (bytes.size - pos >= 8) {
            val head = ByteReader(bytes, pos)
            val len = head.u32()
            val crc = head.u32()
            if (len < 9 || len > bytes.size - pos - 8) break
            val start = pos + 8
            val end = start + len.toInt()
            if (Crc32.of(bytes, start, len.toInt()) != crc) break
            val r = ByteReader(bytes, start, end)
            val seq = r.i64()
            val n = r.count()
            val ops = List(n) { readOp(r) }
            if (r.remaining != 0) throw DbCorruptException("WAL record has trailing bytes")
            out += WalRecord(seq, ops, end)
            pos = end
        }
        return WalScan(out, pos)
    }

    class WalScan(val records: List<WalRecord>, val validEnd: Int)

    // --- snapshot ---

    /** magic, seq i64, tree count varint, trees (id, directions, counter, entry count, entries), CRC-32 of all before. */
    fun encodeSnapshot(state: StoreState): ByteArray {
        val w = ByteWriter(1 shl 16)
        w.bytes(SNAPSHOT_MAGIC)
        w.i64(state.seq)
        w.varint(state.trees.size.toLong())
        for (id in state.trees.keys.sorted()) {
            val t = state.trees.getValue(id)
            w.varint(id.toLong())
            writeDirections(w, t.descending)
            w.i64(t.counter)
            w.varint(t.data.size.toLong())
            for (e in t.data) {
                writeValues(w, e.key)
                writeValues(w, e.value)
            }
        }
        w.u32(w.crc(0))
        return w.toByteArray()
    }

    fun decodeSnapshot(bytes: ByteArray): StoreState {
        if (bytes.size < SNAPSHOT_MAGIC.size + 12 || !bytes.copyOf(SNAPSHOT_MAGIC.size).contentEquals(SNAPSHOT_MAGIC)) {
            throw DbCorruptException("not a database file of this format")
        }
        val body = bytes.size - 4
        val stored = ByteReader(bytes, body).u32()
        if (Crc32.of(bytes, 0, body) != stored) throw DbCorruptException("database file checksum mismatch")
        val r = ByteReader(bytes, SNAPSHOT_MAGIC.size, body)
        val seq = r.i64()
        val n = r.count()
        val trees = HashMap<Int, Tree>()
        repeat(n) {
            val id = treeId(r)
            val dirs = readDirections(r)
            val counter = r.i64()
            var data = PersistentSortedMap.empty<Key, Row>(KeyComparator(dirs.toBooleanArray()))
            val count = r.count()
            repeat(count) { data = data.put(readValues(r), readValues(r)) }
            if (data.size != count) throw DbCorruptException("duplicate keys in tree $id")
            if (trees.put(id, Tree(id, dirs, data, counter)) != null) throw DbCorruptException("duplicate tree $id")
        }
        if (r.remaining != 0) throw DbCorruptException("trailing bytes in database file")
        if (StoreState.SCHEMA_TREE !in trees) throw DbCorruptException("schema tree missing")
        return StoreState(trees, seq)
    }
}
