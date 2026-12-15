package com.exmikupro.mio.cache

internal class MioLruCache<K, V>(private val capacity: Int) {
    private val entries = LinkedHashMap<K, V>(16, 0.75f, true)

    @Synchronized
    operator fun get(key: K): V? = entries[key]

    @Synchronized
    operator fun set(key: K, value: V) {
        entries[key] = value
        if (entries.size > capacity) {
            val oldest = entries.entries.iterator()
            oldest.next()
            oldest.remove()
        }
    }

    @Synchronized
    fun clear() = entries.clear()
}
