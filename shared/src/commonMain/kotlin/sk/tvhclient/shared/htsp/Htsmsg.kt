package sk.tvhclient.shared.htsp

/**
 * HTSMSG binary serialization (Tvheadend HTSP). Ported from the plugin (htsp.py).
 * Field: [type:1][nameLen:1][dataLen:4 BE] + name + data.
 * Message: [bodyLen:4 BE] + serialized map.
 * Types: MAP=1, S64=2 (int, little-endian min bytes), STR=3, BIN=4, LIST=5.
 */
internal object Htsmsg {
    /**
     * M673: BIN field as a slice of the message body (without a copy). The muxpkt payload (tens to
     * hundreds of kB for an HEVC keyframe) goes into TsMuxer straight from this slice; whoever needs a
     * standalone array (challenge, subtitles, teletext) calls [toByteArray].
     */
    class Bin(val data: ByteArray, val offset: Int, val length: Int) {
        fun toByteArray(): ByteArray = data.copyOfRange(offset, offset + length)
    }

    const val MAP = 1
    const val S64 = 2
    const val STR = 3
    const val BIN = 4
    const val LIST = 5

    /** The value can be: Long/Int, String, ByteArray, Map<String,Any?>, List<Any?>, Boolean. */
    private fun serField(name: String, value: Any?): ByteArray {
        val nb = name.encodeToByteArray()
        val (typ, data) = when (value) {
            is Boolean -> S64 to intMin(if (value) 1L else 0L)
            is Int -> S64 to intMin(value.toLong())
            is Long -> S64 to intMin(value)
            is ByteArray -> BIN to value
            is String -> STR to value.encodeToByteArray()
            is Map<*, *> -> MAP to serMap(value)
            is List<*> -> LIST to value.fold(ByteArray(0)) { acc, v -> acc + serField("", v) }
            else -> STR to (value?.toString() ?: "").encodeToByteArray()
        }
        val header = ByteArray(6)
        header[0] = typ.toByte()
        header[1] = nb.size.toByte()
        header[2] = (data.size ushr 24).toByte()
        header[3] = (data.size ushr 16).toByte()
        header[4] = (data.size ushr 8).toByte()
        header[5] = data.size.toByte()
        return header + nb + data
    }

    private fun serMap(d: Map<*, *>): ByteArray {
        var out = ByteArray(0)
        for ((k, v) in d) out += serField(k.toString(), v)
        return out
    }

    /** The whole message with a 4-byte BE length prefix. */
    fun serialize(msg: Map<String, Any?>): ByteArray {
        val body = serMap(msg)
        val len = ByteArray(4)
        len[0] = (body.size ushr 24).toByte()
        len[1] = (body.size ushr 16).toByte()
        len[2] = (body.size ushr 8).toByte()
        len[3] = body.size.toByte()
        return len + body
    }

    /** Minimal bytes of an integer, little-endian (LSB first) as _int_min. */
    private fun intMin(n: Long): ByteArray {
        if (n == 0L) return byteArrayOf(0)
        val out = ArrayList<Byte>()
        var v = n
        while (v != 0L) {
            out.add((v and 0xFF).toByte())
            v = v ushr 8
        }
        return out.toByteArray()
    }

    /** M454: a number from a range of the array without a copy. */
    private fun bin2intRange(b: ByteArray, off: Int, len: Int): Long {
        var n = 0L
        for (i in (off + len - 1) downTo off) {
            n = (n shl 8) or (b[i].toLong() and 0xFF)
        }
        return n
    }


    /**
     * MXM1 / MXN4: one String instance per field name. Every message used to get its own copy of
     * each of its field names ("channelId", "title", ...), and the async metadata keeps the
     * messages: on a server with 44 000 recordings that was over a million name strings held for
     * the whole session.
     *
     * MXN4: the name is looked up by its BYTES, so a known name costs no allocation at all (MXM1
     * still decoded a String for every field and then looked that up — during the initial sync of
     * such a server over a million short-lived strings). The table is a fixed open-addressing hash
     * table that is never changed once published: a new name publishes a copy with it added (that
     * happens once per distinct name — Tvheadend uses a few dozen), so the readers of several
     * connections can use it at the same time without a lock. At most [MAX_FIELD_NAMES] names are
     * kept (half the slots, so a probe always ends at a free slot); a name beyond that is simply
     * decoded each time. Two writers may lose each other's name — it is added by a later message.
     */
    private class NameTable(val keys: Array<ByteArray?>, val names: Array<String?>, val count: Int)

    private const val NAME_SLOTS = 1024          // a power of two
    private const val MAX_FIELD_NAMES = 512
    @kotlin.concurrent.Volatile private var nameTable = NameTable(arrayOfNulls<ByteArray>(NAME_SLOTS), arrayOfNulls<String>(NAME_SLOTS), 0)

    private fun fieldName(data: ByteArray, off: Int, len: Int): String {
        var h = 0
        for (i in off until off + len) h = h * 31 + data[i]
        val t = nameTable
        var slot = (h xor (h ushr 16)) and (NAME_SLOTS - 1)
        while (true) {
            val k = t.keys[slot] ?: break
            if (k.size == len) {
                var same = true
                for (i in 0 until len) {
                    if (k[i] != data[off + i]) { same = false; break }
                }
                if (same) {
                    val known = t.names[slot]
                    if (known != null) return known
                }
            }
            slot = (slot + 1) and (NAME_SLOTS - 1)
        }
        // not in the table: [slot] is the free slot the probe ended at
        val name = data.decodeToString(off, off + len)
        if (t.count < MAX_FIELD_NAMES) {
            val keys = t.keys.copyOf()
            val names = t.names.copyOf()
            keys[slot] = data.copyOfRange(off, off + len)
            names[slot] = name
            nameTable = NameTable(keys, names, t.count + 1)
        }
        return name
    }

    /** Deserializes the body of a map (without the length prefix). */
    fun deserializeMap(data: ByteArray): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return deser(data, false) as Map<String, Any?>
    }

    private fun deser(data: ByteArray, isList: Boolean): Any {
        // M833: only the container this call fills (both used to be allocated for every message)
        val resMap = if (isList) null else LinkedHashMap<String, Any?>()
        val resList = if (isList) ArrayList<Any?>() else null
        var pos = 0
        val n = data.size
        while (pos + 6 <= n) {
            val typ = data[pos].toInt() and 0xFF
            val nl = data[pos + 1].toInt() and 0xFF
            // dataLen as a Long (unsigned 32-bit) — via Int the highest bit would give
            // a negative number and break the check -> OOM in copyOfRange (crash on
            // corrupted/desynchronized data, e.g. leftovers from an old connection)
            val dl = (((data[pos + 2].toLong() and 0xFF) shl 24) or
                    ((data[pos + 3].toLong() and 0xFF) shl 16) or
                    ((data[pos + 4].toLong() and 0xFF) shl 8) or
                    (data[pos + 5].toLong() and 0xFF))
            pos += 6
            // Protection: both dl and nl must be non-negative and fit into the remaining data.
            // If not, the message is corrupted/desynchronized -> abort parsing
            // instead of trying to allocate a huge array (previously an OOM crash).
            // nl is 1 byte (0-255), dl up to 4 bytes. Both must be non-negative and
            // fit into the remaining data — otherwise the data is corrupted, abort.
            if (dl < 0 || nl < 0 || nl > n || pos.toLong() + nl + dl > n) break
            val dlInt = dl.toInt()
            // MXM1: list items carry no name; a map's field names are shared (see fieldName)
            val name = if (isList || nl == 0) "" else fieldName(data, pos, nl)
            pos += nl
            // M454: we make a copy ONLY where we really need one (the BIN payload
            // goes on into the muxer). STR/S64 are read directly from the original array and
            // nested MAP/LIST are parsed from a range — that saves one copy per
            // field; with muxpkt tens of kB extra went into the Large Object
            // Space and the GC then ran almost a second every 2-3 s.
            val start = pos
            pos += dlInt
            val v: Any? = when (typ) {
                STR -> data.decodeToString(start, start + dlInt)
                BIN -> Bin(data, start, dlInt)   // M673: without a copy — a slice of the message body
                S64 -> bin2intRange(data, start, dlInt)
                MAP -> deser(data.copyOfRange(start, start + dlInt), false)
                LIST -> deser(data.copyOfRange(start, start + dlInt), true)
                else -> data.copyOfRange(start, start + dlInt)
            }
            if (resList != null) resList.add(v) else resMap!![name] = v
        }
        return resList ?: resMap!!
    }
}
