package com.hakios.vm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException

internal object WindowCatalog {
    fun preflight(context: Context): WindowPreflight? {
        if (!BuildConfig.USERSPACE) return null
        val index by lazy {
            context.assets.open("userspace/index.json").bufferedReader().use { JSONObject(it.readText()) }
        }
        return WindowPreflight(load(context)) { app, request ->
            val digest = index.getString(app.title.lowercase())
            val library = IpaLibrary(context.cacheDir.resolve("window-samples"))
            library.items()
            val sample = context.assets.open("userspace/${app.title}.ipa").use { library.prepare(it, request) }
            if (sample.sha256 != digest) {
                sample.close()
                error("内置示例与构建记录不匹配。")
            }
            sample
        }
    }

    fun available(context: Context, request: InstallRequest, shortcut: String? = null): List<WindowApp> {
        val catalog = preflight(context) ?: return emptyList()
        val samples = if (shortcut == null) WindowApp.samples else emptyList()
        val registered = catalog.apps.filter { !it.sample && (shortcut == null || AppShortcut.key(it) == shortcut) }
            .mapTo(mutableSetOf()) { it.bundle }
        if (registered.isEmpty()) return samples
        val store = IpaLibrary(context.noBackupFilesDir.resolve("ipa"))
        val imported = store.items().mapNotNull { item ->
            request.checkActive()
            val id = item.info?.id ?: return@mapNotNull null
            if (id !in registered) return@mapNotNull null
            catalog.check(item, request)?.matched
        }
        return imported.distinctBy { it.bundle } + samples
    }

    fun load(context: Context): List<WindowApp> {
        if (!BuildConfig.USERSPACE) return emptyList()
        val apps = try {
            context.assets.open("userspace/apps.json").bufferedReader().use { JSONArray(it.readText()) }
        } catch (_: FileNotFoundException) {
            return WindowApp.samples
        }
        val registered = List(apps.length()) { index ->
            val row = apps.getJSONObject(index)
            WindowApp.developer(row.getString("bundle"), row.getString("title"), row.getInt("width"),
                row.getInt("height"), row.getString("sha256"))
        }
        require(registered.distinctBy { it.bundle.lowercase() }.size == registered.size) { "应用清单包含重复的标识。" }
        return WindowApp.samples + registered
    }
}
