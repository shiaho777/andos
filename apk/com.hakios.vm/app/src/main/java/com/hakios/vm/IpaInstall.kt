package com.hakios.vm

internal fun compareVersions(local: String?, installed: String?): Int? {
    if (local == null && installed == null) return 0
    fun parts(value: String?) = value?.split('.')?.takeIf { fields ->
        fields.all { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
    }?.map { it.trimStart('0') }
    val a = parts(local) ?: return null
    val b = parts(installed) ?: return null
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrNull(i).orEmpty()
        val y = b.getOrNull(i).orEmpty()
        if (x.length != y.length) return x.length.compareTo(y.length)
        if (x != y) return x.compareTo(y)
    }
    return 0
}

internal enum class InstallKind(val label: String) {
    INSTALL("安装"), UPDATE("更新"), REINSTALL("重新安装"), OLDER("安装旧版"), REPLACE("替换");

    companion object {
        fun forPackage(local: IpaInfo, installed: IpaInfo?): InstallKind {
            if (installed == null) return INSTALL
            require(local.id == installed.id) { "应用标识符不一致。" }
            if (local.version == null || installed.version == null) return REPLACE
            val release = compareVersions(local.release, installed.release) ?: return REPLACE
            val order = if (release != 0) release else compareVersions(local.build, installed.build) ?: return REPLACE
            return when {
                order > 0 -> UPDATE
                order < 0 -> OLDER
                else -> REINSTALL
            }
        }
    }
}

internal data class InstallPlan(val image: String, val kind: InstallKind, val container: String?,
                                val generation: Long, val release: String?, val build: String?) {
    init {
        require((kind == InstallKind.INSTALL) == (container == null))
    }

    fun verify(state: QemuState, id: String, cancelled: () -> Boolean) {
        check(image == state.image.sha256) { "系统镜像已更换，请重新选择应用。" }
        val apps = SavedApps.read(state.disk, image, cancelled)
        verify(AppInventory(image, apps), id)
        state.image.checkUnchanged()
    }

    fun verify(inventory: AppInventory, id: String) {
        check(inventory.image == image) { "系统镜像已更换，请重新选择应用。" }
        val current = inventory.find(id)
        check(current?.container == container && (current == null ||
            current.generation == generation && current.info.release == release && current.info.build == build)) {
            "iOS 存档或已安装应用已变更，请重新核对版本。"
        }
    }
}

internal class AppInventory(val image: String, val apps: List<SavedApp>, val storage: SaveStorage? = null) {
    fun find(id: String): SavedApp? {
        val matches = apps.filter { it.info.id.equals(id, ignoreCase = true) }
        check(matches.isEmpty() || matches.singleOrNull()?.info?.id == id) {
            "存档中存在重复或大小写不同的应用标识符，请在 iOS 中核对。"
        }
        return matches.singleOrNull()
    }

    fun plan(local: IpaInfo): InstallPlan {
        local.checkPlatform()
        val saved = find(local.id)
        return InstallPlan(image, InstallKind.forPackage(local, saved?.info), saved?.container,
            saved?.generation ?: 0, saved?.info?.release, saved?.info?.build)
    }
}

internal class InstallBatch(selected: List<IpaSelection>, val openIndex: Int? = null) : AppAction {
    val items = selected.toList()
    val openTarget get() = openIndex?.let { items[it] }

    init {
        require(items.size in 2..LIMIT) { "一次可批量安装 2 到 $LIMIT 个应用。" }
        require(openIndex == null || openIndex in items.indices) { "请选择批次中的一个应用。" }
        require(items.map { it.id.lowercase() }.distinct().size == items.size) { "应用标识符重复。" }
        require(items.all { it.install && !it.openAfterInstall && it.plan != null &&
            !it.id.startsWith("com.apple.", ignoreCase = true) }) { "批量安装只接受已确认的用户应用。" }
        require(items.all { it.plan?.image == items.first().plan?.image }) { "所选应用的系统镜像不同。" }
    }

    companion object {
        const val LIMIT = 16
    }
}
