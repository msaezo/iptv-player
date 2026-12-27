package es.msaezo.iptv.data

/**
 * Finds items of a big list by a text key without a HashMap: it only stores positions
 * (8 bytes or so per key instead of about 50), which matters with tens of thousands of titles.
 *
 * [keys] hands every key of an item to its second argument; [matches] checks one key.
 */
class HashIndex<T>(
    private val items: List<T>,
    keyCount: Int,
    private val matches: (T, String) -> Boolean,
    keys: (T, (String) -> Unit) -> Unit,
) {
    private val table: IntArray
    private val mask: Int

    init {
        var size = 16
        while (size < keyCount * 2) size *= 2
        table = IntArray(size)
        mask = size - 1
        for (i in items.indices) keys(items[i]) { key ->
            var s = slot(key)
            while (table[s] != 0) s = (s + 1) and mask
            table[s] = i + 1
        }
    }

    private fun slot(key: String): Int {
        val h = key.hashCode() * -0x61c88647
        return (h xor (h ushr 16)) and mask
    }

    /** The first item of the list with this key. */
    fun first(key: String): T? {
        var s = slot(key)
        while (table[s] != 0) {
            val item = items[table[s] - 1]
            if (matches(item, key)) return item
            s = (s + 1) and mask
        }
        return null
    }

    /** Every item with this key, in list order. */
    fun all(key: String): List<T> {
        val out = ArrayList<T>(2)
        var s = slot(key)
        while (table[s] != 0) {
            val item = items[table[s] - 1]
            if (matches(item, key)) out += item
            s = (s + 1) and mask
        }
        return out
    }
}
