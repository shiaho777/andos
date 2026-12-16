package com.hakios.vm

internal enum class InstallKind(val label: String) {
    INSTALL("安装"), UPDATE("更新"), REINSTALL("重新安装"), OLDER("安装旧版"), REPLACE("替换");

    companion object {
        private fun compare(local: String?, installed: String?): Int? {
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

        fun forPackage(local: IpaInfo, installed: IpaInfo?): InstallKind {
            if (installed == null) return INSTALL
            require(local.id == installed.id) { "应用标识符不一致。" }
            if (local.version == null || installed.version == null) return REPLACE
            val release = compare(local.release, installed.release) ?: return REPLACE
            val order = if (release != 0) release else compare(local.build, installed.build) ?: return REPLACE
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
        val current = AppInventory(image, apps).find(id)
        check(current?.container == container && (current == null ||
            current.generation == generation && current.info.release == release && current.info.build == build)) {
            "iOS 存档或已安装应用已变更，请重新核对版本。"
        }
        state.image.checkUnchanged()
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
        val saved = find(local.id)
        return InstallPlan(image, InstallKind.forPackage(local, saved?.info), saved?.container,
            saved?.generation ?: 0, saved?.info?.release, saved?.info?.build)
    }
}
