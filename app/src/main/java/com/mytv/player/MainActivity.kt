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
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    private lateinit var recentSection: LinearLayout
    private lateinit var recentRow: LinearLayout
    private lateinit var gridView: GridView
    private lateinit var emptyHint: TextView

    private val shortcuts = mutableListOf<ShortcutItem>()
    private var lastSelectedGridPos: Int = -1
    private var webServer: WebConfigServer? = null
    private var qrDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupUi()
        requestStoragePermissions()
    }

    override fun onResume() {
        super.onResume()
        refreshRecent()
        refreshGrid()
    }

    override fun onDestroy() {
        super.onDestroy()
        webServer?.stop()
    }

    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_ROOT)
            setPadding(
                UiKit.dp(this@MainActivity, 32),
                UiKit.dp(this@MainActivity, 20),
                UiKit.dp(this@MainActivity, 32),
                UiKit.dp(this@MainActivity, 16)
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 14))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 25f
            setTextColor(UiKit.TEXT_PRIMARY)
        })
        titleCol.addView(TextView(this).apply {
            text = "系统原生内核 · 音频直通 · SMB / FTP / WebDAV 自适应缓冲"
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
        })
        topBar.addView(titleCol)

        fun addTopBtn(label: String, accent: Boolean = false, action: () -> Unit) {
            val btn = UiKit.tvButton(
                this,
                label,
                normalColor = if (accent) Color.parseColor("#1D3557") else UiKit.BG_CARD,
                onClick = action
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
            }
            topBar.addView(btn)
        }

        addTopBtn("+ 连接网络源", accent = true) { showAddRemoteDialog() }
        addTopBtn("+ 本地 / U盘") { showLocalFolderPicker() }
        addTopBtn("扫码配置") { showQrConfigDialog() }
        addTopBtn("设置") { showSettingsDialog() }
        root.addView(topBar)

        recentSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 14))
            visibility = View.GONE
        }
        recentSection.addView(TextView(this).apply {
            text = "最近观看（确定直接续播，菜单键/长按可清除）"
            textSize = 15f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8))
        })
        recentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        recentSection.addView(recentRow)
        root.addView(recentSection)

        root.addView(TextView(this).apply {
            text = "我的快捷文件夹"
            textSize = 17f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 10))
        })

        emptyHint = TextView(this).apply {
            text = "首页还没有快捷文件夹。\n点上方【+ 连接网络源】（SMB / FTP / WebDAV）或【扫码配置】进入目录后，再点【保存并钉到首页】即可固定常用目录。"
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

        root.addView(TextView(this).apply {
            text = "提示：选中卡片按【确定键】进入，按【菜单键 / 长按确定】可测试、编辑、重命名或删除"
            textSize = 12f
            setTextColor(UiKit.TEXT_MUTED)
            setPadding(0, UiKit.dp(this@MainActivity, 8), 0, 0)
        })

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

    private fun refreshRecent() {
        val recent = AppStore.getRecentRecords(this, 4)
        recentRow.removeAllViews()
        if (recent.isEmpty()) {
            recentSection.visibility = View.GONE
            return
        }
        recentSection.visibility = View.VISIBLE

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

            card.addView(TextView(this).apply {
                text = rec.fileName
                textSize = 14f
                setTextColor(UiKit.TEXT_PRIMARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })

            val timeText = if (rec.durationMs > 0) {
                "${MediaFormats.formatDuration(rec.positionMs)} / ${MediaFormats.formatDuration(rec.durationMs)}"
            } else {
                "上次观看"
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
            Toast.makeText(this, "该记录缺少来源信息，无法续播", Toast.LENGTH_SHORT).show()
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
        val items = arrayOf("立即续播", "删除此条记录", "清空全部最近观看")
        AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, rec.fileName))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> resumeRecentRecord(rec)
                    1 -> {
                        AppStore.removePlaybackRecord(this, rec.videoKey)
                        refreshRecent()
                    }
                    2 -> {
                        AppStore.clearPlaybackRecords(this)
                        refreshRecent()
                    }
                }
            }
            .show()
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
                            if (isLocalOnline) "外接U盘 · 在线" else "外接U盘 · 未连接"
                        } else {
                            "本地文件夹"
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
            Toast.makeText(this, "该目录或 U 盘当前未连接：${item.path}", Toast.LENGTH_LONG).show()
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
        val options = mutableListOf("打开目录", "重命名快捷方式", "删除快捷方式")
        if (item.type != SourceType.LOCAL) {
            options.add(1, "测试 ${item.type.displayName} 连接")
            options.add(2, "编辑服务器配置")
        }
        AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, item.name))
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "打开目录" -> openShortcut(item)
                    "测试 ${item.type.displayName} 连接" -> runQuickRemoteTest(item)
                    "编辑服务器配置" -> showAddRemoteDialog(item)
                    "重命名快捷方式" -> showRenameDialog(item)
                    "删除快捷方式" -> {
                        AppStore.deleteShortcut(this, item.id)
                        refreshGrid()
                        Toast.makeText(this, "已移除快捷方式", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun runQuickRemoteTest(item: ShortcutItem) {
        Toast.makeText(this, "正在测试 ${item.type.displayName} 连接...", Toast.LENGTH_SHORT).show()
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
        val input = UiKit.darkEditText(this, "新名称", item.name)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 8))
            addView(input)
        }
        AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, "重命名"))
            .setView(box)
            .setPositiveButton("确定") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    AppStore.addOrUpdateShortcut(this, item.copy(name = newName))
                    refreshGrid()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 暗黑单选弹窗（替代系统白底 Spinner 下拉框）
     */
    private fun showDarkOptionPicker(
        title: String,
        options: List<String>,
        selectedIdx: Int,
        onPicked: (Int) -> Unit
    ) {
        val checkIcon = UiKit.createCheckIcon(this, 15)
        val iconPx = UiKit.dp(this, 16)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 10))
        }

        val listView = ListView(this).apply {
            divider = null
            selector = UiKit.listSelectorBg(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        container.addView(listView)

        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, title))
            .setView(container)
            .create()

        listView.adapter = object : ArrayAdapter<String>(this, 0, options) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val isSel = position == selectedIdx
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(UiKit.dp(context, 12), UiKit.dp(context, 12), UiKit.dp(context, 12), UiKit.dp(context, 12))
                }
                row.addView(ImageView(context).apply {
                    setImageDrawable(checkIcon)
                    visibility = if (isSel) View.VISIBLE else View.INVISIBLE
                    layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                        rightMargin = UiKit.dp(context, 10)
                    }
                })
                row.addView(TextView(context).apply {
                    text = getItem(position)
                    textSize = 15f
                    setTextColor(if (isSel) Color.parseColor("#80D8FF") else UiKit.TEXT_PRIMARY)
                })
                return row
            }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            dialog.dismiss()
            onPicked(position)
        }
        dialog.show()
    }

    /**
     * 统一网络源连接弹窗：暗黑居中顶栏 + 分段按钮切换 SMB / FTP / WebDAV
     */
    private fun showAddRemoteDialog(editing: ShortcutItem? = null) {
        val remoteTypes = listOf(SourceType.SMB, SourceType.FTP, SourceType.WEBDAV)
        val tabTitles = listOf("SMB 共享", "FTP", "WebDAV")
        var selectedType = editing?.type ?: SourceType.SMB

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SURFACE)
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

        val nameInput = if (editing != null) UiKit.darkEditText(this, "快捷名称", editing.name) else null
        val hostLabel = UiKit.fieldLabel(this, "主机 IP *")
        val hostInput = UiKit.darkEditText(this, "服务器 IP，如 192.168.1.9", editing?.host ?: "")
        val portLabel = UiKit.fieldLabel(this, "端口")
        val portInput = UiKit.darkEditText(
            this,
            "默认 445",
            (editing?.port?.takeIf { it > 0 } ?: 445).toString()
        ).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val userInput = UiKit.darkEditText(this, "用户名（匿名访客可留空）", editing?.username ?: "")
        val passInput = UiKit.darkEditText(this, "密码", editing?.password ?: "").apply {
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
                    protoDescView.text = "自动探测 SMB 3.0 → 2.0 → 1.0，局域网与 VPN 推荐首选"
                    hostLabel.text = "服务器 IP / 主机名 *"
                    hostInput.hint = "例如 192.168.1.9"
                    portLabel.visibility = View.VISIBLE
                    portInput.visibility = View.VISIBLE
                    if (resetPort) portInput.setText("445")
                    statusView.text = "测试成功后直接进入浏览，进入目标目录再点【保存并钉到首页】。"
                }
                SourceType.FTP -> {
                    protoDescView.text = "支持 64 位大文件 FTP，自动探测 UTF-8 / GB18030 中文编码"
                    hostLabel.text = "FTP 服务器 IP / 主机名 *"
                    hostInput.hint = "例如 192.168.1.9"
                    portLabel.visibility = View.VISIBLE
                    portInput.visibility = View.VISIBLE
                    if (resetPort) portInput.setText("21")
                    statusView.text = "被动模式直连；测试成功后直接进入目录浏览。"
                }
                SourceType.WEBDAV -> {
                    protoDescView.text = "兼容 Alist / 群晖 / 飞牛，支持 HTTP 与自签名 HTTPS"
                    hostLabel.text = "WebDAV 完整服务地址 *"
                    hostInput.hint = "例如 http://192.168.1.9:5244/dav"
                    portLabel.visibility = View.GONE
                    portInput.visibility = View.GONE
                    statusView.text = "测试成功后直接进入目录浏览，支持原生 Range 快进。"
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

        container.addView(UiKit.fieldLabel(this, "协议类型"))
        container.addView(protoRow)
        container.addView(protoDescView)
        if (nameInput != null) {
            container.addView(UiKit.fieldLabel(this, "快捷名称"))
            container.addView(nameInput)
        }
        container.addView(hostLabel)
        container.addView(hostInput)
        container.addView(portLabel)
        container.addView(portInput)
        container.addView(UiKit.fieldLabel(this, "用户名"))
        container.addView(userInput)
        container.addView(UiKit.fieldLabel(this, "密码"))
        container.addView(passInput)
        container.addView(statusView)

        val dialogTitle = if (editing == null) "连接网络服务器" else "编辑 ${editing.type.displayName} 配置"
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
            if (editing == null) "连接测试并进入" else "连接测试",
            normalColor = UiKit.ACCENT_BLUE
        ) {
            val draft = buildDraft()
            if (draft.host.isBlank()) {
                statusView.setTextColor(Color.parseColor("#EF9A9A"))
                statusView.text = "请先填写服务器地址"
                return@tvButton
            }
            statusView.setTextColor(UiKit.ACCENT_ORANGE)
            statusView.text = "正在测试 ${draft.type.displayName} 连接..."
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
            val saveBtn = UiKit.tvButton(this, "仅保存修改") {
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
        dialog.show()
    }

    private fun showLocalFolderPicker() {
        val roots = StorageHelper.detectStorageRoots(this)
        if (roots.isEmpty()) {
            Toast.makeText(this, "未检测到可读存储目录，请先授予存储权限", Toast.LENGTH_LONG).show()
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
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 14))
        }

        val pathLabel = TextView(this).apply {
            text = "请选择存储设备或进入具体子目录"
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
            .setCustomTitle(UiKit.dialogTitleView(this, "添加本地 / U 盘文件夹"))
            .setView(container)
            .create()

        val pinBtn = UiKit.tvButton(this, "保存并钉到首页", normalColor = UiKit.ACCENT_BLUE) {
            val target = currentDir
            if (target == null) {
                Toast.makeText(this, "请先点进一个存储设备或文件夹", Toast.LENGTH_SHORT).show()
                return@tvButton
            }
            val label = target.name.ifBlank { target.absolutePath }
            AppStore.addOrUpdateShortcut(
                this,
                ShortcutItem(name = label, type = SourceType.LOCAL, path = target.absolutePath)
            )
            refreshGrid()
            dialog.dismiss()
            Toast.makeText(this, "已保存并钉到首页：$label", Toast.LENGTH_SHORT).show()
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
                pathLabel.text = "存储设备列表（选一个进入，再选具体文件夹）"
                roots.forEach { r ->
                    displayItems.add("${r.label}  [${r.path}]" to File(r.path))
                }
            } else {
                pathLabel.text = "当前位置：${dir.absolutePath}"
                displayItems.add("返回上一级" to null)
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
        dialog.show()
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
            }
        )
        val url = server.start()
        if (url == null) {
            Toast.makeText(this, "启动局域网配置服务失败，请检查电视网络连接", Toast.LENGTH_LONG).show()
            return
        }
        webServer = server

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 24), UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 24), UiKit.dp(this@MainActivity, 20))
        }

        val qrSize = UiKit.dp(this, 220)
        val qrView = ImageView(this).apply {
            setImageBitmap(WebConfigServer.generateQrBitmap(url, qrSize))
            setBackgroundColor(Color.WHITE)
            setPadding(UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 8))
        }
        box.addView(qrView)

        box.addView(TextView(this).apply {
            text = "手机连同一 Wi-Fi，扫码或浏览器打开：\n$url"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, UiKit.dp(this@MainActivity, 14), 0, UiKit.dp(this@MainActivity, 6))
        })

        box.addView(TextView(this).apply {
            text = "支持手机输入 SMB / FTP / WebDAV 并测试直达电视浏览。"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_SECONDARY)
        })

        qrDialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, "手机扫码配置"))
            .setView(box)
            .setPositiveButton("完成并关闭") { d, _ -> d.dismiss() }
            .setOnDismissListener {
                webServer?.stop()
                webServer = null
                qrDialog = null
            }
            .show()
    }

    private fun showSettingsDialog() {
        val repoUrl = "https://github.com/birdstudy-nj/ShellPlayer"
        val settings = AppStore.getSettings(this)
        val memPreset = CacheConfigHelper.memoryPreset()
        val writableUsbs = StorageHelper.detectWritableUsbCacheDirs(this)
        val hasUsb = writableUsbs.isNotEmpty()

        val usbOptions = mutableListOf<Pair<String, String>>()
        if (hasUsb) {
            usbOptions.add("自动选择外接 U 盘（不写内置闪存）" to "")
            writableUsbs.forEach { dir ->
                val availMb = CacheConfigHelper.availableSpaceMb(dir)
                usbOptions.add("外接盘：${dir.name}（可用 ${availMb}MB）" to dir.absolutePath)
            }
        } else {
            usbOptions.add("未检测到可写外接 U 盘（仅用纯内存，不写内置闪存）" to "")
        }
        var selectedUsbIdx = usbOptions.indexOfFirst { it.second == settings.usbCachePath }.coerceAtLeast(0)

        fun currentUsbAvailMb(): Int {
            if (!hasUsb) return 0
            val chosenPath = usbOptions.getOrNull(selectedUsbIdx)?.second.orEmpty()
            val dir = if (chosenPath.isNotBlank()) File(chosenPath) else writableUsbs.first()
            return CacheConfigHelper.availableSpaceMb(dir)
        }

        val initT1 = CacheConfigHelper.effectiveTier1Mb(settings)
        val initT2 = CacheConfigHelper.effectiveTier2Mb(settings)
        val initT3 = CacheConfigHelper.effectiveTier3Mb(settings)

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SURFACE)
            setPadding(UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 16))
        }

        container.addView(TextView(this).apply {
            text = "自适应三档缓冲配置（本机可用堆约 ${memPreset.maxHeapMb}MB · 推荐 T1 ${memPreset.recommendedTier1Mb}MB / T2 ${memPreset.recommendedTier2Mb}MB）"
            textSize = 13f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8))
        })

        // 三栏自定义输入框：T1 纯内存 / T2 扩容内存 / T3 外接 U 盘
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
            title = "第 1 档 · 纯内存 (MB)",
            subHint = "推荐 ${memPreset.recommendedTier1Mb}MB",
            initialText = initT1.toString(),
            hintText = "${memPreset.recommendedTier1Mb}",
            enabled = true,
            leftGapDp = 0
        )
        val (colT2, t2Input) = createTierColumn(
            title = "第 2 档 · 扩容内存 (MB)",
            subHint = "推荐 ${memPreset.recommendedTier2Mb}MB",
            initialText = initT2.toString(),
            hintText = "${memPreset.recommendedTier2Mb}",
            enabled = true,
            leftGapDp = 10
        )
        val initUsbAvail = currentUsbAvailMb()
        val recT3 = CacheConfigHelper.recommendedTier3Mb(initUsbAvail)
        val (colT3, t3Input) = createTierColumn(
            title = "第 3 档 · U盘缓存 (MB)",
            subHint = if (hasUsb) "推荐 ${recT3}MB（填0关闭）" else "未检测到U盘（不可填）",
            initialText = if (hasUsb) initT3.toString() else "",
            hintText = if (hasUsb) "$recT3" else "未插盘",
            enabled = hasUsb,
            leftGapDp = 10
        )

        tiersRow.addView(colT1)
        tiersRow.addView(colT2)
        tiersRow.addView(colT3)
        container.addView(tiersRow)

        // 实时超限橘红色提醒
        val warnView = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.ACCENT_WARN)
            setPadding(0, UiKit.dp(this@MainActivity, 7), 0, UiKit.dp(this@MainActivity, 2))
            visibility = View.GONE
        }
        container.addView(warnView)

        fun refreshCacheWarnings() {
            val warns = mutableListOf<String>()
            val v1 = t1Input.text.toString().trim().toIntOrNull()
            val v2 = t2Input.text.toString().trim().toIntOrNull()
            val v3 = if (hasUsb) t3Input.text.toString().trim().toIntOrNull() else null

            if (v1 != null && v1 > memPreset.recommendedTier1Mb) {
                warns.add("T1 超过本机推荐值（${memPreset.recommendedTier1Mb}MB）")
            }
            if (v2 != null && v2 > memPreset.recommendedTier2Mb) {
                val severe = if (v2 > memPreset.safeMaxMemMb) "，可能引发内存溢出闪退" else ""
                warns.add("T2 超过本机推荐值（${memPreset.recommendedTier2Mb}MB$severe）")
            }
            if (v1 != null && v2 != null && v2 < v1) {
                warns.add("T2 小于 T1，保存时将自动对齐为 T1")
            }
            if (hasUsb && v3 != null && v3 > 0) {
                val avail = currentUsbAvailMb()
                val safeT3 = CacheConfigHelper.safeMaxTier3Mb(avail)
                if (v3 > safeT3) {
                    warns.add("T3 超过 U 盘建议上限（${safeT3}MB / 可用 ${avail}MB）")
                }
            }

            if (warns.isEmpty()) {
                warnView.visibility = View.GONE
            } else {
                warnView.text = "提示：${warns.joinToString("；")}。"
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

        // 第 3 档外接 U 盘路径选择条
        container.addView(UiKit.fieldLabel(this, "外接 U 盘缓存路径（仅允许通过校验的真实 U 盘）"))
        val usbSelectorText = TextView(this).apply {
            text = usbOptions[selectedUsbIdx].first
            textSize = 14f
            setTextColor(if (hasUsb) UiKit.TEXT_PRIMARY else UiKit.TEXT_MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val arrowPx = UiKit.dp(this, 12)
        val usbSelectorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = hasUsb
            isClickable = hasUsb
            alpha = if (hasUsb) 1.0f else 0.55f
            background = UiKit.focusableCardBg(this@MainActivity, 6)
            setPadding(UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 10))
            addView(usbSelectorText)
            if (hasUsb) {
                addView(ImageView(this@MainActivity).apply {
                    setImageDrawable(UiKit.createArrowDownIcon(this@MainActivity, 12, UiKit.TEXT_SECONDARY))
                    layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                        leftMargin = UiKit.dp(this@MainActivity, 10)
                    }
                })
                setOnClickListener {
                    showDarkOptionPicker(
                        title = "选择外接 U 盘缓存盘",
                        options = usbOptions.map { it.first },
                        selectedIdx = selectedUsbIdx
                    ) { picked ->
                        selectedUsbIdx = picked
                        usbSelectorText.text = usbOptions[picked].first
                        refreshCacheWarnings()
                    }
                }
            }
        }
        container.addView(usbSelectorRow)

        // 关于卡片（方案 A 左右布局：左侧纯文字版本号/仓库信息，右侧直接展示二维码，不调用电视浏览器）
        container.addView(UiKit.fieldLabel(this, "关于 ${getString(R.string.app_name)}"))
        val aboutCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.roundedBg(this@MainActivity, UiKit.BG_CARD, 8, UiKit.BORDER_NORMAL, 1)
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@MainActivity, 12) }
        }

        val aboutLeft = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = UiKit.dp(this@MainActivity, 14)
            }
        }
        aboutLeft.addView(TextView(this).apply {
            text = "当前版本：v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
        })
        aboutLeft.addView(TextView(this).apply {
            text = repoUrl
            textSize = 13f
            setTextColor(Color.parseColor("#64B5F6"))
            setPadding(0, UiKit.dp(this@MainActivity, 6), 0, UiKit.dp(this@MainActivity, 6))
        })
        aboutLeft.addView(TextView(this).apply {
            text = "手机扫码访问项目主页 · 点亮 Star 支持开源项目"
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
        })
        aboutCard.addView(aboutLeft)

        val qrPx = UiKit.dp(this, 102)
        aboutCard.addView(ImageView(this).apply {
            setImageBitmap(WebConfigServer.generateQrBitmap(repoUrl, qrPx))
            setBackgroundColor(Color.WHITE)
            setPadding(UiKit.dp(this@MainActivity, 5), UiKit.dp(this@MainActivity, 5), UiKit.dp(this@MainActivity, 5), UiKit.dp(this@MainActivity, 5))
            layoutParams = LinearLayout.LayoutParams(qrPx, qrPx)
        })
        container.addView(aboutCard)

        val dialog = AlertDialog.Builder(this, UiKit.darkDialogTheme())
            .setCustomTitle(UiKit.dialogTitleView(this, "播放器设置"))
            .setView(scroll.apply { addView(container) })
            .create()

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, UiKit.dp(this@MainActivity, 4), 0, 0)
        }

        btnRow.addView(UiKit.tvButton(this, "恢复推荐值") {
            t1Input.setText(memPreset.recommendedTier1Mb.toString())
            t2Input.setText(memPreset.recommendedTier2Mb.toString())
            if (hasUsb) {
                t3Input.setText(CacheConfigHelper.recommendedTier3Mb(currentUsbAvailMb()).toString())
            }
            refreshCacheWarnings()
        })

        btnRow.addView(UiKit.tvButton(this, "一键清理缓存") {
            val n = StorageHelper.cleanAllTempCaches(this)
            Toast.makeText(this, "已清理 $n 个临时缓存文件（含字幕与海报缓存）", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
        })

        btnRow.addView(UiKit.tvButton(this, "保存设置", normalColor = UiKit.ACCENT_BLUE) {
            val parsedT1 = (t1Input.text.toString().trim().toIntOrNull() ?: memPreset.recommendedTier1Mb).coerceAtLeast(4)
            val parsedT2 = (t2Input.text.toString().trim().toIntOrNull() ?: memPreset.recommendedTier2Mb).coerceAtLeast(parsedT1)
            val parsedT3 = if (hasUsb) {
                (t3Input.text.toString().trim().toIntOrNull() ?: initT3).coerceAtLeast(0)
            } else {
                settings.tier3UsbMb
            }
            val selectedUsb = usbOptions[selectedUsbIdx].second
            AppStore.saveSettings(
                this,
                AppSettings(
                    usbCachePath = selectedUsb,
                    tier1MemMb = parsedT1,
                    tier2MemMb = parsedT2,
                    tier3UsbMb = parsedT3
                )
            )
            Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = UiKit.dp(this@MainActivity, 10) }
        })

        container.addView(btnRow)
        dialog.show()
    }
}
