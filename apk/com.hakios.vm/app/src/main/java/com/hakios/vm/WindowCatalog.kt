package com.hakios.vm

import android.content.Context
import org.json.JSONArray
import java.io.FileNotFoundException

internal object WindowCatalog {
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
