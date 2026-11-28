package app.dslrphoto

/**
 * Menyimpan item yang dipilih. Tidak bergantung pada Android sehingga mudah diuji.
 */
class SelectionState<K> {
    private val items = LinkedHashSet<K>()

    val count: Int get() = items.size

    fun isSelected(key: K): Boolean = key in items

    /** @return true bila sekarang terpilih. */
    fun toggle(key: K): Boolean = if (items.remove(key)) false else items.add(key)

    /** Menambah semua [keys] ke pilihan. */
    fun selectAll(keys: Collection<K>) {
        items.addAll(keys)
    }

    /** Pilihan diganti persis dengan [keys] (mis. "Pilih semua JPG"). */
    fun replaceWith(keys: Collection<K>) {
        items.clear()
        items.addAll(keys)
    }

    fun clear() = items.clear()

    fun allSelected(keys: Collection<K>): Boolean = keys.isNotEmpty() && items.containsAll(keys)

    fun retainOnly(keys: Collection<K>) {
        items.retainAll(keys.toSet())
    }

    fun snapshot(): Set<K> = items.toSet()
}
