package com.mytv.player

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    private data class FontSourceOption(
        val badge: String,
        val badgeColor: Int,
        val title: String,
        val subtitle: String,
        val shortcut: ShortcutItem,
        val rootPath: String,
        val startPath: String
    )

    private data class FontBrowserRow(
        val isUp: Boolean = false,
        val sourceOption: FontSourceOption? = null,
        val entry: MediaEntry? = null
    )

    private lateinit var qrConfigBtn: Button
    private lateinit var aboutBtn: Button
    private lateinit var recentSection: LinearLayout
    private lateinit var recentRow: LinearLayout
    private lateinit var gridView: GridView
    private lateinit var emptyHint: TextView

    private val shortcuts = mutableListOf<ShortcutItem>()
    private var lastSelectedGridPos: Int = -1
    private var needDefaultFocus: Boolean = true
    private var webServer: WebConfigServer? = null
    private var aboutServer: AboutLandingServer? = null
    private var qrDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        I18n.init(this)
        AnalyticsClient.init(application)
        setupUi()
        requestStoragePermissions()
        AppAboutManager.refreshAsync(this) { _, _, _ ->
            if (!isFinishing) updateAboutButtonBadge()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshRecent()
        refreshGrid()
        updateAboutButtonBadge()
        needDefaultFocus = true
        if (hasWindowFocus()) {
            triggerDefaultHomeFocusIfNeeded()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            triggerDefaultHomeFocusIfNeeded()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        webServer?.stop()
        aboutServer?.stop()
    }

    private fun triggerDefaultHomeFocusIfNeeded() {
        if (!needDefaultFocus) return
        needDefaultFocus = false
        qrConfigBtn.post { applyDefaultHomeFocus() }
    }

    /**
     * 首页默认焦点优先级：最近观看第 1 项 > 快捷文件夹第 1 项 > 扫码配置
     * 使用 requestFocusFromTouch() 兼容触控模式模拟器，同时不影响鼠标/触屏单击。
     */
    private fun applyDefaultHomeFocus() {
        when {
            recentRow.childCount > 0 -> {
                recentRow.getChildAt(0)?.requestFocusFromTouch()
            }
            shortcuts.isNotEmpty() -> {
                lastSelectedGridPos = 0
                gridView.requestFocusFromTouch()
                gridView.setSelection(0)
            }
            else -> {
                qrConfigBtn.requestFocusFromTouch()
            }
        }
    }

    private fun buildSectionTitle(main: String, hint: String): SpannableStringBuilder {
        val sb = SpannableStringBuilder(main)
        val start = sb.length
        sb.append(hint)
        sb.setSpan(ForegroundColorSpan(UiKit.TEXT_SECONDARY), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.75f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(UiKit.BG_ROOT)
            setPadding(
                UiKit.dp(this@MainActivity, 32),
                UiKit.dp(this@MainActivity, 20),
                UiKit.dp(this@MainActivity, 32),
                UiKit.dp(this@MainActivity, 18)
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 18))
        }

        topBar.addView(TextView(this).apply {
            text = I18n.appName()
            textSize = 26f
            setTextColor(UiKit.TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        fun addTopBtn(label: String, action: () -> Unit): Button {
            val btn = UiKit.tvButton(
                this,
                label,
                normalColor = UiKit.BG_CARD,
                onClick = action
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
            }
            topBar.addView(btn)
            return btn
        }

        qrConfigBtn = addTopBtn(I18n.t("扫码配置", "QR Config")) { showQrConfigDialog() }
        addTopBtn(I18n.t("+ 连接网络源", "+ Network")) { showAddRemoteDialog() }
        addTopBtn(I18n.t("+ 本地 / U盘", "+ Local / USB")) { showLocalFolderPicker() }
        addTopBtn(I18n.t("设置", "Settings")) { showSettingsDialog() }
        aboutBtn = addTopBtn(I18n.t("关于", "About")) { showAboutDialog() }
        updateAboutButtonBadge()
        root.addView(topBar)

        recentSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 28))
            visibility = View.GONE
        }
        recentSection.addView(TextView(this).apply {
            text = buildSectionTitle(
                I18n.t("最近观看", "Recently Watched"),
                I18n.t("（确定直接续播，菜单键/长按可清除）", "  (OK to resume, Menu/Long-press to clear)")
            )
            textSize = 17f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 9))
        })
        recentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        recentSection.addView(recentRow)
        root.addView(recentSection)

        root.addView(TextView(this).apply {
            text = buildSectionTitle(
                I18n.t("快捷文件夹", "Shortcut Folders"),
                I18n.t("（确定直接进入，菜单键/长按可管理）", "  (OK to open, Menu/Long-press to manage)")
            )
            textSize = 17f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 10))
        })

        emptyHint = TextView(this).apply {
            text = I18n.t(
                "首页还没有快捷文件夹。\n点上方【扫码配置】或【+ 连接网络源】（SMB / FTP / WebDAV）进入目录后，再点【保存并钉到首页】即可固定常用目录。",
                "No shortcut folders yet.\nUse [QR Config] or [+ Network] (SMB / FTP / WebDAV) to browse a folder, then click [Pin to Home]."
            )
            textSize = 16f
            setTextColor(UiKit.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@MainActivity, 48), 0, UiKit.dp(this@MainActivity, 48))
            visibility = View.GONE
        }
        root.addView(emptyHint)

        gridView = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = UiKit.dp(this@MainActivity, 16)
            verticalSpacing = UiKit.dp(this@MainActivity, 16)
            clipChildren = false
            clipToPadding = false
            selector = UiKit.roundedBg(this@MainActivity, Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setOnItemClickListener { _, _, position, _ ->
                lastSelectedGridPos = position
                val item = shortcuts.getOrNull(position) ?: return@setOnItemClickListener
                openShortcut(item)
            }
            setOnItemLongClickListener { _, _, position, _ ->
                lastSelectedGridPos = position
                val item = shortcuts.getOrNull(position) ?: return@setOnItemLongClickListener true
                showShortcutMenu(item)
                true
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    lastSelectedGridPos = position
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        root.addView(gridView)

        setContentView(root)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_INFO)
        ) {
            val focused = currentFocus
            if (focused?.tag is PlaybackRecord) {
                showRecentMenu(focused.tag as PlaybackRecord)
                return true
            }
            if (gridView.isFocused || gridView.hasFocus()) {
                val pos = gridView.selectedItemPosition.takeIf { it in shortcuts.indices }
                    ?: lastSelectedGridPos.takeIf { it in shortcuts.indices }
                    ?: -1
                val item = shortcuts.getOrNull(pos)
                if (item != null) {
                    showShortcutMenu(item)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun resolveRecentFolderName(rec: PlaybackRecord): String {
        val sc = if (rec.shortcutJson.isNotBlank()) {
            try { ShortcutItem.fromJson(JSONObject(rec.shortcutJson)) } catch (_: Exception) { null }
        } else null

        if (sc?.type == SourceType.LOCAL || rec.videoKey.startsWith("local:")) {
            val parentFile = File(rec.filePath).parentFile
            val parentPath = parentFile?.absolutePath?.trimEnd('/') ?: ""
            val scPath = sc?.path?.trimEnd('/') ?: ""
            if (sc != null && parentPath == scPath && sc.name.isNotBlank()) {
                return sc.name
            }
            return parentFile?.name?.takeIf { it.isNotBlank() }
                ?: sc?.name?.takeIf { it.isNotBlank() }
                ?: I18n.t("本地目录", "Local Folder")
        }

        val cleanPath = rec.filePath.trim('/')
        val slash = cleanPath.lastIndexOf('/')
        val parentRel = if (slash > 0) cleanPath.substring(0, slash) else ""
        val scRel = sc?.path?.trim('/') ?: ""

        if (sc != null && parentRel == scRel && sc.name.isNotBlank()) {
            return sc.name
        }
        if (parentRel.isNotBlank()) {
            return parentRel.substringAfterLast('/')
        }
        return sc?.name?.takeIf { it.isNotBlank() }
            ?: sc?.share?.takeIf { it.isNotBlank() }
            ?: sc?.host?.takeIf { it.isNotBlank() }
            ?: I18n.t("网络目录", "Network Folder")
    }

    private fun refreshRecent() {
        val recent = AppStore.getRecentRecords(this, 4)
        recentRow.removeAllViews()
        if (recent.isEmpty()) {
            recentSection.visibility = View.GONE
            return
        }
        recentSection.visibility = View.VISIBLE

        val folderIcon = UiKit.createFolderIcon(this, 13)
        val iconPx = UiKit.dp(this, 13)

        recent.forEachIndexed { idx, rec ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isFocusable = true
                isClickable = true
                tag = rec
                background = UiKit.focusableCardBg(this@MainActivity, 8)
                setPadding(
                    UiKit.dp(this@MainActivity, 12),
                    UiKit.dp(this@MainActivity, 10),
                    UiKit.dp(this@MainActivity, 12),
                    UiKit.dp(this@MainActivity, 10)
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = UiKit.dp(this@MainActivity, 10)
                }
                UiKit.attachScaleFocus(this)
                setOnClickListener { resumeRecentRecord(rec) }
                setOnLongClickListener {
                    showRecentMenu(rec)
                    true
                }
            }

            // 第 1 行：直接父文件夹名
            val folderRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 4))
            }
            folderRow.addView(ImageView(this).apply {
                setImageDrawable(folderIcon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                    rightMargin = UiKit.dp(this@MainActivity, 5)
                }
            })
            folderRow.addView(TextView(this).apply {
                text = resolveRecentFolderName(rec)
                textSize = 12f
                setTextColor(Color.parseColor("#90CAF9"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            card.addView(folderRow)

            // 第 2 行：影片名
            card.addView(TextView(this).apply {
                text = rec.fileName
                textSize = 14f
                setTextColor(UiKit.TEXT_PRIMARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })

            // 第 3 行：播放时间与进度条
            val timeText = if (rec.durationMs > 0) {
                "${MediaFormats.formatDuration(rec.positionMs)} / ${MediaFormats.formatDuration(rec.durationMs)}"
            } else {
                I18n.t("上次观看", "Last watched")
            }
            card.addView(TextView(this).apply {
                text = timeText
                textSize = 11f
                setTextColor(UiKit.TEXT_SECONDARY)
                setPadding(0, UiKit.dp(this@MainActivity, 4), 0, UiKit.dp(this@MainActivity, 5))
            })

            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = rec.progressPercent()
                progressDrawable = UiKit.createThreeColorSeekDrawable(this@MainActivity)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    UiKit.dp(this@MainActivity, 4)
                )
            }
            card.addView(bar)
            recentRow.addView(card)
        }
    }

    private fun resumeRecentRecord(rec: PlaybackRecord) {
        if (rec.shortcutJson.isBlank()) {
            Toast.makeText(this, I18n.t("该记录缺少来源信息，无法续播", "Missing source info, cannot resume"), Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra("shortcut_json", rec.shortcutJson)
            putExtra("file_path", rec.filePath)
            putExtra("file_name", rec.fileName)
            putExtra("file_size", rec.fileSize)
        }
        startActivity(intent)
    }

    private fun showRecentMenu(rec: PlaybackRecord) {
        val currentIdx = (0 until recentRow.childCount).firstOrNull {
            (recentRow.getChildAt(it).tag as? PlaybackRecord)?.videoKey == rec.videoKey
        } ?: 0
        val items = arrayOf(
            I18n.t("立即续播", "Resume Now"),
            I18n.t("删除此条记录", "Remove This Item"),
            I18n.t("清空全部最近观看", "Clear All History")
        )
        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, rec.fileName))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> resumeRecentRecord(rec)
                    1 -> {
                        AppStore.removePlaybackRecord(this, rec.videoKey)
                        refreshRecent()
                        qrConfigBtn.post {
                            if (recentRow.childCount > 0) {
                                recentRow.getChildAt(currentIdx.coerceIn(0, recentRow.childCount - 1))?.requestFocusFromTouch()
                            } else {
                                applyDefaultHomeFocus()
                            }
                        }
                    }
                    2 -> {
                        AppStore.clearPlaybackRecords(this)
                        refreshRecent()
                        qrConfigBtn.post { applyDefaultHomeFocus() }
                    }
                }
            }
            .create()
        UiKit.showDarkDialog(dialog)
    }

    private fun requestStoragePermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= 29) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 2001)
        }
    }

    private fun refreshGrid() {
        shortcuts.clear()
        shortcuts.addAll(AppStore.getShortcuts(this))
        if (shortcuts.isEmpty()) {
            lastSelectedGridPos = -1
        } else if (lastSelectedGridPos !in shortcuts.indices) {
            lastSelectedGridPos = 0
        }

        emptyHint.visibility = if (shortcuts.isEmpty()) View.VISIBLE else View.GONE
        gridView.visibility = if (shortcuts.isEmpty()) View.GONE else View.VISIBLE

        gridView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = shortcuts.size
            override fun getItem(position: Int): Any = shortcuts[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val item = shortcuts[position]
                val isLocalOnline = item.type != SourceType.LOCAL || File(item.path).exists()

                val card = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = UiKit.focusableCardBg(this@MainActivity, 10)
                    setPadding(
                        UiKit.dp(this@MainActivity, 18),
                        UiKit.dp(this@MainActivity, 14),
                        UiKit.dp(this@MainActivity, 18),
                        UiKit.dp(this@MainActivity, 14)
                    )
                    alpha = if (isLocalOnline) 1.0f else 0.55f
                }

                val badgeText = when (item.type) {
                    SourceType.SMB -> "SMB · ${item.negotiatedDialect.ifBlank { "AUTO" }}"
                    SourceType.FTP -> "FTP"
                    SourceType.WEBDAV -> "WebDAV"
                    SourceType.LOCAL -> {
                        val isUsb = !StorageHelper.isInternalPath(item.path)
                        if (isUsb) {
                            if (isLocalOnline) I18n.t("外接U盘 · 在线", "USB · Online")
                            else I18n.t("外接U盘 · 未连接", "USB · Offline")
                        } else {
                            I18n.t("本地文件夹", "Local Folder")
                        }
                    }
                }

                val badgeColor = when {
                    !isLocalOnline -> UiKit.TEXT_MUTED
                    item.type == SourceType.SMB -> UiKit.ACCENT_BLUE
                    item.type == SourceType.FTP -> Color.parseColor("#7E57C2")
                    item.type == SourceType.WEBDAV -> Color.parseColor("#EF6C00")
                    else -> UiKit.ACCENT_GREEN
                }

                card.addView(TextView(this@MainActivity).apply {
                    text = badgeText
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    background = UiKit.roundedBg(this@MainActivity, badgeColor, 4)
                    setPadding(UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 3), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 3))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                })

                card.addView(TextView(this@MainActivity).apply {
                    text = item.name
                    textSize = 18f
                    setTextColor(UiKit.TEXT_PRIMARY)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, UiKit.dp(this@MainActivity, 10), 0, UiKit.dp(this@MainActivity, 4))
                })

                card.addView(TextView(this@MainActivity).apply {
                    text = item.subtitle()
                    textSize = 12f
                    setTextColor(UiKit.TEXT_SECONDARY)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })

                return card
            }
        }
    }

    private fun openShortcut(item: ShortcutItem) {
        if (item.type == SourceType.LOCAL && !File(item.path).exists()) {
            Toast.makeText(
                this,
                I18n.t("该目录或 U 盘当前未连接：${item.path}", "Folder or USB not connected: ${item.path}"),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val intent = Intent(this, BrowserActivity::class.java).apply {
            putExtra("shortcut_id", item.id)
        }
        startActivity(intent)
    }

    private fun openTemporaryRemote(item: ShortcutItem) {
        val intent = Intent(this, BrowserActivity::class.java).apply {
            putExtra("shortcut_json", item.toJson().toString())
        }
        startActivity(intent)
    }

    private fun showShortcutMenu(item: ShortcutItem) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions.add(I18n.t("打开目录", "Open Folder") to { openShortcut(item) })
        if (item.type != SourceType.LOCAL) {
            actions.add(
                I18n.t("测试 ${item.type.displayName} 连接", "Test ${item.type.displayName} Connection") to {
                    runQuickRemoteTest(item)
                }
            )
            actions.add(
                I18n.t("编辑服务器配置", "Edit Server Config") to {
                    showAddRemoteDialog(item)
                }
            )
        }
        actions.add(I18n.t("重命名快捷方式", "Rename Shortcut") to { showRenameDialog(item) })
        actions.add(I18n.t("删除快捷方式", "Delete Shortcut") to {
            val oldIdx = shortcuts.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
            AppStore.deleteShortcut(this, item.id)
            refreshGrid()
            qrConfigBtn.post {
                if (shortcuts.isNotEmpty()) {
                    val targetIdx = oldIdx.coerceIn(0, shortcuts.lastIndex)
                    lastSelectedGridPos = targetIdx
                    gridView.requestFocusFromTouch()
                    gridView.setSelection(targetIdx)
                } else {
                    applyDefaultHomeFocus()
                }
            }
            Toast.makeText(this, I18n.t("已移除快捷方式", "Shortcut removed"), Toast.LENGTH_SHORT).show()
        })

        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, item.name))
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.second?.invoke()
            }
            .create()
        UiKit.showDarkDialog(dialog)
    }

    private fun runQuickRemoteTest(item: ShortcutItem) {
        Toast.makeText(
            this,
            I18n.t("正在测试 ${item.type.displayName} 连接...", "Testing ${item.type.displayName} connection..."),
            Toast.LENGTH_SHORT
        ).show()
        Thread {
            val res = MediaSourceFactory.testConnection(item)
            if (res.success && res.negotiatedDialect != null && item.type == SourceType.SMB) {
                AppStore.addOrUpdateShortcut(this, item.copy(negotiatedDialect = res.negotiatedDialect.name))
            }
            runOnUiThread {
                refreshGrid()
                Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun showRenameDialog(item: ShortcutItem) {
        val input = UiKit.darkEditText(this, I18n.t("新名称", "New name"), item.name)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 16))
            addView(input)
        }
        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, I18n.t("重命名", "Rename")))
            .setView(box)
            .create()

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, UiKit.dp(this@MainActivity, 14), 0, 0)
        }
        btnRow.addView(UiKit.tvButton(this, I18n.t("取消", "Cancel")) { dialog.dismiss() })
        btnRow.addView(UiKit.tvButton(this, I18n.t("确定", "OK"), normalColor = UiKit.ACCENT_BLUE) {
            val newName = input.text.toString().trim()
            if (newName.isNotEmpty()) {
                AppStore.addOrUpdateShortcut(this, item.copy(name = newName))
                refreshGrid()
            }
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
        })
        box.addView(btnRow)
        UiKit.showDarkDialog(dialog)
    }

    private fun showAddRemoteDialog(editing: ShortcutItem? = null) {
        val remoteTypes = listOf(SourceType.SMB, SourceType.FTP, SourceType.WEBDAV)
        val tabTitles = listOf(I18n.t("SMB 共享", "SMB Share"), "FTP", "WebDAV")
        var selectedType = editing?.type ?: SourceType.SMB

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 16))
        }

        val protoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@MainActivity, 6) }
        }
        val protoDescView = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 4))
        }

        val nameInput = if (editing != null) UiKit.darkEditText(this, I18n.t("快捷名称", "Shortcut Name"), editing.name) else null
        val hostLabel = UiKit.fieldLabel(this, I18n.t("服务器 IP / 主机名 *", "Server IP / Host *"))
        val hostInput = UiKit.darkEditText(this, I18n.t("例如 192.168.1.9", "e.g. 192.168.1.9"), editing?.host ?: "")
        val portLabel = UiKit.fieldLabel(this, I18n.t("端口", "Port"))
        val portInput = UiKit.darkEditText(
            this,
            I18n.t("默认 445", "Default 445"),
            (editing?.port?.takeIf { it > 0 } ?: 445).toString()
        ).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val userInput = UiKit.darkEditText(this, I18n.t("用户名（匿名访客可留空）", "Username (leave blank for guest)"), editing?.username ?: "")
        val passInput = UiKit.darkEditText(this, I18n.t("密码", "Password"), editing?.password ?: "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@MainActivity, 8), 0, UiKit.dp(this@MainActivity, 12))
        }

        val tabButtons = mutableListOf<LinearLayout>()
        val tabTextViews = mutableListOf<TextView>()
        val tabCheckViews = mutableListOf<ImageView>()
        val checkDrawable = UiKit.createCheckIcon(this, 13, Color.parseColor("#80D8FF"))
        val checkPx = UiKit.dp(this, 13)

        fun applyProtoUi(type: SourceType, resetPort: Boolean) {
            selectedType = type
            remoteTypes.forEachIndexed { idx, t ->
                val active = t == type
                tabButtons[idx].background = UiKit.segmentedOptionBg(this, active)
                tabTextViews[idx].setTextColor(if (active) Color.WHITE else UiKit.TEXT_SECONDARY)
                tabCheckViews[idx].visibility = if (active) View.VISIBLE else View.GONE
            }
            when (type) {
                SourceType.SMB -> {
                    protoDescView.text = I18n.t(
                        "自动探测 SMB 3.0 → 2.0 → 1.0，局域网推荐首选",
                        "Auto-detects SMB 3.0 → 2.0 → 1.0, recommended for LAN"
                    )
                    hostLabel.text = I18n.t("服务器 IP / 主机名 *", "Server IP / Host *")
                    hostInput.hint = I18n.t("例如 192.168.1.9", "e.g. 192.168.1.9")
                    portLabel.visibility = View.VISIBLE
                    portInput.visibility = View.VISIBLE
                    if (resetPort) portInput.setText("445")
                    statusView.text = I18n.t(
                        "测试成功后直接进入浏览，进入目标目录再点【保存并钉到首页】。",
                        "Opens folder automatically on success. Click [Pin to Home] inside any folder to save."
                    )
                }
                SourceType.FTP -> {
                    protoDescView.text = I18n.t(
                        "支持 64 位大文件 FTP，自动探测 UTF-8 / GB18030 中文编码",
                        "Supports 64-bit large files with auto UTF-8 / GB18030 encoding"
                    )
                    hostLabel.text = I18n.t("FTP 服务器 IP / 主机名 *", "FTP Server IP / Host *")
                    hostInput.hint = I18n.t("例如 192.168.1.9", "e.g. 192.168.1.9")
                    portLabel.visibility = View.VISIBLE
                    portInput.visibility = View.VISIBLE
                    if (resetPort) portInput.setText("21")
                    statusView.text = I18n.t(
                        "被动模式直连；测试成功后直接进入目录浏览。",
                        "Passive mode connection; opens folder automatically on success."
                    )
                }
                SourceType.WEBDAV -> {
                    protoDescView.text = I18n.t(
                        "兼容 Alist / 群晖 / 飞牛，支持 HTTP 与自签名 HTTPS",
                        "Compatible with Alist / NAS, supports HTTP and self-signed HTTPS"
                    )
                    hostLabel.text = I18n.t("WebDAV 完整服务地址 *", "WebDAV Full URL *")
                    hostInput.hint = I18n.t("例如 http://192.168.1.9:5244/dav", "e.g. http://192.168.1.9:5244/dav")
                    portLabel.visibility = View.GONE
                    portInput.visibility = View.GONE
                    statusView.text = I18n.t(
                        "测试成功后直接进入目录浏览，支持原生 Range 快进。",
                        "Opens folder automatically on success with native HTTP Range seeking."
                    )
                }
                SourceType.LOCAL -> Unit
            }
        }

        remoteTypes.forEachIndexed { idx, type ->
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isFocusable = editing == null
                isClickable = editing == null
                alpha = if (editing != null && editing.type != type) 0.45f else 1.0f
                setPadding(UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = UiKit.dp(this@MainActivity, 8)
                }
                setOnClickListener {
                    if (editing == null && selectedType != type) {
                        applyProtoUi(type, resetPort = true)
                    }
                }
            }
            val checkIv = ImageView(this).apply {
                setImageDrawable(checkDrawable)
                layoutParams = LinearLayout.LayoutParams(checkPx, checkPx).apply {
                    rightMargin = UiKit.dp(this@MainActivity, 6)
                }
            }
            val tv = TextView(this).apply {
                text = tabTitles[idx]
                textSize = 14f
                isSingleLine = true
            }
            tab.addView(checkIv)
            tab.addView(tv)
            tabButtons.add(tab)
            tabTextViews.add(tv)
            tabCheckViews.add(checkIv)
            protoRow.addView(tab)
        }
        applyProtoUi(selectedType, resetPort = false)

        fun buildDraft(negotiated: String = editing?.negotiatedDialect ?: ""): ShortcutItem {
            val rawHost = hostInput.text.toString().trim()
            val finalHost = if (selectedType == SourceType.WEBDAV) {
                WebDavMediaSource.normalizeBaseUrl(rawHost)
            } else rawHost
            val defaultPort = when (selectedType) {
                SourceType.FTP -> 21
                SourceType.SMB -> 445
                else -> 0
            }
            val finalPort = if (selectedType == SourceType.WEBDAV) 0
            else (portInput.text.toString().trim().toIntOrNull()?.takeIf { it > 0 } ?: defaultPort)

            val defaultName = if (selectedType == SourceType.WEBDAV) {
                finalHost.substringAfter("://").substringBefore("/").ifBlank { "WebDAV" }
            } else finalHost
            val label = nameInput?.text?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: defaultName

            return ShortcutItem(
                id = editing?.id ?: java.util.UUID.randomUUID().toString(),
                name = label,
                type = selectedType,
                host = finalHost,
                port = finalPort,
                share = editing?.share ?: "",
                username = userInput.text.toString().trim(),
                password = passInput.text.toString(),
                dialect = SmbDialect.AUTO,
                negotiatedDialect = negotiated,
                path = editing?.path ?: ""
            )
        }

        container.addView(UiKit.fieldLabel(this, I18n.t("协议类型", "Protocol")))
        container.addView(protoRow)
        container.addView(protoDescView)
        if (nameInput != null) {
            container.addView(UiKit.fieldLabel(this, I18n.t("快捷名称", "Shortcut Name")))
            container.addView(nameInput)
        }
        container.addView(hostLabel)
        container.addView(hostInput)
        container.addView(portLabel)
        container.addView(portInput)
        container.addView(UiKit.fieldLabel(this, I18n.t("用户名", "Username")))
        container.addView(userInput)
        container.addView(UiKit.fieldLabel(this, I18n.t("密码", "Password")))
        container.addView(passInput)
        container.addView(statusView)

        val dialogTitle = if (editing == null) {
            I18n.t("连接网络服务器", "Connect Network Server")
        } else {
            I18n.t("编辑 ${editing.type.displayName} 配置", "Edit ${editing.type.displayName} Config")
        }
        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, dialogTitle))
            .setView(scroll.apply { addView(container) })
            .create()

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        val testBtn = UiKit.tvButton(
            this,
            if (editing == null) I18n.t("连接测试并进入", "Test & Open") else I18n.t("连接测试", "Test Connection"),
            normalColor = UiKit.ACCENT_BLUE
        ) {
            val draft = buildDraft()
            if (draft.host.isBlank()) {
                statusView.setTextColor(Color.parseColor("#EF9A9A"))
                statusView.text = I18n.t("请先填写服务器地址", "Please enter server address")
                return@tvButton
            }
            statusView.setTextColor(UiKit.ACCENT_ORANGE)
            statusView.text = I18n.t("正在测试 ${draft.type.displayName} 连接...", "Testing ${draft.type.displayName} connection...")
            Thread {
                val res = MediaSourceFactory.testConnection(draft)
                runOnUiThread {
                    if (res.success) {
                        val ready = draft.copy(negotiatedDialect = res.negotiatedDialect?.name ?: "")
                        Toast.makeText(this, res.message, Toast.LENGTH_SHORT).show()
                        if (editing != null) {
                            AppStore.addOrUpdateShortcut(this, ready)
                            refreshGrid()
                            dialog.dismiss()
                            openShortcut(ready)
                        } else {
                            dialog.dismiss()
                            openTemporaryRemote(ready)
                        }
                    } else {
                        statusView.setTextColor(Color.parseColor("#EF9A9A"))
                        statusView.text = res.message
                    }
                }
            }.start()
        }
        btnRow.addView(testBtn)

        if (editing != null) {
            val saveBtn = UiKit.tvButton(this, I18n.t("仅保存修改", "Save Only")) {
                val draft = buildDraft()
                if (draft.host.isBlank()) return@tvButton
                AppStore.addOrUpdateShortcut(this, draft)
                refreshGrid()
                dialog.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
            }
            btnRow.addView(saveBtn)
        }

        container.addView(btnRow)
        UiKit.showDarkDialog(dialog)
    }

    private fun showLocalFolderPicker() {
        val roots = StorageHelper.detectStorageRoots(this)
        if (roots.isEmpty()) {
            Toast.makeText(
                this,
                I18n.t("未检测到可读存储目录，请先授予存储权限", "No readable storage found, please grant storage permission"),
                Toast.LENGTH_LONG
            ).show()
            requestStoragePermissions()
            return
        }

        var currentDir: File? = null
        val displayItems = mutableListOf<Pair<String, File?>>()
        val folderIcon = UiKit.createFolderIcon(this, 20)
        val backIcon = UiKit.createBackIcon(this, 20)
        val iconPx = UiKit.dp(this, 20)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 16))
        }

        val pathLabel = TextView(this).apply {
            text = I18n.t("请选择存储设备或进入具体子目录", "Select a storage device or folder")
            textSize = 14f
            setTextColor(UiKit.ACCENT_BLUE)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 10))
        }
        container.addView(pathLabel)

        val listView = ListView(this).apply {
            selector = UiKit.listSelectorBg(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(this@MainActivity, 280)
            )
        }
        container.addView(listView)

        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, I18n.t("添加本地 / U 盘文件夹", "Add Local / USB Folder")))
            .setView(container)
            .create()

        val pinBtn = UiKit.tvButton(this, I18n.t("保存并钉到首页", "Pin to Home"), normalColor = UiKit.ACCENT_BLUE) {
            val target = currentDir
            if (target == null) {
                Toast.makeText(
                    this,
                    I18n.t("请先点进一个存储设备或文件夹", "Please open a storage device or folder first"),
                    Toast.LENGTH_SHORT
                ).show()
                return@tvButton
            }
            val label = target.name.ifBlank { target.absolutePath }
            AppStore.addOrUpdateShortcut(
                this,
                ShortcutItem(name = label, type = SourceType.LOCAL, path = target.absolutePath)
            )
            refreshGrid()
            dialog.dismiss()
            Toast.makeText(
                this,
                I18n.t("已保存并钉到首页：$label", "Pinned to Home: $label"),
                Toast.LENGTH_SHORT
            ).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(this@MainActivity, 12) }
        }
        container.addView(pinBtn)

        fun reloadList() {
            displayItems.clear()
            val dir = currentDir
            if (dir == null) {
                pathLabel.text = I18n.t("存储设备列表（选一个进入，再选具体文件夹）", "Storage devices (open one to pick a folder)")
                roots.forEach { r ->
                    displayItems.add("${r.label}  [${r.path}]" to File(r.path))
                }
            } else {
                pathLabel.text = I18n.t("当前位置：${dir.absolutePath}", "Current: ${dir.absolutePath}")
                displayItems.add(I18n.t("返回上一级", "Up One Level") to null)
                val subs = dir.listFiles()
                    ?.filter { it.isDirectory && !it.name.startsWith(".") && it.canRead() }
                    ?.sortedWith(compareBy(NaturalOrderComparator) { it.name })
                    .orEmpty()
                subs.forEach { sub ->
                    displayItems.add(sub.name to sub)
                }
            }
            listView.adapter = object : ArrayAdapter<Pair<String, File?>>(this, 0, displayItems) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val item = getItem(position)!!
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(UiKit.dp(context, 12), UiKit.dp(context, 10), UiKit.dp(context, 12), UiKit.dp(context, 10))
                    }
                    row.addView(ImageView(context).apply {
                        setImageDrawable(if (item.second == null) backIcon else folderIcon)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                            rightMargin = UiKit.dp(context, 10)
                        }
                    })
                    row.addView(TextView(context).apply {
                        text = item.first
                        textSize = 16f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(UiKit.TEXT_PRIMARY)
                    })
                    return row
                }
            }
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val target = displayItems.getOrNull(position)?.second
            if (target == null) {
                val parent = currentDir?.parentFile
                val isRoot = roots.any { it.path == currentDir?.absolutePath }
                currentDir = if (isRoot) null else parent
            } else {
                currentDir = target
            }
            reloadList()
        }

        reloadList()
        UiKit.showDarkDialog(dialog)
    }

    private fun showFontImporterDialog(onFontInstalled: () -> Unit) {
        val sources = mutableListOf<FontSourceOption>()
        StorageHelper.detectStorageRoots(this).forEach { r ->
            sources.add(
                FontSourceOption(
                    badge = if (r.isExternalUsb) I18n.t("U盘", "USB") else I18n.t("本地", "Local"),
                    badgeColor = UiKit.ACCENT_GREEN,
                    title = r.label,
                    subtitle = r.path,
                    shortcut = ShortcutItem(name = r.label, type = SourceType.LOCAL, path = r.path),
                    rootPath = r.path,
                    startPath = r.path
                )
            )
        }
        AppStore.getShortcuts(this)
            .filter { it.type != SourceType.LOCAL }
            .forEach { sc ->
                val color = when (sc.type) {
                    SourceType.SMB -> UiKit.ACCENT_BLUE
                    SourceType.FTP -> Color.parseColor("#7E57C2")
                    SourceType.WEBDAV -> Color.parseColor("#EF6C00")
                    SourceType.LOCAL -> UiKit.ACCENT_GREEN
                }
                sources.add(
                    FontSourceOption(
                        badge = sc.type.displayName,
                        badgeColor = color,
                        title = sc.name,
                        subtitle = sc.subtitle(),
                        shortcut = sc,
                        rootPath = "",
                        startPath = sc.path.trim('/')
                    )
                )
            }

        if (sources.isEmpty()) {
            Toast.makeText(
                this,
                I18n.t("未检测到可读存储或网络源，请先授权存储权限或连接网络源", "No storage or network source found"),
                Toast.LENGTH_LONG
            ).show()
            requestStoragePermissions()
            return
        }

        var activeSource: FontSourceOption? = null
        var currentPath = ""
        var isImporting = false
        val loadGen = AtomicInteger(0)
        val displayRows = mutableListOf<FontBrowserRow>()

        val folderIcon = UiKit.createFolderIcon(this, 19)
        val backIcon = UiKit.createBackIcon(this, 19)
        val iconPx = UiKit.dp(this, 19)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(
                UiKit.dp(this@MainActivity, 18),
                UiKit.dp(this@MainActivity, 12),
                UiKit.dp(this@MainActivity, 18),
                UiKit.dp(this@MainActivity, 14)
            )
        }

        val pathLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(UiKit.ACCENT_BLUE)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 10))
        }
        container.addView(pathLabel)

        val listView = ListView(this).apply {
            selector = UiKit.listSelectorBg(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(this@MainActivity, 290)
            )
        }
        container.addView(listView)

        container.addView(TextView(this).apply {
            text = I18n.t(
                "支持 .ttf / .otf / .ttc（最大 50MB）。若安卓高版本未显示本机字体文件，请从网络源导入或使用首页【扫码配置】手机上传。",
                "Supports .ttf / .otf / .ttc (max 50MB). If local fonts are hidden on Android 11+, import from Network or use [QR Config] on Home."
            )
            textSize = 11f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@MainActivity, 8), 0, UiKit.dp(this@MainActivity, 10))
        })

        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, I18n.t("导入字幕字体", "Import Subtitle Font")))
            .setView(container)
            .create()

        fun refreshAdapter() {
            listView.adapter = object : ArrayAdapter<FontBrowserRow>(this, 0, displayRows) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val item = getItem(position)!!
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(
                            UiKit.dp(context, 12),
                            UiKit.dp(context, 10),
                            UiKit.dp(context, 12),
                            UiKit.dp(context, 10)
                        )
                    }
                    when {
                        item.isUp -> {
                            row.addView(ImageView(context).apply {
                                setImageDrawable(backIcon)
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                                    rightMargin = UiKit.dp(context, 10)
                                }
                            })
                            row.addView(TextView(context).apply {
                                text = I18n.t("返回上一级", "Up One Level")
                                textSize = 15f
                                setTextColor(UiKit.TEXT_PRIMARY)
                            })
                        }
                        item.sourceOption != null -> {
                            val opt = item.sourceOption
                            row.addView(TextView(context).apply {
                                text = opt.badge
                                textSize = 11f
                                setTextColor(Color.WHITE)
                                background = UiKit.roundedBg(context, opt.badgeColor, 4)
                                setPadding(UiKit.dp(context, 7), UiKit.dp(context, 2), UiKit.dp(context, 7), UiKit.dp(context, 2))
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { rightMargin = UiKit.dp(context, 10) }
                            })
                            val textCol = LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            }
                            textCol.addView(TextView(context).apply {
                                text = opt.title
                                textSize = 15f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTextColor(UiKit.TEXT_PRIMARY)
                            })
                            textCol.addView(TextView(context).apply {
                                text = opt.subtitle
                                textSize = 11f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.MIDDLE
                                setTextColor(UiKit.TEXT_SECONDARY)
                            })
                            row.addView(textCol)
                        }
                        item.entry != null -> {
                            val e = item.entry
                            if (e.isDirectory) {
                                row.addView(ImageView(context).apply {
                                    setImageDrawable(folderIcon)
                                    scaleType = ImageView.ScaleType.FIT_CENTER
                                    layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                                        rightMargin = UiKit.dp(context, 10)
                                    }
                                })
                                row.addView(TextView(context).apply {
                                    text = e.name
                                    textSize = 15f
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                    setTextColor(UiKit.TEXT_PRIMARY)
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                })
                            } else {
                                row.addView(TextView(context).apply {
                                    text = "Aa"
                                    textSize = 11f
                                    setTextColor(Color.WHITE)
                                    background = UiKit.roundedBg(context, UiKit.ACCENT_BLUE, 4)
                                    setPadding(UiKit.dp(context, 6), UiKit.dp(context, 2), UiKit.dp(context, 6), UiKit.dp(context, 2))
                                    layoutParams = LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.WRAP_CONTENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT
                                    ).apply { rightMargin = UiKit.dp(context, 10) }
                                })
                                row.addView(TextView(context).apply {
                                    text = e.name
                                    textSize = 15f
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.MIDDLE
                                    setTextColor(Color.parseColor("#80D8FF"))
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                })
                                if (e.size > 0L) {
                                    row.addView(TextView(context).apply {
                                        text = MediaFormats.formatSize(e.size)
                                        textSize = 12f
                                        setTextColor(UiKit.TEXT_SECONDARY)
                                        setPadding(UiKit.dp(context, 8), 0, 0, 0)
                                    })
                                }
                            }
                        }
                    }
                    return row
                }
            }
        }

        fun showRootSources() {
            loadGen.incrementAndGet()
            activeSource = null
            currentPath = ""
            pathLabel.setTextColor(UiKit.ACCENT_BLUE)
            pathLabel.text = I18n.t(
                "请选择字体来源（本机 / 外接 U 盘 / 已配置的网络源）",
                "Select font source (Local / USB / Saved Network Sources)"
            )
            displayRows.clear()
            sources.forEach { displayRows.add(FontBrowserRow(sourceOption = it)) }
            refreshAdapter()
        }

        fun formatLocationText(src: FontSourceOption, path: String): String {
            return if (src.shortcut.type == SourceType.LOCAL) {
                path
            } else {
                val p = path.trim('/')
                if (p.isBlank()) "${src.title} /" else "${src.title} /$p"
            }
        }

        fun loadDirectory(src: FontSourceOption, path: String) {
            val gen = loadGen.incrementAndGet()
            activeSource = src
            currentPath = path
            pathLabel.setTextColor(UiKit.ACCENT_ORANGE)
            pathLabel.text = I18n.t(
                "正在读取目录：${formatLocationText(src, path)}...",
                "Loading: ${formatLocationText(src, path)}..."
            )
            displayRows.clear()
            displayRows.add(FontBrowserRow(isUp = true))
            refreshAdapter()

            Thread {
                try {
                    val mediaSource = MediaSourceFactory.create(src.shortcut)
                    val raw = mediaSource.listFoldersAndFonts(path)
                    val dirs = raw.filter { it.isDirectory }.sortedWith(compareBy(NaturalOrderComparator) { it.name })
                    val fonts = raw.filter { !it.isDirectory }.sortedWith(compareBy(NaturalOrderComparator) { it.name })
                    runOnUiThread {
                        if (isFinishing || !dialog.isShowing || loadGen.get() != gen) return@runOnUiThread
                        displayRows.clear()
                        displayRows.add(FontBrowserRow(isUp = true))
                        dirs.forEach { displayRows.add(FontBrowserRow(entry = it)) }
                        fonts.forEach { displayRows.add(FontBrowserRow(entry = it)) }
                        refreshAdapter()
                        pathLabel.setTextColor(UiKit.ACCENT_BLUE)
                        val loc = formatLocationText(src, path)
                        pathLabel.text = if (dirs.isEmpty() && fonts.isEmpty()) {
                            I18n.t("当前位置：$loc（无子目录或字体文件）", "Current: $loc (empty)")
                        } else {
                            I18n.t("当前位置：$loc（找到 ${fonts.size} 个字体）", "Current: $loc (${fonts.size} font(s))")
                        }
                    }
                } catch (e: Throwable) {
                    runOnUiThread {
                        if (isFinishing || !dialog.isShowing || loadGen.get() != gen) return@runOnUiThread
                        pathLabel.setTextColor(Color.parseColor("#EF9A9A"))
                        pathLabel.text = I18n.t(
                            "读取失败：${e.message ?: e.javaClass.simpleName}",
                            "Failed to load: ${e.message ?: e.javaClass.simpleName}"
                        )
                    }
                }
            }.start()
        }

        fun navigateUpOneLevel(): Boolean {
            val src = activeSource ?: return false
            if (src.shortcut.type == SourceType.LOCAL) {
                val curTrim = currentPath.trimEnd('/')
                val rootTrim = src.rootPath.trimEnd('/')
                if (curTrim == rootTrim || curTrim.isEmpty()) {
                    showRootSources()
                } else {
                    val parent = File(currentPath).parent ?: src.rootPath
                    loadDirectory(src, parent)
                }
            } else {
                val curClean = currentPath.trim('/')
                if (curClean.isEmpty()) {
                    showRootSources()
                } else {
                    val parent = MediaPathHelper.parentDir(src.shortcut.type, curClean)
                    loadDirectory(src, parent)
                }
            }
            return true
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            if (isImporting) return@setOnItemClickListener
            val row = displayRows.getOrNull(position) ?: return@setOnItemClickListener
            when {
                row.isUp -> navigateUpOneLevel()
                row.sourceOption != null -> {
                    val opt = row.sourceOption
                    loadDirectory(opt, opt.startPath)
                }
                row.entry != null -> {
                    val src = activeSource ?: return@setOnItemClickListener
                    val entry = row.entry
                    if (entry.isDirectory) {
                        loadDirectory(src, entry.path)
                    } else {
                        isImporting = true
                        pathLabel.setTextColor(UiKit.ACCENT_ORANGE)
                        pathLabel.text = I18n.t("正在导入字体：${entry.name}...", "Importing font: ${entry.name}...")
                        Thread {
                            val res = SubtitleFontManager.installFontFromMediaSource(
                                context = this,
                                source = MediaSourceFactory.create(src.shortcut),
                                remotePath = entry.path,
                                rawName = entry.name,
                                knownLength = entry.size,
                                autoApplyToCn = true
                            )
                            runOnUiThread {
                                isImporting = false
                                if (isFinishing) return@runOnUiThread
                                Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                                if (dialog.isShowing) {
                                    pathLabel.setTextColor(if (res.success) UiKit.ACCENT_GREEN else Color.parseColor("#EF9A9A"))
                                    pathLabel.text = res.message
                                }
                                if (res.success) {
                                    onFontInstalled()
                                }
                            }
                        }.start()
                    }
                }
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(UiKit.tvButton(this, I18n.t("关闭", "Close"), normalColor = UiKit.ACCENT_BLUE) {
            dialog.dismiss()
        })
        container.addView(btnRow)

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
                if (isImporting) return@setOnKeyListener true
                if (navigateUpOneLevel()) return@setOnKeyListener true
            }
            false
        }

        showRootSources()
        UiKit.showDarkDialog(dialog)
    }

    private fun showQrConfigDialog() {
        webServer?.stop()
        val server = WebConfigServer(
            context = this,
            onDataChanged = { runOnUiThread { refreshGrid() } },
            onOpenRemoteOnTv = { readyRemote ->
                runOnUiThread {
                    qrDialog?.dismiss()
                    openTemporaryRemote(readyRemote)
                }
            },
            onFontChanged = { event, fontName ->
                runOnUiThread {
                    val msg = when (event) {
                        "UPLOAD" -> I18n.t(
                            "已收到并应用字体：${SubtitleFontManager.displayNameOf(fontName)}",
                            "Font uploaded & applied: ${SubtitleFontManager.displayNameOf(fontName)}"
                        )
                        "APPLY" -> I18n.t(
                            "已切换字幕字体：${SubtitleFontManager.labelForId(fontName)}",
                            "Subtitle font applied: ${SubtitleFontManager.labelForId(fontName)}"
                        )
                        "DELETE" -> I18n.t("已删除自定义字体", "Custom font deleted")
                        else -> ""
                    }
                    if (msg.isNotBlank()) {
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
        val url = server.start()
        if (url == null) {
            Toast.makeText(
                this,
                I18n.t("启动局域网配置服务失败，请检查电视网络连接", "Failed to start LAN config server. Check TV network."),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        webServer = server

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(UiKit.dp(this@MainActivity, 24), UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 24), UiKit.dp(this@MainActivity, 18))
        }

        val qrSize = UiKit.dp(this, 164)
        val qrView = ImageView(this).apply {
            setImageBitmap(WebConfigServer.generateQrBitmap(url, qrSize))
            scaleType = ImageView.ScaleType.FIT_XY
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
        }
        box.addView(qrView)

        box.addView(TextView(this).apply {
            text = I18n.t(
                "手机连同一 Wi-Fi，扫码或浏览器打开：\n$url",
                "Connect phone to the same Wi-Fi, scan QR or open:\n$url"
            )
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, UiKit.dp(this@MainActivity, 14), 0, UiKit.dp(this@MainActivity, 6))
        })

        box.addView(TextView(this).apply {
            text = I18n.t(
                "支持手机配置 SMB / FTP / WebDAV，以及上传和管理字幕字体。",
                "Configure SMB / FTP / WebDAV and upload or manage subtitle fonts on your phone."
            )
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_SECONDARY)
        })

        val d = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, I18n.t("手机扫码配置", "Mobile QR Config")))
            .setView(box)
            .setOnDismissListener {
                webServer?.stop()
                webServer = null
                qrDialog = null
            }
            .create()

        box.addView(UiKit.tvButton(this, I18n.t("完成并关闭", "Close"), normalColor = UiKit.ACCENT_BLUE) {
            d.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(this@MainActivity, 14) }
        })

        qrDialog = d
        UiKit.showDarkDialog(d)
    }

    private fun showSettingsDialog() {
        val settings = AppStore.getSettings(this)
        val initialLang = AppLanguage.fromCode(settings.language)
        var selectedLang = initialLang

        val memPreset = CacheConfigHelper.memoryPreset()
        val writableUsbs = StorageHelper.detectWritableUsbCacheDirs(this)
        val hasUsb = writableUsbs.isNotEmpty()

        fun currentUsbAvailMb(): Int {
            if (!hasUsb) return 0
            val dir = writableUsbs.firstOrNull { it.absolutePath == settings.usbCachePath } ?: writableUsbs.first()
            return CacheConfigHelper.availableSpaceMb(dir)
        }

        val initT1 = CacheConfigHelper.effectiveTier1Mb(settings)
        val initT2 = CacheConfigHelper.effectiveTier2Mb(settings)
        val initT3 = CacheConfigHelper.effectiveTier3Mb(settings)

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(
                UiKit.dp(this@MainActivity, 22),
                UiKit.dp(this@MainActivity, 14),
                UiKit.dp(this@MainActivity, 22),
                UiKit.dp(this@MainActivity, 16)
            )
        }

        val labelMinW = UiKit.dp(this, 96)

        // 1. 界面语言
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@MainActivity, 14) }
        }
        langRow.addView(TextView(this).apply {
            text = I18n.t("界面语言", "Language")
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
            minWidth = labelMinW
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiKit.dp(this@MainActivity, 12) }
        })

        val langChoices = listOf(
            AppLanguage.AUTO to I18n.t("跟随系统", "System"),
            AppLanguage.ZH to "中文",
            AppLanguage.EN to "English"
        )
        val langTabs = mutableListOf<LinearLayout>()
        val langTexts = mutableListOf<TextView>()
        val langChecks = mutableListOf<ImageView>()
        val checkDrawable = UiKit.createCheckIcon(this, 12, Color.parseColor("#80D8FF"))
        val checkPx = UiKit.dp(this, 12)

        fun updateLangTabsUi() {
            langChoices.forEachIndexed { idx, (lang, _) ->
                val active = lang == selectedLang
                langTabs[idx].background = UiKit.segmentedOptionBg(this, active)
                langTexts[idx].setTextColor(if (active) Color.WHITE else UiKit.TEXT_SECONDARY)
                langChecks[idx].visibility = if (active) View.VISIBLE else View.GONE
            }
        }

        langChoices.forEachIndexed { idx, (lang, label) ->
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                setPadding(UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = UiKit.dp(this@MainActivity, 8)
                }
                setOnClickListener {
                    selectedLang = lang
                    updateLangTabsUi()
                }
            }
            val iv = ImageView(this).apply {
                setImageDrawable(checkDrawable)
                layoutParams = LinearLayout.LayoutParams(checkPx, checkPx).apply {
                    rightMargin = UiKit.dp(this@MainActivity, 5)
                }
            }
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                isSingleLine = true
            }
            tab.addView(iv)
            tab.addView(tv)
            langTabs.add(tab)
            langTexts.add(tv)
            langChecks.add(iv)
            langRow.addView(tab)
        }
        updateLangTabsUi()
        container.addView(langRow)

        // 2. 缓冲设置
        val cacheHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@MainActivity, 8) }
        }
        cacheHeaderRow.addView(TextView(this).apply {
            text = I18n.t("缓冲设置", "Cache Settings")
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiKit.dp(this@MainActivity, 10) }
        })
        cacheHeaderRow.addView(TextView(this).apply {
            text = I18n.t(
                "本机可用堆约 ${memPreset.maxHeapMb}MB · 推荐 T1 ${memPreset.recommendedTier1Mb}MB / T2 ${memPreset.recommendedTier2Mb}MB",
                "Heap ~${memPreset.maxHeapMb}MB · Suggested T1 ${memPreset.recommendedTier1Mb}MB / T2 ${memPreset.recommendedTier2Mb}MB"
            )
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        container.addView(cacheHeaderRow)

        val tiersRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun createTierColumn(
            title: String,
            subHint: String,
            initialText: String,
            hintText: String,
            enabled: Boolean,
            leftGapDp: Int
        ): Pair<LinearLayout, android.widget.EditText> {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (leftGapDp > 0) leftMargin = UiKit.dp(this@MainActivity, leftGapDp)
                }
            }
            col.addView(TextView(this).apply {
                text = title
                textSize = 13f
                setTextColor(if (enabled) UiKit.TEXT_PRIMARY else UiKit.TEXT_MUTED)
            })
            col.addView(TextView(this).apply {
                text = subHint
                textSize = 11f
                setTextColor(UiKit.TEXT_MUTED)
                setPadding(0, UiKit.dp(this@MainActivity, 2), 0, UiKit.dp(this@MainActivity, 5))
            })
            val edit = UiKit.darkEditText(this, hintText, initialText).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(InputFilter.LengthFilter(4))
                isEnabled = enabled
                isFocusable = enabled
                isFocusableInTouchMode = enabled
                alpha = if (enabled) 1.0f else 0.45f
            }
            col.addView(edit)
            return col to edit
        }

        val (colT1, t1Input) = createTierColumn(
            title = I18n.t("第 1 档 · 纯内存 (MB)", "Tier 1 · RAM (MB)"),
            subHint = I18n.t("推荐 ${memPreset.recommendedTier1Mb}MB", "Suggested ${memPreset.recommendedTier1Mb}MB"),
            initialText = initT1.toString(),
            hintText = "${memPreset.recommendedTier1Mb}",
            enabled = true,
            leftGapDp = 0
        )
        val (colT2, t2Input) = createTierColumn(
            title = I18n.t("第 2 档 · 扩容内存 (MB)", "Tier 2 · Expanded (MB)"),
            subHint = I18n.t("推荐 ${memPreset.recommendedTier2Mb}MB", "Suggested ${memPreset.recommendedTier2Mb}MB"),
            initialText = initT2.toString(),
            hintText = "${memPreset.recommendedTier2Mb}",
            enabled = true,
            leftGapDp = 10
        )
        val initUsbAvail = currentUsbAvailMb()
        val recT3 = CacheConfigHelper.recommendedTier3Mb(initUsbAvail)
        val (colT3, t3Input) = createTierColumn(
            title = I18n.t("第 3 档 · U盘缓存 (MB)", "Tier 3 · USB (MB)"),
            subHint = if (hasUsb) {
                I18n.t("推荐 ${recT3}MB（填0关闭）", "Suggested ${recT3}MB (0=Off)")
            } else {
                I18n.t("未检测到U盘（不可填）", "No USB detected")
            },
            initialText = if (hasUsb) initT3.toString() else "",
            hintText = if (hasUsb) "$recT3" else I18n.t("未插盘", "No USB"),
            enabled = hasUsb,
            leftGapDp = 10
        )

        tiersRow.addView(colT1)
        tiersRow.addView(colT2)
        tiersRow.addView(colT3)
        container.addView(tiersRow)

        val warnView = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.ACCENT_WARN)
            setPadding(0, UiKit.dp(this@MainActivity, 7), 0, 0)
            visibility = View.GONE
        }
        container.addView(warnView)

        fun refreshCacheWarnings() {
            val warns = mutableListOf<String>()
            val v1 = t1Input.text.toString().trim().toIntOrNull()
            val v2 = t2Input.text.toString().trim().toIntOrNull()
            val v3 = if (hasUsb) t3Input.text.toString().trim().toIntOrNull() else null

            if (v1 != null && v1 > memPreset.recommendedTier1Mb) {
                warns.add(I18n.t("T1 超过本机推荐值（${memPreset.recommendedTier1Mb}MB）", "T1 exceeds suggested (${memPreset.recommendedTier1Mb}MB)"))
            }
            if (v2 != null && v2 > memPreset.recommendedTier2Mb) {
                val severe = if (v2 > memPreset.safeMaxMemMb) {
                    I18n.t("，可能引发内存溢出闪退", ", may cause out-of-memory crash")
                } else ""
                warns.add(I18n.t("T2 超过本机推荐值（${memPreset.recommendedTier2Mb}MB$severe）", "T2 exceeds suggested (${memPreset.recommendedTier2Mb}MB$severe)"))
            }
            if (v1 != null && v2 != null && v2 < v1) {
                warns.add(I18n.t("T2 小于 T1，保存时将自动对齐为 T1", "T2 < T1; will align to T1 on save"))
            }
            if (hasUsb && v3 != null && v3 > 0) {
                val avail = currentUsbAvailMb()
                val safeT3 = CacheConfigHelper.safeMaxTier3Mb(avail)
                if (v3 > safeT3) {
                    warns.add(I18n.t("T3 超过 U 盘建议上限（${safeT3}MB / 可用 ${avail}MB）", "T3 exceeds USB limit (${safeT3}MB / ${avail}MB free)"))
                }
            }

            if (warns.isEmpty()) {
                warnView.visibility = View.GONE
            } else {
                warnView.text = I18n.t("提示：${warns.joinToString("；")}。", "Warning: ${warns.joinToString("; ")}.")
                warnView.visibility = View.VISIBLE
            }
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshCacheWarnings() }
        }
        t1Input.addTextChangedListener(watcher)
        t2Input.addTextChangedListener(watcher)
        if (hasUsb) t3Input.addTextChangedListener(watcher)
        refreshCacheWarnings()

        // 3. 匿名使用统计
        var selectedAnalytics = AnalyticsClient.isEnabled(this)
        val analyticsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiKit.dp(this@MainActivity, 14)
                bottomMargin = UiKit.dp(this@MainActivity, 2)
            }
        }
        analyticsRow.addView(TextView(this).apply {
            text = I18n.t("匿名使用统计", "Anonymous Stats")
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
            minWidth = labelMinW
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiKit.dp(this@MainActivity, 12) }
        })

        val analyticsChoices = listOf(
            true to I18n.t("开启（推荐）", "On (Recommended)"),
            false to I18n.t("关闭", "Off")
        )
        val analyticsTabs = mutableListOf<LinearLayout>()
        val analyticsTexts = mutableListOf<TextView>()
        val analyticsChecks = mutableListOf<ImageView>()

        fun updateAnalyticsTabsUi() {
            analyticsChoices.forEachIndexed { idx, (enabledVal, _) ->
                val active = enabledVal == selectedAnalytics
                analyticsTabs[idx].background = UiKit.segmentedOptionBg(this, active)
                analyticsTexts[idx].setTextColor(if (active) Color.WHITE else UiKit.TEXT_SECONDARY)
                analyticsChecks[idx].visibility = if (active) View.VISIBLE else View.GONE
            }
        }

        fun showAnalyticsDisableConfirm() {
            val confirmBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.TRANSPARENT)
                setPadding(
                    UiKit.dp(this@MainActivity, 22),
                    UiKit.dp(this@MainActivity, 14),
                    UiKit.dp(this@MainActivity, 22),
                    UiKit.dp(this@MainActivity, 16)
                )
            }
            confirmBox.addView(TextView(this).apply {
                text = I18n.t(
                    "外壳播放器完全免费且无广告。匿名统计仅用于了解装机版本、电视机型和软件使用时长，绝不收集任何影片名称、文件路径或局域网地址。\n\n这些基础数据能帮助开发者持续优化电视适配，真诚希望您能保持开启。",
                    "ShellPlayer is completely free and ad-free. Anonymous stats only record app version, TV model, and usage duration — never movie titles, paths, or network addresses.\n\nThis helps us improve TV compatibility. Please consider keeping it on."
                )
                textSize = 14f
                setTextColor(UiKit.TEXT_PRIMARY)
                setLineSpacing(UiKit.dp(this@MainActivity, 3).toFloat(), 1f)
            })

            val confirmDialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
                .setCustomTitle(UiKit.dialogTitleView(this, I18n.t("希望您能保持开启", "Please Keep Stats On")))
                .setView(confirmBox)
                .create()

            val actionRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, UiKit.dp(this@MainActivity, 16), 0, 0)
            }
            actionRow.addView(UiKit.tvButton(this, I18n.t("仍然关闭", "Still Turn Off")) {
                selectedAnalytics = false
                updateAnalyticsTabsUi()
                confirmDialog.dismiss()
            })
            val keepBtn = UiKit.tvButton(this, I18n.t("保持开启", "Keep On"), normalColor = UiKit.ACCENT_BLUE) {
                selectedAnalytics = true
                updateAnalyticsTabsUi()
                confirmDialog.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
            }
            actionRow.addView(keepBtn)
            confirmBox.addView(actionRow)

            UiKit.showDarkDialog(confirmDialog)
            keepBtn.post { keepBtn.requestFocusFromTouch() }
        }

        analyticsChoices.forEachIndexed { idx, (enabledVal, label) ->
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                setPadding(UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = UiKit.dp(this@MainActivity, 8)
                }
                setOnClickListener {
                    if (!enabledVal && selectedAnalytics) {
                        showAnalyticsDisableConfirm()
                    } else {
                        selectedAnalytics = enabledVal
                        updateAnalyticsTabsUi()
                    }
                }
            }
            val iv = ImageView(this).apply {
                setImageDrawable(checkDrawable)
                layoutParams = LinearLayout.LayoutParams(checkPx, checkPx).apply {
                    rightMargin = UiKit.dp(this@MainActivity, 5)
                }
            }
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                isSingleLine = true
            }
            tab.addView(iv)
            tab.addView(tv)
            analyticsTabs.add(tab)
            analyticsTexts.add(tv)
            analyticsChecks.add(iv)
            analyticsRow.addView(tab)
        }
        updateAnalyticsTabsUi()
        container.addView(analyticsRow)

        container.addView(TextView(this).apply {
            text = I18n.t(
                "仅统计版本、机型与使用时长，绝不收集影片名、路径或网络地址",
                "Only records version, device & usage time; never collects filenames or addresses"
            )
            textSize = 11f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@MainActivity, 4), 0, 0)
        })

        // 4. 字幕字体（本地 / U盘 / 已配置的网络源导入；删除或手机上传走首页扫码配置）
        val fontSummaryView = TextView(this).apply {
            textSize = 11f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@MainActivity, 4), 0, 0)
        }

        fun refreshFontSummary() {
            val count = SubtitleFontManager.listFonts(this).size
            val activeCn = SubtitleFontManager.labelForSelection(this, isEnglish = false)
            fontSummaryView.text = if (count > 0) {
                I18n.t(
                    "已导入 $count 款自定义字体 · 当前中文：$activeCn（管理/删除或手机上传请用首页【扫码配置】）",
                    "$count custom font(s) · Active CN: $activeCn (manage/delete or upload via [QR Config])"
                )
            } else {
                I18n.t(
                    "当前中文：$activeCn · 支持从本机、U盘或已配置网络源导入，也可用首页【扫码配置】手机上传",
                    "Active CN: $activeCn · Import from Local/USB/Network or upload via [QR Config] on Home"
                )
            }
        }

        val fontRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiKit.dp(this@MainActivity, 14)
                bottomMargin = UiKit.dp(this@MainActivity, 2)
            }
        }
        fontRow.addView(TextView(this).apply {
            text = I18n.t("字幕字体", "Subtitle Fonts")
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
            minWidth = labelMinW
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = UiKit.dp(this@MainActivity, 12) }
        })
        fontRow.addView(
            UiKit.tvButton(
                this,
                I18n.t("导入字体（本地 / U盘 / 网络）", "Import Font (Local / USB / Network)"),
                normalColor = UiKit.BG_CARD
            ) {
                showFontImporterDialog { refreshFontSummary() }
            }.apply {
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        container.addView(fontRow)
        refreshFontSummary()
        container.addView(fontSummaryView)

        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, I18n.t("播放器设置", "Player Settings")))
            .setView(scroll.apply { addView(container) })
            .create()

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, UiKit.dp(this@MainActivity, 16), 0, 0)
        }

        btnRow.addView(UiKit.tvButton(this, I18n.t("恢复推荐值", "Reset Defaults")) {
            t1Input.setText(memPreset.recommendedTier1Mb.toString())
            t2Input.setText(memPreset.recommendedTier2Mb.toString())
            if (hasUsb) {
                t3Input.setText(CacheConfigHelper.recommendedTier3Mb(currentUsbAvailMb()).toString())
            }
            refreshCacheWarnings()
        })

        btnRow.addView(UiKit.tvButton(this, I18n.t("一键清理缓存", "Clear Cache")) {
            val n = StorageHelper.cleanAllTempCaches(this)
            Toast.makeText(
                this,
                I18n.t("已清理 $n 个临时缓存文件（含字幕与海报缓存）", "Cleared $n temp cache files"),
                Toast.LENGTH_SHORT
            ).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
        })

        btnRow.addView(UiKit.tvButton(this, I18n.t("保存设置", "Save"), normalColor = UiKit.ACCENT_BLUE) {
            val parsedT1 = (t1Input.text.toString().trim().toIntOrNull() ?: memPreset.recommendedTier1Mb).coerceAtLeast(4)
            val parsedT2 = (t2Input.text.toString().trim().toIntOrNull() ?: memPreset.recommendedTier2Mb).coerceAtLeast(parsedT1)
            val parsedT3 = if (hasUsb) {
                (t3Input.text.toString().trim().toIntOrNull() ?: initT3).coerceAtLeast(0)
            } else {
                settings.tier3UsbMb
            }
            AppStore.saveSettings(
                this,
                AppSettings(
                    usbCachePath = "",
                    tier1MemMb = parsedT1,
                    tier2MemMb = parsedT2,
                    tier3UsbMb = parsedT3,
                    language = selectedLang.code
                )
            )
            AnalyticsClient.setEnabled(this, selectedAnalytics)
            Toast.makeText(this, I18n.t("设置已保存", "Settings saved"), Toast.LENGTH_SHORT).show()
            dialog.dismiss()
            if (selectedLang != initialLang) {
                recreate()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
        })

        container.addView(btnRow)
        UiKit.showDarkDialog(dialog)
    }

    private fun updateAboutButtonBadge() {
        if (!::aboutBtn.isInitialized) return
        val base = I18n.t("关于", "About")
        if (AppAboutManager.hasUpdate(this)) {
            val sb = SpannableStringBuilder("$base ●")
            sb.setSpan(
                ForegroundColorSpan(Color.parseColor("#FF5252")),
                base.length + 1,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            aboutBtn.text = sb
        } else {
            aboutBtn.text = base
        }
    }

    private fun showAboutDialog() {
        aboutServer?.stop()
        val server = AboutLandingServer(this)
        val landingUrl = server.start()
        aboutServer = server

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(
                UiKit.dp(this@MainActivity, 22),
                UiKit.dp(this@MainActivity, 12),
                UiKit.dp(this@MainActivity, 22),
                UiKit.dp(this@MainActivity, 16)
            )
        }

        val versionHeader = TextView(this).apply {
            text = "${I18n.appName()}  v${BuildConfig.VERSION_NAME}"
            textSize = 15f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8))
        }
        container.addView(versionHeader)

        val updateBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBg(this@MainActivity, Color.parseColor("#1D3557"), 8, UiKit.ACCENT_BLUE, 1)
            setPadding(
                UiKit.dp(this@MainActivity, 12),
                UiKit.dp(this@MainActivity, 9),
                UiKit.dp(this@MainActivity, 12),
                UiKit.dp(this@MainActivity, 9)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@MainActivity, 12) }
            visibility = View.GONE
        }
        val updateHeadline = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#69F0AE"))
        }
        val updateNotes = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.TEXT_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, UiKit.dp(this@MainActivity, 3), 0, 0)
        }
        updateBanner.addView(updateHeadline)
        updateBanner.addView(updateNotes)
        container.addView(updateBanner)

        // 左右双二维码行：左=外壳Logo（项目主页与下载），右=咖啡图标（支付宝打赏）
        val qrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val qrSizePx = UiKit.dp(this, 164)

        fun createQrCard(leftMarginDp: Int): Triple<LinearLayout, ImageView, Pair<TextView, TextView>> {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = UiKit.roundedBg(this@MainActivity, UiKit.BG_CARD, 10, UiKit.BORDER_NORMAL, 1)
                setPadding(
                    UiKit.dp(this@MainActivity, 14),
                    UiKit.dp(this@MainActivity, 14),
                    UiKit.dp(this@MainActivity, 14),
                    UiKit.dp(this@MainActivity, 12)
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (leftMarginDp > 0) leftMargin = UiKit.dp(this@MainActivity, leftMarginDp)
                }
            }
            val qrIv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                layoutParams = LinearLayout.LayoutParams(qrSizePx, qrSizePx)
            }
            val titleTv = TextView(this).apply {
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(UiKit.TEXT_PRIMARY)
                setPadding(0, UiKit.dp(this@MainActivity, 10), 0, UiKit.dp(this@MainActivity, 4))
            }
            val subTv = TextView(this).apply {
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(UiKit.TEXT_SECONDARY)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(qrIv)
            card.addView(titleTv)
            card.addView(subTv)
            return Triple(card, qrIv, titleTv to subTv)
        }

        val (leftCard, leftQrIv, leftTexts) = createQrCard(leftMarginDp = 0)
        val (rightCard, rightQrIv, rightTexts) = createQrCard(leftMarginDp = 14)
        qrRow.addView(leftCard)
        qrRow.addView(rightCard)
        container.addView(qrRow)

        fun bindContent(cfg: AppRemoteConfig) {
            val hasNew = AppAboutManager.hasUpdate(cfg)
            if (hasNew) {
                updateBanner.visibility = View.VISIBLE
                val tagText = cfg.releaseTag.ifBlank { "v${cfg.latestVersion}" }
                updateHeadline.text = I18n.t("发现新版本 $tagText", "New Version Available: $tagText")
                if (cfg.releaseTitle.isNotBlank()) {
                    updateNotes.text = cfg.releaseTitle
                    updateNotes.visibility = View.VISIBLE
                } else {
                    updateNotes.visibility = View.GONE
                }
            } else {
                updateBanner.visibility = View.GONE
            }

            // 左侧：外壳播放器 Logo 二维码（同 Wi-Fi 打开本地落地页；无局域网时退回 GitHub 主页）
            val leftTargetUrl = landingUrl ?: cfg.githubUrl
            leftQrIv.setImageBitmap(AppAboutManager.generateAppLogoQr(this, leftTargetUrl, qrSizePx))
            leftTexts.first.text = if (hasNew) {
                val tagText = cfg.releaseTag.ifBlank { "v${cfg.latestVersion}" }
                I18n.t("扫码下载新版 $tagText", "Scan to Get $tagText")
            } else {
                I18n.t("GitHub 主页与下载", "GitHub & Download")
            }
            leftTexts.first.setTextColor(if (hasNew) Color.parseColor("#69F0AE") else UiKit.TEXT_PRIMARY)
            leftTexts.second.text = if (landingUrl != null) {
                I18n.t("手机同 Wi-Fi 扫码获取主页与双线下载\n$landingUrl", "Scan on same Wi-Fi for repo & downloads\n$landingUrl")
            } else {
                I18n.t("手机扫码访问 GitHub 开源主页", "Scan to visit GitHub repository")
            }

            // 右侧：咖啡图标支付宝打赏码
            val donateUrl = if (I18n.isChinese()) cfg.donateZh else cfg.donateEn
            rightQrIv.setImageBitmap(AppAboutManager.generateCoffeeQr(donateUrl, qrSizePx))
            rightTexts.first.text = if (I18n.isChinese()) cfg.donateTipZh else cfg.donateTipEn
            rightTexts.second.text = I18n.t("支付宝扫码请作者喝杯咖啡", "Scan with Alipay to support")
        }

        bindContent(AppAboutManager.getCachedConfig(this))

        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, I18n.t("关于 ${I18n.appName()}", "About ${I18n.appName()}")))
            .setView(container)
            .setOnDismissListener {
                aboutServer?.stop()
                aboutServer = null
            }
            .create()

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, UiKit.dp(this@MainActivity, 14), 0, 0)
        }

        lateinit var checkBtn: Button
        checkBtn = UiKit.tvButton(this, I18n.t("检查更新", "Check Updates")) {
            checkBtn.isEnabled = false
            checkBtn.text = I18n.t("检查中...", "Checking...")
            AppAboutManager.refreshAsync(this) { cfg, _, success ->
                if (isFinishing || !dialog.isShowing) return@refreshAsync
                checkBtn.isEnabled = true
                checkBtn.text = I18n.t("检查更新", "Check Updates")
                bindContent(cfg)
                updateAboutButtonBadge()
                val msg = when {
                    !success -> I18n.t("检查更新失败，请确认网络连接", "Update check failed, please check network")
                    AppAboutManager.hasUpdate(cfg) -> {
                        val tagText = cfg.releaseTag.ifBlank { "v${cfg.latestVersion}" }
                        I18n.t("发现新版本：$tagText", "New version found: $tagText")
                    }
                    else -> I18n.t("当前已是最新版本（v${BuildConfig.VERSION_NAME}）", "Already up to date (v${BuildConfig.VERSION_NAME})")
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
        btnRow.addView(checkBtn)

        val closeBtn = UiKit.tvButton(this, I18n.t("关闭", "Close"), normalColor = UiKit.ACCENT_BLUE) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
        }
        btnRow.addView(closeBtn)
        container.addView(btnRow)

        UiKit.showDarkDialog(dialog)
        closeBtn.post { closeBtn.requestFocusFromTouch() }
    }
}
