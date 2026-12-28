package diary.lib.zip

/*
 * ZIP archives (PLAN.md 2.2, 2.6): a reader for the import (central directory, ZIP64, STORED and
 * DEFLATE, with limits against ZIP bombs) and a writer for the export and the backup (the same two
 * methods, ZIP64 when needed).
 * Encrypted and multi-volume archives are not supported.
 */

/** Random access to the bytes of an archive (a file on the JVM, a byte array in tests). */
interface RandomAccess {
    val size: Long
    /** Reads exactly [len] bytes at [position] into [buf], or throws. */
    fun readFully(position: Long, buf: ByteArray, off: Int = 0, len: Int = buf.size - off)
}

class ByteArrayAccess(private val bytes: ByteArray) : RandomAccess {
    override val size: Long get() = bytes.size.toLong()
    override fun readFully(position: Long, buf: ByteArray, off: Int, len: Int) {
        if (position < 0 || position > bytes.size - len) throw ZipException("read past the end of the archive")
        bytes.copyInto(buf, off, position.toInt(), position.toInt() + len)
    }
}

data class ZipLimits(
    val maxEntries: Int = 100_000,
    /** Sum of the uncompressed sizes the central directory declares. */
    val maxTotalUncompressed: Long = 8L * 1024 * 1024 * 1024,
    /** Largest uncompressed / compressed ratio for entries over 1 MiB (DEFLATE cannot exceed ~1032). */
    val maxRatio: Int = 200,
) {
    internal fun ratioTooHigh(size: Long, compressedSize: Long): Boolean =
        size > 1024 * 1024 && compressedSize > 0 && size / compressedSize > maxRatio
}

class ZipEntry internal constructor(
    /** The name as stored, decoded as UTF-8 (invalid bytes become U+FFFD). */
    val name: String,
    val method: Int,
    val crc: Long,
    val compressedSize: Long,
    val size: Long,
    internal val localHeaderOffset: Long,
    internal val flags: Int,
) {
    val isDirectory: Boolean get() = name.endsWith("/")
}

/** Reads the archive's central directory on construction; [read] decompresses one entry. */
class ZipReader(private val src: RandomAccess, private val limits: ZipLimits = ZipLimits()) {
    val entries: List<ZipEntry>

    init {
        entries = readCentralDirectory()
    }

    private fun bytes(pos: Long, n: Int) = ByteArray(n).also { src.readFully(pos, it) }

    private fun le16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, i: Int) = le16(b, i).toLong() or (le16(b, i + 2).toLong() shl 16)
    private fun le64(b: ByteArray, i: Int) = le32(b, i) or (le32(b, i + 4) shl 32)

    private fun readCentralDirectory(): List<ZipEntry> {
        val size = src.size
        if (size < 22) throw ZipException("not a ZIP archive")
        // The end record is in the last 22 + 65535 bytes (its comment is at most 65535 long).
        val tailLen = minOf(size, 22L + 65535).toInt()
        val tailStart = size - tailLen
        val tail = bytes(tailStart, tailLen)
        var eocd = -1
        for (i in tailLen - 22 downTo 0) {
            if (le32(tail, i) == 0x06054b50L && i + 22 + le16(tail, i + 20) <= tailLen) { eocd = i; break }
        }
        if (eocd < 0) throw ZipException("not a ZIP archive (no end of central directory)")
        if (le16(tail, eocd + 4) != 0 || le16(tail, eocd + 6) != 0) throw ZipException("multi-volume archives are not supported")
        var count = le16(tail, eocd + 10).toLong()
        var cdSize = le32(tail, eocd + 12)
        var cdOffset = le32(tail, eocd + 16)
        // ZIP64: a locator right before the end record points at the ZIP64 end record.
        val locPos = tailStart + eocd - 20
        if (locPos >= 0 && le32(bytes(locPos, 4), 0) == 0x07064b50L) {
            val loc = bytes(locPos, 20)
            val z64 = le64(loc, 8)
            if (z64 < 0 || z64 > size - 56) throw ZipException("bad ZIP64 locator")
            val rec = bytes(z64, 56)
            if (le32(rec, 0) != 0x06064b50L) throw ZipException("bad ZIP64 end record")
            count = le64(rec, 32)
            cdSize = le64(rec, 40)
            cdOffset = le64(rec, 48)
        }
        // ZIP64 numbers are 64 bits: they can be negative here, and sums of them can overflow.
        if (count < 0) throw ZipException("bad entry count")
        if (count > limits.maxEntries) throw ZipException("too many entries ($count)")
        if (cdOffset < 0 || cdSize < 0 || cdOffset > size - cdSize) throw ZipException("central directory outside the archive")
        if (cdSize > Int.MAX_VALUE) throw ZipException("central directory too large")
        val cd = bytes(cdOffset, cdSize.toInt())
        val out = ArrayList<ZipEntry>(count.toInt())
        var p = 0
        var total = 0L
        for (k in 0 until count) {
            if (p + 46 > cd.size || le32(cd, p) != 0x02014b50L) throw ZipException("bad central directory entry")
            val flags = le16(cd, p + 8)
            val method = le16(cd, p + 10)
            val crc = le32(cd, p + 16)
            var csize = le32(cd, p + 20)
            var usize = le32(cd, p + 24)
            val nameLen = le16(cd, p + 28)
            val extraLen = le16(cd, p + 30)
            val commentLen = le16(cd, p + 32)
            var offset = le32(cd, p + 42)
            val end = p + 46 + nameLen + extraLen + commentLen
            if (end > cd.size) throw ZipException("central directory entry overruns")
            val name = cd.decodeToString(p + 46, p + 46 + nameLen)
            // ZIP64 extended information: the fields that are 0xFFFFFFFF, in this order.
            var e = p + 46 + nameLen
            val extraEnd = e + extraLen
            while (e + 4 <= extraEnd) {
                val id = le16(cd, e)
                val len = le16(cd, e + 2)
                if (e + 4 + len > extraEnd) throw ZipException("bad extra field")
                if (id == 0x0001) {
                    var q = e + 4
                    fun next(): Long { if (q + 8 > e + 4 + len) throw ZipException("short ZIP64 field"); return le64(cd, q).also { q += 8 } }
                    if (usize == 0xFFFFFFFFL) usize = next()
                    if (csize == 0xFFFFFFFFL) csize = next()
                    if (offset == 0xFFFFFFFFL) offset = next()
                }
                e += 4 + len
            }
            if (flags and 1 != 0) throw ZipException("encrypted entries are not supported: $name")
            if (usize < 0 || csize < 0 || offset < 0 || offset >= size) throw ZipException("bad sizes for $name")
            if (limits.ratioTooHigh(usize, csize)) throw ZipException("suspicious compression ratio for $name")
            total += usize
            if (total > limits.maxTotalUncompressed) throw ZipException("archive expands to more than ${limits.maxTotalUncompressed} bytes")
            out += ZipEntry(name, method, crc, csize, usize, offset, flags)
            p = end
        }
        return out
    }

    /**
     * Decompresses [entry] into [out], checking its size and CRC; at most [maxBytes] (else
     * [ZipException]). Returns the size.
     */
    fun read(entry: ZipEntry, out: ByteOutput, maxBytes: Long = Long.MAX_VALUE): Long {
        if (entry.size > maxBytes) throw ZipException("${entry.name} is larger than $maxBytes bytes")
        val local = bytes(entry.localHeaderOffset, 30)
        if (le32(local, 0) != 0x04034b50L) throw ZipException("bad local header for ${entry.name}")
        val dataStart = entry.localHeaderOffset + 30 + le16(local, 26) + le16(local, 28)
        if (dataStart > src.size - entry.compressedSize) throw ZipException("data of ${entry.name} outside the archive")
        var pos = dataStart
        val end = dataStart + entry.compressedSize
        val input = ByteInput { buf, off, len ->
            if (pos >= end) -1 else {
                val n = minOf(len.toLong(), end - pos).toInt()
                src.readFully(pos, buf, off, n)
                pos += n
                n
            }
        }
        val crc = Crc32()
        var written = 0L
        val checked = ByteOutput { buf, off, len ->
            written += len
            if (written > entry.size) throw ZipException("${entry.name} is larger than its directory entry says")
            crc.update(buf, off, len)
            out.write(buf, off, len)
        }
        when (entry.method) {
            0 -> {
                if (entry.compressedSize != entry.size) throw ZipException("stored entry ${entry.name} has two sizes")
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf, 0, buf.size)
                    if (n < 0) break
                    checked.write(buf, 0, n)
                }
            }
            8 -> Inflater(input, minOf(maxBytes, entry.size)).inflate(checked)
            else -> throw ZipException("compression method ${entry.method} is not supported (${entry.name})")
        }
        if (written != entry.size) throw ZipException("${entry.name} is shorter than its directory entry says")
        if (crc.value != entry.crc) throw ZipException("CRC mismatch in ${entry.name}")
        return written
    }

    /** The whole entry in memory (for small ones: texts, single images). */
    fun readBytes(entry: ZipEntry, maxBytes: Long): ByteArray {
        if (entry.size > maxBytes) throw ZipException("${entry.name} is larger than $maxBytes bytes")
        val out = ByteArray(entry.size.toInt())
        var n = 0
        read(entry, { buf, off, len -> buf.copyInto(out, n, off, off + len); n += len }, maxBytes)
        return out
    }
}

/** Where the writer's bytes go, counting them (offsets in the archive are positions in this stream). */
fun interface ByteSinkOut {
    fun write(buf: ByteArray, off: Int, len: Int)
}

/**
 * Writes a ZIP archive (PLAN.md 2.2, "M9 の 6"). The caller says which entries to compress: images
 * already are. Each entry's sizes and CRC are known before it is written, so no data descriptors are
 * needed. ZIP64 records are added only where sizes, offsets or the entry count need
 * them. Names are UTF-8 (flag 0x800 when not ASCII). [dosTime] is the MS-DOS date and time.
 */
class ZipWriter(private val out: ByteSinkOut, private val dosTime: Long) {
    /** Sizes and offsets from this value on use ZIP64 fields (lowered only by tests). */
    internal var limit32 = 0xFFFFFFFFL
    internal var limit16 = 0xFFFF

    private class Central(val name: ByteArray, val utf8: Boolean, val method: Int, val crc: Long, val compressedSize: Long, val size: Long, val offset: Long)

    private val central = ArrayList<Central>()
    private var position = 0L
    private var finished = false

    private fun put(b: ByteArray) { out.write(b, 0, b.size); position += b.size }

    private class Buf {
        val b = ArrayList<Byte>()
        fun u16(v: Int) { b += v.toByte(); b += (v shr 8).toByte() }
        fun u32(v: Long) { for (k in 0 until 4) b += (v shr (8 * k)).toByte() }
        fun u64(v: Long) { for (k in 0 until 8) b += (v shr (8 * k)).toByte() }
        fun raw(x: ByteArray) { for (v in x) b += v }
        fun bytes() = b.toByteArray()
    }

    /**
     * Adds [data]. With [compress] it is compressed, unless that does not make it smaller or
     * [ZipReader] would take the result for a ZIP bomb: what is written here can always be read back.
     */
    fun add(name: String, data: ByteArray, compress: Boolean, crc: Long = Crc32.of(data)) {
        val size = data.size.toLong()
        val packed = if (compress) Deflater.deflate(data).takeIf { it.size < data.size && !ZipLimits().ratioTooHigh(size, it.size.toLong()) } else null
        write(name, if (packed != null) 8 else 0, size, crc, packed ?: data)
    }

    /** Writes an entry of [size] bytes, which are [bytes] with [method]: never more, so [size] alone decides about ZIP64. */
    private fun write(name: String, method: Int, size: Long, crc: Long, bytes: ByteArray) {
        val compressedSize = bytes.size.toLong()
        check(!finished)
        val nameBytes = name.encodeToByteArray()
        val utf8 = name.any { it.code > 0x7F }
        val offset = position
        val zip64 = size >= limit32
        val h = Buf()
        h.u32(0x04034b50); h.u16(if (zip64) 45 else 20); h.u16(if (utf8) 0x800 else 0); h.u16(method)
        h.u32(dosTime); h.u32(crc)
        h.u32(if (zip64) 0xFFFFFFFFL else compressedSize); h.u32(if (zip64) 0xFFFFFFFFL else size)
        h.u16(nameBytes.size); h.u16(if (zip64) 20 else 0)
        h.raw(nameBytes)
        if (zip64) { h.u16(1); h.u16(16); h.u64(size); h.u64(compressedSize) }
        put(h.bytes())
        put(bytes)
        central += Central(nameBytes, utf8, method, crc, compressedSize, size, offset)
    }

    fun finish() {
        check(!finished)
        finished = true
        val cdStart = position
        for (c in central) {
            val needSize = c.size >= limit32
            val needOffset = c.offset >= limit32
            val extra = Buf()
            if (needSize || needOffset) {
                extra.u16(1); extra.u16((if (needSize) 16 else 0) + (if (needOffset) 8 else 0))
                if (needSize) { extra.u64(c.size); extra.u64(c.compressedSize) }
                if (needOffset) extra.u64(c.offset)
            }
            val e = extra.bytes()
            val h = Buf()
            h.u32(0x02014b50); h.u16(if (e.isNotEmpty()) 45 else 20); h.u16(if (e.isNotEmpty()) 45 else 20)
            h.u16(if (c.utf8) 0x800 else 0); h.u16(c.method); h.u32(dosTime); h.u32(c.crc)
            h.u32(if (needSize) 0xFFFFFFFFL else c.compressedSize); h.u32(if (needSize) 0xFFFFFFFFL else c.size)
            h.u16(c.name.size); h.u16(e.size); h.u16(0); h.u16(0); h.u16(0); h.u32(0)
            h.u32(if (needOffset) 0xFFFFFFFFL else c.offset)
            h.raw(c.name); h.raw(e)
            put(h.bytes())
        }
        val cdSize = position - cdStart
        val count = central.size
        val zip64 = count >= limit16 || cdStart >= limit32 || cdSize >= limit32
        if (zip64) {
            val z = Buf()
            val recPos = position
            z.u32(0x06064b50); z.u64(44); z.u16(45); z.u16(45); z.u32(0); z.u32(0)
            z.u64(count.toLong()); z.u64(count.toLong()); z.u64(cdSize); z.u64(cdStart)
            z.u32(0x07064b50); z.u32(0); z.u64(recPos); z.u32(1)
            put(z.bytes())
        }
        val end = Buf()
        end.u32(0x06054b50); end.u16(0); end.u16(0)
        end.u16(if (zip64) 0xFFFF else count); end.u16(if (zip64) 0xFFFF else count)
        end.u32(if (zip64) 0xFFFFFFFFL else cdSize); end.u32(if (zip64) 0xFFFFFFFFL else cdStart)
        end.u16(0)
        put(end.bytes())
    }

    companion object {
        /** MS-DOS date and time fields (local time) for a ZIP entry. */
        fun dosTime(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long {
            val date = ((year - 1980).coerceIn(0, 127) shl 9) or (month shl 5) or day
            val time = (hour shl 11) or (minute shl 5) or (second / 2)
            return (date.toLong() shl 16) or time.toLong()
        }
    }
}
