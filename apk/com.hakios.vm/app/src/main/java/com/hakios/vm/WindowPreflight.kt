package com.hakios.vm

import java.io.InterruptedIOException

internal class WindowPreflight(
    val apps: List<WindowApp>,
    private val reference: (WindowApp, InstallRequest) -> IpaLibrary.Pending
) {
    data class Result(val message: String, val matched: WindowApp? = null)

    fun check(entry: IpaLibrary.Pending, request: InstallRequest) =
        check(entry.info, request, { entry.sha256 }) { it.matchesContents(entry) { request.cancelled } }

    fun check(item: IpaLibrary.Item, request: InstallRequest) =
        check(item.info, request, {
            item.file.inputStream().use { IpaTransfer.hash(it) { request.cancelled }.hex() }
        }) { it.matchesContents(item.file) { request.cancelled } }

    private fun check(info: IpaInfo?, request: InstallRequest, digest: () -> String,
                      matches: (IpaLibrary.Pending) -> Boolean): Result? {
        if (info == null || info.unsupportedPlatform != null) return null
        request.checkActive()
        val app = apps.singleOrNull { it.bundle == info.id }
            ?: return Result("无 KVM · 此构建未登记该应用")
        return try {
            if (app.sample) {
                val same = reference(app, request).use { sample ->
                    check(sample.info.id == app.bundle)
                    matches(sample)
                }
                if (same) Result("无 KVM · 与内置示例内容一致", app)
                else Result("无 KVM · 文件与内置示例不同，请导入原版示例。")
            } else if (digest() == app.digest) {
                Result("无 KVM · 与已登记的开发版本一致", app)
            } else {
                Result("无 KVM · 与登记版本不同，请核对 IPA 的 SHA-256（应以 ${app.digest!!.take(12)} 开头）。")
            }
        } catch (error: InterruptedIOException) {
            throw error
        } catch (_: Exception) {
            request.checkActive()
            Result("无 KVM · 无法核对应用包，请检查文件和运行时。")
        }
    }
}
