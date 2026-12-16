package com.hakios.vm

internal data class AppDataSize(val documents: Long, val caches: Long, val other: Long) {
    val total get() = documents + caches + other
}

internal data class AppStorage(val bundle: Long?, val data: AppDataSize?) {
    val total get() = if (bundle != null && data != null) bundle + data.total else null
}

internal class SaveStorage(val head: SavedApps.Header, private val sizes: Map<SavedApp, AppStorage>) {
    val generation get() = head.generation
    val used get() = head.size
    val capacity = SavedApps.SLOT - SavedApps.BLOCK
    val free get() = capacity - used

    operator fun get(app: SavedApp) = sizes.getValue(app)

    fun largestFirst(apps: List<SavedApp>) = apps.sortedByDescending { get(it).total }
}

internal class StorageCounter {
    private class Contents {
        var documents = 0L
        var caches = 0L
        var other = 0L
    }

    private val bundles = mutableMapOf<String, Long>()
    private val data = mutableMapOf<String, Contents>()

    fun count(name: String, size: Long) {
        val bundle = name.startsWith(BUNDLE)
        if (!bundle && !name.startsWith(DATA)) return
        val prefix = if (bundle) BUNDLE else DATA
        val end = prefix.length + 36
        if (name.getOrNull(end) != '/') return
        if (bundle) {
            val id = name.substring(prefix.length, end)
            bundles[id] = (bundles[id] ?: 0L) + size
        } else {
            val contents = data.getOrPut(name.substring(0, end)) { Contents() }
            when {
                name.startsWith("Documents/", end + 1) -> contents.documents += size
                name.startsWith("Library/Caches/", end + 1) -> contents.caches += size
                else -> contents.other += size
            }
        }
    }

    fun finish(head: SavedApps.Header, apps: List<SavedApp>, owners: Map<String, String?>): SaveStorage {
        val roots = owners.entries.groupBy { it.value?.lowercase() }
        val ids = apps.groupingBy { it.info.id.lowercase() }.eachCount()
        val containers = apps.groupingBy { it.container.lowercase() }.eachCount()
        return SaveStorage(head, apps.associateWith { app ->
            val id = app.info.id.lowercase()
            val root = roots[id]?.singleOrNull()?.takeIf { ids[id] == 1 && it.value == app.info.id }
            val contents = root?.let { data[it.key] }
            val bundle = bundles[app.container]?.takeIf { containers[app.container.lowercase()] == 1 }
            AppStorage(bundle, contents?.let { AppDataSize(it.documents, it.caches, it.other) })
        })
    }

    private companion object {
        const val BUNDLE = "containers/Bundle/Application/"
        const val DATA = "mobile/Containers/Data/Application/"
    }
}
