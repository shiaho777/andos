package com.hakios.vm

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.zip.ZipException

internal fun Intent.putInstallPlan(plan: InstallPlan) = apply {
    putExtra("installImage", plan.image)
    putExtra("installKind", plan.kind.name)
    putExtra("installContainer", plan.container)
    putExtra("installGeneration", plan.generation)
    putExtra("installRelease", plan.release)
    putExtra("installBuild", plan.build)
}

internal fun Intent.installPlan(): InstallPlan? {
    val image = getStringExtra("installImage") ?: return null
    val kind = InstallKind.entries.singleOrNull { it.name == getStringExtra("installKind") } ?: return null
    val container = getStringExtra("installContainer")
    if ((kind == InstallKind.INSTALL) != (container == null)) return null
    return InstallPlan(image, kind, container, getLongExtra("installGeneration", -1),
        getStringExtra("installRelease"), getStringExtra("installBuild"))
}

internal fun InstallBatch.resultIntent() = Intent().apply {
    putExtra("batchCount", items.size)
    openIndex?.let { putExtra("batchOpen", it) }
    items.forEachIndexed { index, item ->
        val data = Intent().putInstallPlan(checkNotNull(item.plan))
            .putExtra("ipaId", item.id).putExtra("ipaDigest", item.sha256)
            .putExtra("installBytes", checkNotNull(item.installBytes)).putExtra("requiresMetal", item.requiresMetal)
            .putExtra("prefersMetal", item.prefersMetal)
        putExtra("batch$index", data.extras)
    }
}

internal fun Intent.installBatch(): InstallBatch? {
    val count = getIntExtra("batchCount", 0)
    if (count !in 2..InstallBatch.LIMIT) return null
    val items = (0 until count).map { index ->
        val data = Intent().putExtras(getBundleExtra("batch$index") ?: return null)
        IpaSelection(data.getStringExtra("ipaId") ?: return null, data.getStringExtra("ipaDigest") ?: return null,
            data.getLongExtra("installBytes", 0).takeIf { it > 0 } ?: return null,
            plan = data.installPlan() ?: return null, requiresMetal = data.getBooleanExtra("requiresMetal", false),
            prefersMetal = data.getBooleanExtra("prefersMetal", false))
    }
    val open = if (hasExtra("batchOpen")) getIntExtra("batchOpen", -1) else null
    return runCatching { InstallBatch(items, open) }.getOrNull()
}

@Suppress("DEPRECATION")
internal fun Intent.ipaUris(): List<Uri> {
    val limit = InstallBatch.LIMIT
    val files: List<*> = try {
        val clip = clipData
        when {
            action == Intent.ACTION_SEND_MULTIPLE && hasExtra(Intent.EXTRA_STREAM) ->
                getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM).orEmpty()
            action == Intent.ACTION_SEND && hasExtra(Intent.EXTRA_STREAM) ->
                listOfNotNull(getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM))
            clip != null -> {
                require(clip.itemCount <= limit) { "一次最多导入 $limit 个 IPA。" }
                List(clip.itemCount) { clip.getItemAt(it).uri }
            }
            action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE -> emptyList<Uri>()
            else -> listOfNotNull(data)
        }
    } catch (error: RuntimeException) {
        if (error is IllegalArgumentException) throw error
        throw IllegalArgumentException("无法读取文件列表，请重新选择。", error)
    }
    require(files.size in 1..limit) { "请选择 1 到 $limit 个 IPA 文件。" }
    val uris = files.map {
        require(it is Uri && it.scheme == "content" && !it.authority.isNullOrEmpty()) { "请选择可读取的 IPA 文件。" }
        it
    }
    require(uris.distinct().size == uris.size) { "文件重复，请重新选择。" }
    return uris
}

class IpaActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val store by lazy { IpaLibrary(File(noBackupFilesDir, "ipa")) }
    private val primary = 0xffb8d6ff.toInt()
    private val muted = 0xffaebbd0.toInt()
    private val panel = 0xff191f2b.toInt()
    private lateinit var items: LinearLayout
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var choose: Button
    private lateinit var switchList: Button
    private var showingInstalled = false
    private var largestFirst = false
    private lateinit var cancel: Button
    private lateinit var meter: ProgressBar
    private var job: InstallRequest? = null
    private var export: PreparedExport? = null
    private data class Home(val bundle: String, val name: String)
    private var homeTarget: Home? = null
    private var documentTarget: SavedApp? = null
    private var review: IpaLibrary.Import? = null
    private var dialog: AlertDialog? = null
    private val allowTransfer by lazy {
        callingActivity == ComponentName(this, MainActivity::class.java) && intent.getBooleanExtra("hasSystem", false)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val content = column().apply { setPadding(dp(22), dp(22), dp(22), dp(32)) }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label("IPA 应用包", 25f, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(action("返回") { finish() })
        content.addView(header)
        switchList = action("查看 iOS 已安装应用") {
            if (showingInstalled) refresh() else installed()
        }
        if (allowTransfer) content.addView(switchList, row(14))
        content.addView(label("长按文件可多选，一次最多导入 ${InstallBatch.LIMIT} 个 IPA。应用包保存在 HakiOS 私有目录中，已安装应用随 iOS 数据盘保存。"), row(12))
        choose = action("选择 IPA 文件", true) {
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1)
            } catch (_: ActivityNotFoundException) {
                message("没有找到系统文件选择器。", true)
            }
        }
        content.addView(choose, row(22))
        meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        cancel = action("取消操作") {
            job?.cancel()
            cancel.isEnabled = false
            message("正在取消…")
        }
        status = label("").apply { visibility = View.GONE }
        title = label("", 15f, muted, true)
        items = column()
        content.addView(meter, row(10))
        content.addView(status, row(10))
        content.addView(cancel, row(10))
        content.addView(title, row(24))
        content.addView(items, row(4))
        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xff0d111a.toInt())
            addView(content)
        })
    }

    override fun onResume() {
        super.onResume()
        if (AppShortcut.peek() != null) {
            if (allowTransfer && job == null && dialog == null && export == null && documentTarget == null) {
                finish()
                return
            }
            AppShortcut.take()
            message("请先完成当前操作，再点击桌面快捷方式。", true)
            return
        }
        if (job != null || dialog != null || export != null) return
        if (showingInstalled) return installed()
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return refresh()
        val shared = runCatching { intent.ipaUris() }
        intent.action = null
        refresh {
            shared.onFailure { message(it.message ?: "请重新分享 IPA 文件。", true) }.onSuccess { files ->
                val title = if (files.size == 1) "检查分享的文件？" else "检查分享的 ${files.size} 个文件？"
                show(AlertDialog.Builder(this).setTitle(title)
                    .setMessage("将读取文件并检查应用信息。确认导入前可以取消。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("检查文件") { _, _ -> inspect(files) })
            }
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == 6) {
            val home = homeTarget
            homeTarget = null
            if (result != RESULT_OK) return
            val uri = data?.data
            if (uri?.scheme != "content" || home == null || job != null) {
                message("恢复已中断，请重新选择应用和备份。", true)
            } else homePassword(home, uri)
            return
        }
        if (code == 3 || code == 5) {
            val app = documentTarget
            documentTarget = null
            if (result != RESULT_OK) return
            val uri = data?.data
            if (app == null || uri?.scheme != "content" || job != null) {
                message("导入已中断，请重新选择应用和文件。", true)
            } else if (code == 5) backupPassword(app, uri) else inspectDocuments(app, uri)
            return
        }
        if (code == 2 || code == 4) {
            val target = if (code == 4) "加密备份" else "文档 ZIP"
            val prepared = export
            export = null
            val uri = data?.data
            if (prepared == null || result != RESULT_OK || uri?.scheme != "content" || job != null) {
                prepared?.close()
                if (result == RESULT_OK) message("导出已中断，请重新选择应用和保存位置。", true)
                return
            }
            runJob("正在写入$target…", true, { request ->
                prepared.use {
                    try {
                        request.checkActive()
                        val output = checkNotNull(contentResolver.openOutputStream(uri, "wt")) { "无法打开保存位置。" }
                        output.use { prepared.writeTo(it, request) }
                    } catch (error: IOException) {
                        throw IllegalStateException("写入失败，目标${target}可能不完整。请检查可用空间。", error)
                    }
                }
            }, cancelledText = "已取消导出，目标${target}可能不完整。") {
                message(if (code == 4) "已加密备份「${prepared.title}」的 ${prepared.count} 个文件。"
                    else "已导出「${prepared.title}」的 ${prepared.count} 个文档。")
            }
            return
        }
        if (code == 1 && result == RESULT_OK && job == null) {
            runCatching { requireNotNull(data) { "请重新选择 IPA 文件。" }.ipaUris() }
                .onSuccess(::inspect).onFailure { message(it.message ?: "请从文件选择器选择 IPA。", true) }
        }
    }

    private data class Review(val pending: IpaLibrary.Import, val checks: List<WindowPreflight.Result?>) :
        AutoCloseable by pending

    private fun inspect(files: List<Uri>) {
        runJob("正在读取并校验 IPA…", true, { request ->
            var last = 0L
            val pending = store.prepareImport(files.size, request, open = { index ->
                checkNotNull(contentResolver.openInputStream(files[index])) { "无法打开文件。" }
            }, fileName = { index ->
                contentResolver.query(files[index], arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }) { index, bytes ->
                val now = SystemClock.elapsedRealtime()
                if (bytes == 0L || now - last >= 200) {
                    last = now
                    runOnUiThread {
                        if (job === request && !request.cancelled) {
                            val position = if (files.size > 1) " ${index + 1}/${files.size}" else ""
                            message("正在校验 IPA$position · ${size(bytes)}")
                        }
                    }
                }
            }
            try {
                val preflight = WindowCatalog.preflight(this)
                Review(pending, pending.entries.map { preflight?.check(it, request) })
            } catch (error: Throwable) {
                pending.close()
                throw error
            }
        }) { (pending, checks) ->
            review = pending
            val entries = pending.entries
            val count = entries.size
            val replacements = entries.count { it.previous != null }
            val title = when {
                count > 1 -> "确认导入 $count 个应用包？"
                replacements > 0 -> "替换应用包"
                else -> "确认导入"
            }
            val details = buildString {
                if (count > 1) {
                    append("新增 ${count - replacements} 个，替换 $replacements 个，共 ${size(entries.sumOf { it.bytes })}。")
                    append("只保存本地副本，不会改动 iOS 存档。\n\n")
                }
                entries.forEachIndexed { index, entry ->
                    val info = entry.info
                    val old = entry.previous
                    if (index != 0) append("\n\n")
                    if (count > 1) append("${index + 1}. ${if (old == null) "新增" else "替换"} · ")
                    append("${info.name}\n${info.id}\n${description(info, entry.bytes)}")
                    if (old != null) append("\n将替换本地副本（${old.info?.versionText ?: size(old.bytes)}）。")
                    info.compatibilityNote?.let { append("\n\n$it") }
                    checks[index]?.let { append("\n\n${it.message}") }
                    append("\n\nSHA-256\n${entry.sha256}")
                }
                append("\n\n请仅导入来源可信的应用包。")
            }
            val confirm = when {
                replacements == 0 -> "导入"
                count == 1 -> "替换"
                else -> "导入并替换"
            }
            fun save(install: Boolean) {
                review = null
                runJob("正在保存…", false, { pending.use { it.save() } }) {
                    message(if (count == 1) "已导入 ${entries.single().info.name}" else "已导入 $count 个应用包，替换 $replacements 个。")
                    refresh { files ->
                        if (!install) return@refresh
                        val selected = entries.map { entry ->
                            files.singleOrNull { it.info == entry.info && it.bytes == entry.bytes } ?: run {
                                message("本地应用包已变更，请重新选择。", true)
                                return@refresh
                            }
                        }
                        if (count == 1) reviewInstall(selected.single(), entries.single().sha256)
                        else reviewBatch(selected, entries.map { it.sha256 })
                    }
                }
            }
            val builder = AlertDialog.Builder(this).setTitle(title).setMessage(details)
                .setNegativeButton("取消", null)
                .setPositiveButton(confirm) { _, _ -> save(false) }
            if (allowTransfer && entries.all { canInstall(it.info) }) {
                builder.setNeutralButton(if (replacements > 0) "替换并核对安装" else "导入并核对安装") { _, _ -> save(true) }
            }
            show(builder)
        }
    }

    private fun canInstall(info: IpaInfo) = info.unsupportedPlatform == null && !info.id.startsWith("com.apple.", true)

    private fun select(file: IpaLibrary.Item, plan: InstallPlan? = null, userspace: Boolean = false,
                       openAfterInstall: Boolean = false, startNow: Boolean = false, digest: String? = null) {
        runJob("正在核对应用包…", true, { request ->
            store.select(file, plan != null) { request.cancelled }.also {
                check(digest == null || digest == it.sha256) { "应用包已变更，请重新选择。" }
            }
        }) {
            val data = Intent().putExtra("ipaId", it.id).putExtra("ipaDigest", it.sha256)
            if (plan != null) data.putInstallPlan(plan)
            data.putExtra("requiresMetal", it.requiresMetal).putExtra("prefersMetal", it.prefersMetal)
            if (userspace) data.putExtra("userspace", true)
            if (openAfterInstall) data.putExtra("openAfterInstall", true)
            if (startNow) data.putExtra("startNow", true)
            it.installBytes?.let { bytes -> data.putExtra("installBytes", bytes) }
            setResult(RESULT_OK, data)
            finish()
        }
    }

    private fun storageEstimate(files: List<IpaLibrary.Item>, inventory: AppInventory): String {
        val incoming = files.sumOf { it.payload ?: return "" }
        val storage = inventory.storage
        val replaced = if (storage == null) 0L else files.sumOf { file ->
            inventory.find(checkNotNull(file.info).id)?.let { storage[it].bundle } ?: 0L
        }
        val available = storage?.free ?: (SavedApps.SLOT - SavedApps.BLOCK)
        val remaining = available + replaced - incoming
        return buildString {
            append("应用文件展开后约 ${size(incoming)}")
            if (replaced > 0) append("，将替换约 ${size(replaced)} 的旧应用文件")
            append("。")
            if (remaining < 0) {
                append("预计超出单份存档容量 ${size(-remaining)}，可能无法保存。建议先释放空间或减少安装数量。")
            } else {
                append("预计存档还可用 ${size(remaining)}，未计入新增系统和应用数据。")
            }
        }
    }

    private fun installDetails(local: IpaInfo, inventory: AppInventory, plan: InstallPlan): String {
        val kind = plan.kind
        return buildString {
            append("${local.name}\n${local.id}\n\n")
            inventory.find(local.id)?.let { append("已安装  ${it.info.versionText}\n") }
            append("本地包  ${local.versionText}\n\n")
            local.compatibilityNote?.let { append("$it\n\n") }
            if (local.prefersMetal) append("检测到 Metal 着色器或框架依赖，建议用支持 Metal 的版本启动。\n\n")
            if (local.requiresMetal) append(if (BuildConfig.METAL_BOARD) "此应用需要 Metal。打开时请选择「Metal 启动」。\n\n"
                else "此应用需要 Metal。当前版本没有 Metal 启动镜像，安装后可能无法显示画面。\n\n")
            append(when (kind) {
                InstallKind.INSTALL -> "请仅安装可信来源的应用包。"
                InstallKind.UPDATE -> "将用本地 IPA 更新已安装应用，无需先卸载。"
                InstallKind.REINSTALL -> "版本号相同，重新安装会替换应用。"
                InstallKind.OLDER -> "本地版本较旧，可能无法读取新版保存的数据。请先备份重要数据。"
                InstallKind.REPLACE -> "无法判断新旧版本，继续会替换已安装应用。请先核对来源。"
            })
        }
    }

    private fun chooseBatch(files: List<IpaLibrary.Item>) {
        val labels = files.map { file ->
            val info = checkNotNull(file.info)
            "${info.name} · ${info.versionText}\n${info.id}"
        }
        val checked = BooleanArray(files.size)
        fun update(button: Button) {
            val count = checked.count { it }
            button.text = "核对所选（$count）"
            button.isEnabled = count in 2..InstallBatch.LIMIT
        }
        show(AlertDialog.Builder(this).setTitle("批量安装 · 选择 2 至 ${InstallBatch.LIMIT} 个应用")
            .setMultiChoiceItems(labels.toTypedArray(), checked) { d, index, value ->
                checked[index] = value
                update((d as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE))
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("核对所选") { _, _ ->
                reviewBatch(files.filterIndexed { index, _ -> checked[index] })
            })
        update(checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE))
    }

    private fun reviewBatch(files: List<IpaLibrary.Item>, digests: List<String>? = null) {
        runJob("正在核对存档和 ${files.size} 个应用的版本…", true, { request ->
            val inventory = QemuLauncher(this).installedApps(measure = true) { request.cancelled }
            inventory to files.map { inventory.plan(checkNotNull(it.info)) }
        }) { (inventory, plans) ->
            val details = files.indices.joinToString("\n\n") { index ->
                val plan = plans[index]
                "${index + 1}. ${plan.kind.label} · " + installDetails(checkNotNull(files[index].info), inventory, plan)
            }
            val estimate = storageEstimate(files, inventory)
            val choices = listOf("全部安装后停留在桌面") + files.mapIndexed { index, file ->
                "打开 ${index + 1}. ${checkNotNull(file.info).name}"
            }
            val launch = Spinner(this).apply {
                adapter = ArrayAdapter(this@IpaActivity, android.R.layout.simple_spinner_item, choices).also {
                    it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
            }
            fun submit(now: Boolean) {
                val openIndex = (launch.selectedItemPosition - 1).takeIf { it in files.indices }
                runJob("正在校验所选 IPA…", true, { request ->
                    InstallBatch(files.mapIndexed { index, file ->
                        store.select(file, true) { request.cancelled }.copy(plan = plans[index]).also {
                            check(digests == null || digests[index] == it.sha256) { "应用包已变更，请重新选择。" }
                        }
                    }, openIndex)
                }) { batch ->
                    setResult(RESULT_OK, batch.resultIntent().putExtra("startNow", now))
                    finish()
                }
            }
            show(AlertDialog.Builder(this).setTitle("确认批量安装 ${files.size} 个应用？")
                .setMessage("$details\n\n$estimate\n\n按以上顺序安装。任一项失败将结束本次启动，整批更改均不保存。全部成功后可自动打开一个应用，请保存并退出。")
                .setView(launch)
                .setNegativeButton("取消", null)
                .setNeutralButton("立即批量安装") { _, _ -> submit(true) }
                .setPositiveButton("安排批量安装") { _, _ -> submit(false) })
        }
    }

    private fun reviewInstall(file: IpaLibrary.Item, digest: String? = null) {
        runJob("正在核对已安装应用版本…", true, { request ->
            QemuLauncher(this).installedApps(measure = true) { request.cancelled }
        }) { confirmInstall(file, it, digest) }
    }

    private fun confirmInstall(file: IpaLibrary.Item, inventory: AppInventory, digest: String? = null) {
        val local = checkNotNull(file.info)
        val plan = try {
            inventory.plan(local)
        } catch (error: IllegalStateException) {
            message(error.message.orEmpty(), true)
            return
        }
        val kind = plan.kind
        val details = installDetails(local, inventory, plan) + "完成后请保存并退出。\n\n" +
            storageEstimate(listOf(file), inventory)
        val open = CheckBox(this).apply { text = "下次启动安装成功后自动打开" }
        show(AlertDialog.Builder(this).setTitle(if (kind == InstallKind.INSTALL) "安装到当前 iOS？" else "${kind.label}？")
            .setView(column().apply {
                setPadding(dp(18), dp(4), dp(18), 0)
                addView(open)
            })
            .setMessage(details)
            .setNegativeButton("取消", null)
            .setNeutralButton("立即${kind.label}并打开") { _, _ ->
                select(file, plan, openAfterInstall = true, startNow = true, digest = digest)
            }
            .setPositiveButton("安排${kind.label}") { _, _ ->
                select(file, plan, openAfterInstall = open.isChecked, digest = digest)
            })
    }

    private fun dataBackup(app: SavedApp) {
        show(AlertDialog.Builder(this).setTitle("备份与恢复")
            .setMessage("${app.info.name} · ${app.info.versionText}\n${app.info.id}\n\n备份包含文档、设置和应用支持文件，不含缓存、临时文件、钥匙串、共享容器或 IPA。重装后需使用相同的应用版本和构建号。")
            .setNegativeButton("取消", null)
            .setNeutralButton("从文件恢复") { _, _ ->
                try {
                    documentTarget = app
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 5)
                } catch (_: ActivityNotFoundException) {
                    documentTarget = null
                    message("没有找到系统文件选择器。", true)
                }
            }
            .setPositiveButton("创建备份") { _, _ -> backupPassword(app, null) })
    }

    private fun askPassword(name: String, creating: Boolean, proceed: (CharArray) -> Unit) {
        val fields = column().apply { setPadding(dp(24), dp(4), dp(24), dp(4)) }
        fun field(text: String) = EditText(this).apply {
            hint = text
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            isSaveEnabled = false
            fields.addView(this, row(4))
        }
        val first = field(if (creating) "备份密码（8 至 256 位）" else "备份密码")
        val confirm = if (creating) field("再次输入密码") else null
        val prompt = AlertDialog.Builder(this)
            .setTitle(if (creating) "设置备份密码" else "解锁应用备份")
            .setMessage(if (creating) "请妥善保管密码。忘记密码将无法恢复「$name」的备份。"
                else "请只恢复自己创建并信任的备份。核对内容后再确认替换。")
            .setView(fields)
            .setNegativeButton("取消", null)
            .setPositiveButton(if (creating) "加密备份" else "核对备份", null)
            .setOnDismissListener {
                first.text.clear()
                confirm?.text?.clear()
                if (dialog === it) dialog = null
            }.show()
        dialog = prompt
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (first.length() !in 8..256) {
                first.error = "请输入 8 至 256 位密码"
            } else if (confirm != null && !android.text.TextUtils.equals(first.text, confirm.text)) {
                confirm.error = "两次输入的密码不同"
            } else {
                val password = CharArray(first.length())
                first.text.getChars(0, password.size, password, 0)
                prompt.dismiss()
                proceed(password)
            }
        }
    }

    private fun saveBackup(prepared: PreparedExport, name: String) {
        export = prepared
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, name), 4)
        } catch (_: ActivityNotFoundException) {
            prepared.close()
            export = null
            message("没有找到系统文件选择器。", true)
        }
    }

    private fun backupPassword(app: SavedApp, uri: Uri?) {
        askPassword(app.info.name, uri == null) { password ->
            if (uri == null) {
                runJob("正在核对并加密应用数据…", true, { request ->
                    try {
                        QemuLauncher(this).exportBackup(app, password, request)
                    } finally {
                        password.fill('\u0000')
                    }
                }) { saveBackup(it, "${app.info.id}-${app.generation}.hkbackup") }
            } else {
                runJob("正在解密并核对应用备份…", true, { request ->
                    try {
                        QemuLauncher(this).inspectBackup(app, uri, password, request)
                    } finally {
                        password.fill('\u0000')
                    }
                }) { confirmBackup(it) }
            }
        }
    }

    private fun chooseHomeBackup(home: Home) {
        try {
            homeTarget = home
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 6)
        } catch (_: ActivityNotFoundException) {
            homeTarget = null
            message("没有找到系统文件选择器。", true)
        }
    }

    private fun homePassword(home: Home, uri: Uri?) {
        askPassword(home.name, uri == null) { password ->
            if (uri == null) {
                runJob("正在加密无 KVM 应用数据…", true, { request ->
                    try {
                        QemuLauncher(this).exportHome(home.bundle, home.name, password, request)
                    } finally {
                        password.fill('\u0000')
                    }
                }) { saveBackup(it, "${home.bundle}-userspace.hkbackup") }
            } else {
                runJob("正在解密并核对无 KVM 备份…", true, { request ->
                    try {
                        QemuLauncher(this).inspectHome(home.bundle, uri, password, request)
                    } finally {
                        password.fill('\u0000')
                    }
                }) { confirmHome(home, it) }
            }
        }
    }

    private fun confirmHome(home: Home, backup: UserspaceBackup) {
        val created = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(backup.created))
        var saving = false
        dialog = AlertDialog.Builder(this).setTitle("替换无 KVM 应用数据？")
            .setMessage("${home.name}\n${home.bundle}\n$created\n\n备份包含 ${backup.count} 个文件（${size(backup.bytes)}）。" +
                "当前主目录中的 ${backup.replaced} 个持久文件（${size(backup.replacedBytes)}）将被替换，缓存和临时文件将清空。" +
                "请确认应用来源可信，且当前版本可以读取此备份。")
            .setNegativeButton("取消", null)
            .setPositiveButton("替换并恢复") { _, _ ->
                saving = true
                runJob("正在恢复无 KVM 应用数据…", true, { request ->
                    backup.use { QemuLauncher(this).restoreHome(it, request) }
                }) {
                    message("已恢复「${home.name}」的 ${backup.count} 个文件。")
                    refresh()
                }
            }
            .setOnDismissListener {
                if (!saving) backup.close()
                if (dialog === it) dialog = null
            }.show()
    }

    private fun confirmBackup(backup: AppBackup) {
        val info = backup.app.info
        val created = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(backup.created))
        var saving = false
        dialog = AlertDialog.Builder(this).setTitle("替换应用文档和设置？")
            .setMessage("${info.name} · ${info.versionText}\n${info.id}\n$created · 第 ${backup.generation} 代存档\n\n备份中有 ${backup.count} 个文件（${size(backup.bytes)}）。" +
                "现有的 ${backup.replaced} 个文件（${size(backup.replacedBytes)}）将全部替换，备份里没有的文档和设置也会删除。\n\n" +
                "将生成新一代存档，当前存档会成为上一代。缓存、临时文件和其他应用保持不变。")
            .setNegativeButton("取消", null)
            .setPositiveButton("替换并恢复") { _, _ ->
                saving = true
                runJob("正在恢复并校验新存档…", true, { request ->
                    backup.use { QemuLauncher(this).restoreBackup(it, request) }
                }) {
                    installed("已恢复「${info.name}」的 ${backup.count} 个文件，下次启动 iOS 时生效。")
                }
            }
            .setOnDismissListener {
                if (!saving) backup.close()
                if (dialog === it) dialog = null
            }.show()
    }

    private fun exportDocuments(app: SavedApp) {
        runJob("正在校验存档并整理文档…", true, { request ->
            QemuLauncher(this).exportDocuments(app, request)
        }) { prepared ->
            val info = app.info
            export = prepared
            var choosing = false
            dialog = AlertDialog.Builder(this).setTitle("导出应用文档？")
                .setMessage("${info.name}\n${info.id}\n${info.versionText} · 第 ${app.generation} 代存档\n\n" +
                    "Documents 中有 ${prepared.count} 个普通文件，共 ${size(prepared.bytes)}。不含设置、缓存或链接。\n\n" +
                    "ZIP 未加密，可能包含私人文档。请选择可信的保存位置。")
                .setNegativeButton("取消", null)
                .setPositiveButton("选择保存位置") { _, _ ->
                    try {
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                            .putExtra(Intent.EXTRA_TITLE, "${info.id}-documents-${app.generation}.zip"), 2)
                        choosing = true
                    } catch (_: ActivityNotFoundException) {
                        message("没有找到系统文件选择器。", true)
                    }
                }
                .setOnDismissListener {
                    dialog = null
                    if (!choosing) {
                        prepared.close()
                        export = null
                    }
                }.show()
        }
    }

    private fun chooseDocuments(app: SavedApp) {
        try {
            documentTarget = app
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip"), 3)
        } catch (_: ActivityNotFoundException) {
            documentTarget = null
            message("没有找到系统文件选择器。", true)
        }
    }

    private fun inspectDocuments(app: SavedApp, uri: Uri) {
        runJob("正在检查文档 ZIP 和目标存档…", true, { request ->
            QemuLauncher(this).inspectDocuments(app, uri, request)
        }) { prepared ->
            var saving = false
            val overwrite = prepared.replaced
            val note = if (overwrite > 0) "同名文件将被覆盖，建议先导出现有文档。" else "现有文档会保留。"
            dialog = AlertDialog.Builder(this).setTitle("导入应用文档？")
                .setMessage("${app.info.name}\n${app.info.id}\n\n将向 Documents 导入 ${size(prepared.bytes)}，" +
                    "新增 ${prepared.count - overwrite} 个文件，覆盖 $overwrite 个。$note\n\n" +
                    "ZIP 不含应用身份信息，请核对目标应用。确认后将生成新存档，下次启动 iOS 时生效。")
                .setNegativeButton("取消", null)
                .setPositiveButton(if (overwrite > 0) "覆盖并导入" else "确认导入") { _, _ ->
                    saving = true
                    runJob("正在写入并校验新存档…", true, { request ->
                        prepared.use { QemuLauncher(this).importDocuments(it, request) }
                    }) {
                        installed("已向「${app.info.name}」导入 ${prepared.count} 个文档，下次启动 iOS 时生效。")
                    }
                }
                .setOnDismissListener {
                    if (!saving) prepared.close()
                    dialog = null
                }.show()
        }
    }

    private fun installed(notice: String? = null) {
        runJob("正在核对系统镜像和 iOS 存档…", true, { request ->
            val icons = mutableMapOf<SavedApp, Bitmap>()
            val inventory = QemuLauncher(this).installedApps(measure = true, icon = { app, bytes ->
                val bitmap = AppIcon.decode(bytes)
                if (bitmap != null) icons[app] = bitmap
                bitmap != null
            }) { request.cancelled }
            Triple(inventory, store.items().associateBy { it.info?.id }, icons)
        }) { (inventory, files, icons) ->
            notice?.let { message(it) }
            showingInstalled = true
            switchList.text = "返回本地 IPA 应用包"
            choose.visibility = View.GONE
            renderInstalled(inventory, files, icons)
        }
    }

    private fun storageDetails(app: SavedApp, storage: SaveStorage, local: Long?) {
        val usage = storage[app]
        val details = buildString {
            appendLine("${app.info.name} · 第 ${app.generation} 代存档")
            appendLine(app.info.id)
            appendLine()
            appendLine("应用包　${usage.bundle?.let(::size) ?: "无法确认"}")
            val data = usage.data
            if (data != null) {
                appendLine("文档　　${size(data.documents)}")
                appendLine("缓存　　${size(data.caches)}")
                appendLine("其他数据　${size(data.other)}")
            } else appendLine("无法唯一确认数据目录，未统计应用数据。")
            usage.total?.let { appendLine("合计　　${size(it)}（$it 字节）") }
            appendLine()
            append("仅计入存档中应用包和私有数据目录的普通文件。")
            if (local != null) append("\nAndroid 本地 IPA 另占 ${size(local)}。")
        }
        val builder = AlertDialog.Builder(this).setTitle("存储明细").setMessage(details).setPositiveButton("知道了", null)
        val caches = usage.data?.caches ?: 0L
        if (caches > 0) builder.setNeutralButton("清理缓存") { _, _ ->
            confirmCacheClear(app, storage, caches)
        }
        if (usage.data != null) builder.setNegativeButton("重置数据") { _, _ ->
            inspectReset(app, storage)
        }
        show(builder)
    }

    private fun inspectRestore(app: SavedApp, storage: SaveStorage) {
        runJob("正在校验两代存档和应用数据…", true, { request ->
            QemuLauncher(this).inspectRestore(app, storage, request)
        }) { restore ->
            fun summary(data: AppDataRestore.Contents) =
                "${data.files} 个文件（${size(data.bytes)}）、${data.folders} 个文件夹、${data.links} 个链接"
            val source = app.generation - 1
            show(AlertDialog.Builder(this).setTitle("恢复「${app.info.name}」的私有数据？")
                .setMessage("${app.info.id}\n${app.info.versionText}\n\n" +
                    "当前第 ${app.generation} 代 · ${summary(restore.current)}\n" +
                    "恢复第 $source 代 · ${summary(restore.source)}\n\n" +
                    "此应用的文档、设置、缓存及其他私有数据将被替换。仅当前存在的文件会被删除。应用本身、其他应用、共享目录和钥匙串保持当前状态。\n\n" +
                    "新存档会覆盖整个第 $source 代，其他应用将无法再从该代恢复。当前第 ${app.generation} 代会保留。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认恢复") { _, _ ->
                    runJob("正在恢复应用数据并校验新存档…", true, { request ->
                        QemuLauncher(this).restoreData(restore, request)
                    }) {
                        installed("已恢复「${app.info.name}」第 $source 代的私有数据，下次启动 iOS 时生效。已安排的操作需重新选择。")
                    }
                })
        }
    }

    private fun inspectReset(app: SavedApp, storage: SaveStorage) {
        runJob("正在核对应用私有数据…", true, { request ->
            QemuLauncher(this).inspectReset(app, storage, request)
        }) { reset ->
            val contents = reset.contents
            show(AlertDialog.Builder(this).setTitle("重置「${app.info.name}」的数据？")
                .setMessage("${app.info.id} · 第 ${app.generation} 代存档\n\n" +
                    "将删除此应用的文档、设置、缓存及其他私有数据。共 ${contents.files} 个文件（${size(contents.bytes)}）、" +
                    "${contents.folders} 个文件夹和 ${contents.links} 个链接。请先导出重要文档。\n\n" +
                    "保留已安装的应用、本地 IPA、共享目录和钥匙串。重置会生成新存档，已安排的应用操作需重新选择。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认重置") { _, _ ->
                    runJob("正在重置应用数据并校验新存档…", true, { request ->
                        QemuLauncher(this).resetData(reset, request)
                    }) {
                        installed("已重置「${app.info.name}」的私有数据，应用仍已安装。")
                    }
                })
        }
    }

    private fun confirmCacheClear(app: SavedApp, storage: SaveStorage, bytes: Long) {
        show(AlertDialog.Builder(this).setTitle("清理「${app.info.name}」的缓存？")
            .setMessage("${app.info.id} · 第 ${app.generation} 代存档\n\n" +
                "将删除 Library/Caches 中的普通文件，共 ${size(bytes)}。离线内容可能需要重新下载。文档和设置会保留。\n\n" +
                "清理后会生成新存档，已安排的应用操作需重新选择。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认清理") { _, _ ->
                runJob("正在清理缓存并校验新存档…", true, { request ->
                    QemuLauncher(this).clearCache(app, storage, request)
                }) { count ->
                    installed("已清理「${app.info.name}」的 ${count} 个缓存文件，共 ${size(bytes)}。")
                }
            })
    }

    private fun renderInstalled(inventory: AppInventory, files: Map<String?, IpaLibrary.Item>, icons: Map<SavedApp, Bitmap>) {
        val storage = inventory.storage
        val apps = if (largestFirst && storage != null) storage.largestFirst(inventory.apps) else inventory.apps
        title.text = "已安装 · ${apps.size}"
        items.removeAllViews()
        if (storage != null) {
            items.addView(label("第 ${storage.generation} 代存档 · 剩余 ${size(storage.free)}", 16f, Color.WHITE, true), row(8))
            items.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = (storage.used * max / storage.capacity).toInt()
                progressTintList = ColorStateList.valueOf(primary)
            }, row(6))
            items.addView(label("已用 ${size(storage.used)} / ${size(storage.capacity)}，含系统数据和存档记录。", 14f), row(4))
        }
        if (apps.isEmpty()) items.addView(label("当前系统存档中没有用户应用。"), row(10))
        if (apps.size > 1 && storage != null) {
            items.addView(action(if (largestFirst) "按名称排序" else "按占用从大到小排序") {
                largestFirst = !largestFirst
                renderInstalled(inventory, files, icons)
            }, row(8))
        }
        for (app in apps) {
            val info = app.info
            val card = column().apply {
                background = shape(panel)
                setPadding(dp(16), dp(14), dp(16), dp(12))
            }
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val artwork = icons[app]
            if (artwork != null) addIcon(line, artwork)
            line.addView(label(info.name, 18f, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
            fun selectApp(operation: AppOperation, now: Boolean = false) {
                setResult(RESULT_OK, Intent().putExtra("ipaId", info.id).putExtra("appOperation", operation.name)
                    .putExtra("appContainer", app.container).putExtra("appImage", app.image)
                    .putExtra("appGeneration", app.generation).putExtra("requiresMetal", info.requiresMetal)
                    .putExtra("prefersMetal", info.prefersMetal).putExtra("startNow", now))
                finish()
            }
            line.addView(action("卸载") {
                show(AlertDialog.Builder(this).setTitle("下次启动时卸载？")
                    .setMessage("${info.name}\n${info.id}\n\n将删除当前 iOS 中的应用和应用数据。Android 本地 IPA 会保留。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("安排卸载") { _, _ ->
                        selectApp(AppOperation.REMOVE)
                    })
            })
            card.addView(line)
            card.addView(label(info.id, 14f))
            card.addView(label(info.versionText + info.metalLabel?.let { " · $it" }.orEmpty(), 14f, primary), row(6))
            storage?.get(app)?.let { usage ->
                val total = usage.total?.let(::size) ?: "未能完整统计"
                card.addView(action("占用 $total · 查看明细") {
                    storageDetails(app, storage, files[info.id]?.bytes)
                }, row(4))
            }
            card.addView(action("立即启动并打开", true) { selectApp(AppOperation.OPEN, true) }, row(10))
            card.addView(action("下次启动时打开") { selectApp(AppOperation.OPEN) }, row(10))
            card.addView(action("添加到 Android 桌面") {
                runCatching { AppShortcut.pin(this, app, artwork) }
                    .onSuccess { message(it) }
                    .onFailure { message(it.message ?: "无法添加快捷方式，请检查桌面设置。", true) }
            }, row(6))
            card.addView(action("导出文档") { exportDocuments(app) }, row(6))
            card.addView(action("导入文档") { chooseDocuments(app) }, row(6))
            if (storage?.get(app)?.data != null) {
                card.addView(action("备份与恢复") { dataBackup(app) }, row(6))
            }
            if (storage != null && storage.generation > 1 && storage[app].data != null) {
                card.addView(action("从上一代恢复数据") { inspectRestore(app, storage) }, row(6))
            }
            files[info.id]?.let { file ->
                val local = checkNotNull(file.info)
                local.compatibilityNote?.let { card.addView(label("本地包 · $it", 14f, 0xffffcc8a.toInt()), row(8)) }
                if (local.unsupportedPlatform != null) return@let
                val kind = InstallKind.forPackage(local, info)
                val note = when (kind) {
                    InstallKind.UPDATE -> "可更新"
                    InstallKind.OLDER -> "本地版本较旧"
                    InstallKind.REINSTALL -> "版本相同"
                    else -> "本地 IPA"
                }
                card.addView(label("$note · ${local.versionText}", 14f, primary), row(12))
                card.addView(action("下次启动时${kind.label}") { confirmInstall(file, inventory) }, row(4))
            }
            items.addView(card, row(10))
        }
    }

    private fun addIcon(line: LinearLayout, artwork: Bitmap) {
        line.addView(ImageView(this).apply {
            setImageBitmap(artwork)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(9).toFloat()
            }
            clipToOutline = true
        }, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) })
    }

    private fun clearRuntimeCache(home: Home?, bytes: Long) {
        val title = home?.let { "清除「${it.name}」的缓存？" } ?: "清除无 KVM 系统库缓存？"
        val description = if (home == null) "下次启动时将从系统镜像重新准备系统库和字体。"
            else "仅清空 Library/Caches 和 tmp，保留文档、偏好设置和 IPA。"
        show(AlertDialog.Builder(this).setTitle(title)
            .setMessage("缓存大小为 ${size(bytes)}。$description")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除缓存") { _, _ ->
                runJob("正在清除缓存…", false, { QemuLauncher(this).clearUserspaceCache(home?.bundle) }) {
                    message("已清除缓存。")
                    refresh()
                }
            })
    }

    private fun refresh(after: (Set<IpaLibrary.Item>) -> Unit = {}) {
        val icons = IpaArtwork()
        runJob(null, false, { request ->
            val preflight = WindowCatalog.preflight(this)
            val inventory = if (preflight != null) QemuLauncher(this).userspaceInventory(request) else null
            val checks = store.items(icons).associateWith { preflight?.check(it, request) }
            Triple(checks, preflight?.apps.orEmpty(), inventory)
        }) { (checks, catalog, inventory) ->
            val saved = inventory?.homes.orEmpty()
            val files = checks.keys
            showingInstalled = false
            switchList.text = "查看 iOS 已安装应用"
            choose.visibility = View.VISIBLE
            title.text = "已导入 · ${files.size}"
            items.removeAllViews()
            if (allowTransfer) {
                val candidates = files.filter { file ->
                    file.info?.let(::canInstall) == true
                }
                if (candidates.size >= 2) items.addView(action("批量安装或更新") { chooseBatch(candidates) }, row(10))
            }
            if (files.isEmpty()) items.addView(label("还没有应用包。也可以从文件管理器分享 IPA 到 HakiOS。"), row(12))
            for (file in files) {
                val info = file.info
                val card = column().apply {
                    background = shape(panel)
                    setPadding(dp(16), dp(14), dp(16), dp(10))
                }
                val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                if (info != null) icons[file.file]?.let { addIcon(line, it) }
                val name = info?.name ?: "文件损坏"
                line.addView(label(name, 18f, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
                line.addView(action("删除") {
                    show(AlertDialog.Builder(this).setTitle("删除应用包？")
                        .setMessage("只删除 HakiOS 中的「$name」副本。源文件和应用数据会保留。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除") { _, _ ->
                            runJob("正在删除…", false, { store.remove(file) }) {
                                message("已删除应用包")
                                refresh()
                            }
                        })
                })
                card.addView(line)
                card.addView(label(info?.id ?: file.file.name, 14f))
                card.addView(label(description(info, file.bytes), 14f, primary), row(6))
                info?.compatibilityNote?.let { card.addView(label(it, 14f, 0xffffcc8a.toInt()), row(6)) }
                val result = checks[file]
                val window = result?.matched
                if (result != null) {
                    card.addView(label(result.message, 14f, if (window == null) muted else 0xff88e1c2.toInt()), row(6))
                }
                if (allowTransfer && info != null && info.unsupportedPlatform == null) {
                    if (window != null) {
                        card.addView(action("核对并运行 · 无 KVM（实验）", true) {
                            if (window.sample) select(file, userspace = true)
                            else show(AlertDialog.Builder(this).setTitle("运行已登记的开发应用？")
                                .setMessage(window.trustMessage)
                                .setNegativeButton("取消", null)
                                .setPositiveButton("核对并运行") { _, _ -> select(file, userspace = true) })
                        }, row(12))
                    }
                    if (window != null && !window.sample) {
                        card.addView(action("添加无 KVM 桌面快捷方式") {
                            runCatching { AppShortcut.pin(this, window, icons[file.file]) }
                                .onSuccess { message(it) }
                                .onFailure { message(it.message ?: "无法添加快捷方式。", true) }
                        }, row(6))
                    }
                    if (inventory != null && window != null && !window.sample && window.bundle !in saved) {
                        card.addView(action("从无 KVM 备份恢复") {
                            chooseHomeBackup(Home(window.bundle, window.title))
                        }, row(6))
                    }
                    if (canInstall(info)) card.addView(action("安装或更新", window == null) {
                        reviewInstall(file)
                    }, row(12))
                }
                if (allowTransfer && info != null) {
                    card.addView(action("仅传入临时目录") { select(file) }, row(6))
                }
                items.addView(card, row(10))
            }
            if (inventory == null && catalog.isNotEmpty()) {
                items.addView(label("无 KVM 应用正在使用数据目录。退出后可管理备份和缓存。", 14f, muted), row(14))
            }
            if (inventory != null && inventory.libraries > 0) {
                items.addView(action("清除无 KVM 系统库缓存 · ${size(inventory.libraries)}") {
                    clearRuntimeCache(null, inventory.libraries)
                }, row(16))
            }
            if (saved.isNotEmpty()) {
                items.addView(label("无 KVM 应用数据", 16f, Color.WHITE, true), row(18))
                for ((bundle, usage) in saved) {
                    val name = catalog.find { it.bundle == bundle }?.title ?: bundle
                    val home = Home(bundle, name)
                    items.addView(label("$name · 数据 ${size(usage.data)} · 缓存 ${size(usage.cache)}", 14f, primary), row(12))
                    if (usage.cache > 0) items.addView(action("清除「$name」的缓存") {
                        clearRuntimeCache(home, usage.cache)
                    }, row(6))
                    items.addView(action("备份与恢复「$name」") {
                        show(AlertDialog.Builder(this).setTitle("无 KVM 应用数据")
                            .setMessage("$name\n$bundle\n\n备份包含主目录中的文档和设置，不含缓存、临时文件、IPA 或虚拟机存档。恢复时须匹配应用标识。")
                            .setNegativeButton("取消", null)
                            .setNeutralButton("从文件恢复") { _, _ -> chooseHomeBackup(home) }
                            .setPositiveButton("创建备份") { _, _ -> homePassword(home, null) })
                    }, row(8))
                    items.addView(action("清除「$name」的数据") {
                        show(AlertDialog.Builder(this).setTitle("清除无 KVM 应用数据？")
                            .setMessage("$name\n$bundle\n\n将永久删除这个应用在无 KVM 模式下保存的数据。IPA 和虚拟机数据会保留。")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("清除") { _, _ ->
                                runJob("正在清除…", false, { QemuLauncher(this).clearUserspaceData(bundle) }) {
                                    message("已清除「$name」的数据")
                                    refresh()
                                }
                            })
                    }, row(8))
                }
            }
            after(files)
        }
    }

    private fun show(builder: AlertDialog.Builder) {
        dialog = builder.setOnDismissListener {
            if (dialog !== it) return@setOnDismissListener
            review?.close()
            review = null
            dialog = null
        }.show()
    }

    private fun <T> runJob(text: String?, canCancel: Boolean, work: (InstallRequest) -> T,
                           cancelledText: String = "操作已取消", done: (T) -> Unit) {
        val request = InstallRequest()
        job = request
        switchList.isEnabled = false
        choose.isEnabled = false
        items.visibility = View.GONE
        cancel.visibility = if (canCancel) View.VISIBLE else View.GONE
        cancel.isEnabled = true
        meter.visibility = if (text != null) View.VISIBLE else View.GONE
        if (text != null) message(text)
        executor.execute {
            val result = runCatching { work(request) }
            runOnUiThread {
                if (isDestroyed || isFinishing || request.cancelled) {
                    (result.getOrNull() as? AutoCloseable)?.close()
                    if (isDestroyed || isFinishing) return@runOnUiThread
                }
                job = null
                switchList.isEnabled = true
                meter.visibility = View.GONE
                cancel.visibility = View.GONE
                items.visibility = View.VISIBLE
                choose.isEnabled = true
                if (text != null) message("")
                if (request.cancelled) message(cancelledText)
                else result.onSuccess(done).onFailure { error ->
                    val reason = when (error) {
                        is SecurityException -> "没有文件读写权限，请重新选择。"
                        is ZipException -> "文件损坏或使用了不支持的压缩格式。"
                        is IOException -> "无法读写文件，请检查文件和可用空间。"
                        is IllegalArgumentException, is IllegalStateException -> error.message
                        else -> null
                    }
                    message(reason ?: "无法处理该文件，请检查应用包。", true)
                }
            }
        }
    }

    override fun onDestroy() {
        job?.cancel()
        dialog?.dismiss()
        review?.close()
        export?.close()
        executor.shutdown()
        super.onDestroy()
    }

    private fun message(value: String, error: Boolean = false) {
        status.text = value
        status.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
        status.setTextColor(if (error) 0xffffcc8a.toInt() else 0xff88e1c2.toInt())
    }

    private fun description(info: IpaInfo?, bytes: Long) = listOfNotNull(
        info?.versionText, info?.minimumOS?.takeIf { info.unsupportedPlatform == null }?.let { "iOS $it+" }, size(bytes),
        info?.libraryCount?.takeIf { it > 0 }?.let { "已检查 $it 个依赖库" },
        info?.metalLabel).joinToString("  ·  ")

    private fun size(bytes: Long) = Formatter.formatFileSize(this, bytes)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun row(gap: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) }
    private fun shape(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(15).toFloat()
    }

    private fun label(value: String, size: Float = 15f, color: Int = muted, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, 1.12f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun action(value: String, prominent: Boolean = false, click: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = if (prominent) 16f else 14f
        minWidth = dp(64)
        minHeight = dp(48)
        setTextColor(if (prominent) 0xff0d2443.toInt() else primary)
        background = RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape(if (prominent) primary else panel), null)
        setOnClickListener { click() }
    }
}
