package com.local.watchreader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.LineHeightSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : Activity() {

    private lateinit var container: FrameLayout
    private lateinit var pageHolder: FrameLayout
    private lateinit var btnFontWeight: Button
    private var fontWeight = 1
    private lateinit var tvFontSize: TextView
    private lateinit var tvClock: TextView
    private var focusMode = false
    private val clockFormat = java.text.SimpleDateFormat("HH:mm", Locale.getDefault())
    private var clockRegistered = false
    private val clockReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_TIMEZONE_CHANGED) clockFormat.timeZone = java.util.TimeZone.getDefault()
            updateClock()
        }
    }
    private lateinit var tvAngleBadge: TextView
    private lateinit var pageView: PageView
    private lateinit var tvStatus: TextView
    private lateinit var filePanel: View
    private lateinit var menuPanel: View
    private lateinit var tvPath: TextView
    private lateinit var tvPct: TextView
    private lateinit var tvLine: TextView
    private lateinit var tvPara: TextView
    private lateinit var fileList: ListView
    private lateinit var prefs: SharedPreferences

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var book: TxtBook? = null
    private var chunk: TxtBook.Chunk? = null
    private var path: String? = null
    private var busy = false
    private var rotationDeg = 0
    private var fontSp = 16f
    private var lineDp = 4f
    private var paraDp = 6f
    private var pendingBrowse = false

    private val updater by lazy { UpdateManager(applicationContext) }
    private var updateBusy = false
    private var pendingApk: File? = null
    private var lastRelease: UpdateManager.Release? = null

    private val files = ArrayList<File>()
    private val allFiles = ArrayList<File>()
    private lateinit var searchRow: View
    private lateinit var etSearch: android.widget.EditText
    private lateinit var kpPad: View
    /** 키패드 입력 대상: 0 = 열기 검색, 1 = 본문 검색 */
    private var padTarget = 0
    private lateinit var textSearchBar: View
    private lateinit var etTextSearch: android.widget.EditText
    private lateinit var tvTsCount: TextView
    @Volatile private var tsGen = 0
    private var tsHits: List<Pair<Int, Int>> = emptyList()
    private var tsIndex = -1
    private var tsCapped = false
    private val tsRunnable = Runnable { runTextSearch() }
    private val cjInput = CheonjiinInput()
    private var dir: File? = null
    private var tocMode = false
    private var chapters: List<TxtBook.Chapter> = emptyList()
    private var chaptersPath: String? = null

    private val adapter = object : BaseAdapter() {
        override fun getCount() = if (tocMode) chapters.size else files.size
        override fun getItem(p: Int): Any = if (tocMode) chapters[p] else files[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
            val tv = (cv as? TextView) ?: TextView(this@MainActivity).apply {
                setTextColor(0xFFF5F5F5.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                val dp = resources.displayMetrics.density
                setPadding((12 * dp).toInt(), (13 * dp).toInt(), (12 * dp).toInt(), (13 * dp).toInt())
                minHeight = (54 * dp).toInt()
                gravity = Gravity.CENTER_VERTICAL
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            tv.text = if (tocMode) chapters[p].title else files[p].let { if (it.isDirectory) "▸ ${it.name}" else "· ${it.name}" }
            return tv
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.also {
                it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        setContentView(R.layout.activity_main)

        container = findViewById(R.id.container)
        pageHolder = findViewById(R.id.pageHolder)
        tvAngleBadge = findViewById(R.id.tvAngleBadge)
        tvAngleBadge.background = GradientDrawable().apply {
            setColor(0x99000000.toInt())
            setStroke((1 * resources.displayMetrics.density).toInt(), 0x66FFFFFF)
            cornerRadius = 14 * resources.displayMetrics.density
        }
        pageView = findViewById(R.id.pageView)
        tvStatus = findViewById(R.id.tvStatus)
        filePanel = findViewById(R.id.filePanel)
        menuPanel = findViewById(R.id.menuPanel)
        tvPath = findViewById(R.id.tvPath)
        tvPct = findViewById(R.id.tvPct)
        tvLine = findViewById(R.id.tvLine)
        tvPara = findViewById(R.id.tvPara)
        fileList = findViewById(R.id.fileList)

        prefs = getSharedPreferences("reader", MODE_PRIVATE)
        fontSp = prefs.getFloat("font", 16f)
        lineDp = prefs.getFloat("line", 4f)
        paraDp = prefs.getFloat("para", 6f)
        rotationDeg = normalizeAngle(prefs.getInt("rot", 0))

        pageView.setTextSizeSp(fontSp)
        pageView.setSpacing(lineDp, paraDp)
        fontWeight = prefs.getInt("fontWeight", 1).coerceIn(0, 2)
        pageView.setFontWeight(fontWeight)
        pageView.tapListener = { left -> if (left) prevPage() else nextPage() }
        pageView.longPressListener = { showMenu() }
        pageView.pageChangedListener = { updateStatus(); savePosition() }

        bindTapArea(findViewById(R.id.tapArea))
        findViewById<View>(R.id.zoneLeftEdge).setOnClickListener { setFocusMode(!focusMode) }
        findViewById<View>(R.id.zoneRightEdge).setOnClickListener { openTextSearch() }
        findViewById<View>(R.id.hitStatus).setOnClickListener { nextPage() }

        tvClock = findViewById(R.id.tvClock)
        updateClock()
        setFocusMode(prefs.getBoolean("focusMode", false), save = false)
        tvFontSize = findViewById(R.id.tvFontSize)
        updateFontSizeLabel()
        findViewById<Button>(R.id.btnOpen).setOnClickListener { menuPanel.visibility = View.GONE; openBrowser() }
        findViewById<Button>(R.id.btnSmaller).setOnClickListener { changeFont(-2f) }
        findViewById<Button>(R.id.btnBigger).setOnClickListener { changeFont(2f) }
        findViewById<Button>(R.id.btnRotate).setOnClickListener { rotateBy(90) }
        bindRotateButton(findViewById(R.id.btnRotateCw), 1)
        bindRotateButton(findViewById(R.id.btnRotateCcw), -1)
        bindRotateButton(findViewById(R.id.hitRotateCw), 1)
        bindRotateButton(findViewById(R.id.hitRotateCcw), -1)

        findViewById<Button>(R.id.btnJumpBack).setOnClickListener { jumpPercent(-10) }
        findViewById<Button>(R.id.btnJumpFwd).setOnClickListener { jumpPercent(10) }
        findViewById<Button>(R.id.btnLineMinus).setOnClickListener { changeSpacing(-2f, 0f) }
        findViewById<Button>(R.id.btnLinePlus).setOnClickListener { changeSpacing(2f, 0f) }
        findViewById<Button>(R.id.btnParaMinus).setOnClickListener { changeSpacing(0f, -4f) }
        findViewById<Button>(R.id.btnParaPlus).setOnClickListener { changeSpacing(0f, 4f) }
        findViewById<Button>(R.id.btnToc).setOnClickListener { showToc() }
        btnFontWeight = findViewById(R.id.btnFontWeight)
        updateFontWeightLabel()
        btnFontWeight.setOnClickListener {
            fontWeight = (fontWeight + 1) % 3
            prefs.edit().putInt("fontWeight", fontWeight).apply()
            pageView.setFontWeight(fontWeight)
            updateFontWeightLabel()
        }
        findViewById<Button>(R.id.btnAngleReset).setOnClickListener {
            rotationDeg = 0
            prefs.edit().putInt("rot", 0).apply()
            applyRotation()
            showAngleBadge()
        }
        findViewById<Button>(R.id.btnMenuClose).setOnClickListener { menuPanel.visibility = View.GONE }
        findViewById<Button>(R.id.btnUpdate).setOnClickListener {
            menuPanel.visibility = View.GONE
            checkForUpdate(manual = true)
        }
        findViewById<Button>(R.id.btnOpen).setOnLongClickListener { checkForUpdate(manual = true); true }

        findViewById<Button>(R.id.btnUp).setOnClickListener { browseUp() }
        findViewById<Button>(R.id.btnClose).setOnClickListener { closeFilePanel() }
        searchRow = findViewById(R.id.searchRow)
        etSearch = findViewById(R.id.etSearch)
        // 키보드 전체 화면(Extract UI) 모드 차단 + 작은 입력 모드 요청
        etSearch.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
        // 전체 화면 테마에서는 adjustResize 가 무시될 수 있어, 키보드 높이만큼 목록 패널 아래 여백을 직접 늘린다
        val panelBottomPad = filePanel.paddingBottom
        filePanel.setOnApplyWindowInsetsListener { v, insets ->
            val ime = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            // 창이 이미 줄어든 경우(adjustResize 동작)에는 겹치는 만큼만 보정
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val keyboardTop = v.rootView.height - ime
            val overlap = if (ime > 0) (loc[1] + v.height - keyboardTop).coerceAtLeast(0) else 0
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, panelBottomPad + overlap)
            insets
        }
        etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { if (!tocMode) applyFileFilter() }
        })
        etSearch.setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
        findViewById<Button>(R.id.btnSearchClear).setOnClickListener { resetSearch(keepPad = true) }
        setupKeypad()

        fileList.adapter = adapter
        fileList.setOnItemClickListener { _, _, pos, _ ->
            if (tocMode) {
                val ch = chapters[pos]
                closeFilePanel()
                loadChunk(ch.chunkIndex, ch.charOffset)
                return@setOnItemClickListener
            }
            val f = files[pos]
            if (f.isDirectory) showDir(f) else {
                closeFilePanel()
                prefs.edit().putString("dir", f.parent).apply()
                openFile(f.absolutePath, 0L, 0)
            }
        }

        pageHolder.addOnLayoutChangeListener { _, l, t, r, b, oL, oT, oR, oB ->
            if (r - l != oR - oL || b - t != oB - oT) pageHolder.post { applyRotation() }
        }

        updateSpacingLabels()
        val last = prefs.getString("path", null)
        if (last != null) openFile(last, prefs.getLong("start", 0L), prefs.getInt("char", 0))
        else tvStatus.text = "열기 버튼으로 TXT 선택"

        prefs.edit().remove("updCheckedAt").apply()
        container.postDelayed({ checkForUpdate(manual = false) }, 3000)
    }

    private fun updateClock() {
        tvClock.text = clockFormat.format(java.util.Date())
    }

    override fun onResume() {
        super.onResume()
        clockFormat.timeZone = java.util.TimeZone.getDefault()
        updateClock()
        if (!clockRegistered) {
            registerReceiver(clockReceiver, android.content.IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            })
            clockRegistered = true
        }
        if (pendingBrowse && hasPermission()) {
            pendingBrowse = false
            showBrowser()
        }
        val apk = pendingApk
        if (apk != null) {
            pendingApk = null
            if (canInstallPackages() && apk.exists()) installApk(apk)
            else {
                updater.fail(UpdateManager.ErrorCode.permissionDenied)
                toast(updateMessage(UpdateManager.ErrorCode.permissionDenied))
            }
        } else if (!updateBusy) {
            Thread { runCatching { updater.cleanup() } }.apply { isDaemon = true; name = "update-cleanup" }.start()
        }
    }

    private fun updateMessage(code: UpdateManager.ErrorCode, detail: String? = null): String = when (code) {
        UpdateManager.ErrorCode.networkError -> "네트워크에 연결할 수 없습니다"
        UpdateManager.ErrorCode.timeout -> "서버 응답 시간이 초과됐습니다"
        UpdateManager.ErrorCode.httpError -> "서버 오류${detail?.let { " ($it)" } ?: ""}"
        UpdateManager.ErrorCode.rateLimited -> "요청이 많아 잠시 후 다시 시도하세요${detail?.let { " ($it)" } ?: ""}"
        UpdateManager.ErrorCode.parseError -> "릴리스 정보를 읽을 수 없습니다"
        UpdateManager.ErrorCode.noUpdateAsset -> "새 버전에 설치 파일이 없습니다"
        UpdateManager.ErrorCode.checksumMismatch -> "파일 검증(SHA-256)에 실패했습니다"
        UpdateManager.ErrorCode.downloadIncomplete -> "다운로드가 완료되지 않았습니다. 다시 시도하면 이어받습니다"
        UpdateManager.ErrorCode.storageError -> "저장 공간 오류"
        UpdateManager.ErrorCode.invalidPackage -> "올바른 업데이트 파일이 아닙니다"
        UpdateManager.ErrorCode.signatureMismatch -> "서명이 달라 업데이트할 수 없습니다(기존 앱 삭제 후 설치 필요)"
        UpdateManager.ErrorCode.permissionDenied -> "설치 권한이 허용되지 않았습니다"
        UpdateManager.ErrorCode.installerUnavailable -> "설치 화면을 열 수 없습니다"
    }

    private fun checkForUpdate(manual: Boolean) {
        if (updateBusy || isFinishing) return
        val now = System.currentTimeMillis()
        if (!manual && (now - updater.lastCheckAt() < 12L * 60 * 60 * 1000 || updater.cooldownRemainingMs() > 0)) return
        updateBusy = true
        if (manual) toast("업데이트 확인 중…")
        Thread {
            runCatching { updater.cleanup() }
            val r = runCatching { updater.check() }
            main.post {
                updateBusy = false
                if (isFinishing || isDestroyed) return@post
                r.onSuccess { rel ->
                    if (rel != null) promptUpdate(rel)
                    else if (manual) toast("최신 버전입니다 (${runCatching { updater.currentVersionName() }.getOrDefault("?")})")
                }.onFailure { e ->
                    val code = (e as? UpdateManager.UpdateException)?.code ?: UpdateManager.ErrorCode.networkError
                    val detail = "[${code.name}] ${e.message ?: e.javaClass.simpleName}"
                    android.util.Log.w("WatchUpdater", "check failed $detail")
                    if (manual) {
                        Toast.makeText(this, "업데이트 확인 실패: ${updateMessage(code)}\n$detail", Toast.LENGTH_LONG).show()
                        tvStatus.text = detail
                    }
                }
            }
        }.apply { isDaemon = true; name = "update-check" }.start()
    }

    private fun promptUpdate(rel: UpdateManager.Release) {
        val current = runCatching { updater.currentVersionName() }.getOrDefault("?")
        try {
            AlertDialog.Builder(this)
                .setTitle("새 버전 ${rel.versionName}")
                .setMessage("현재 $current\n업데이트할까요?")
                .setPositiveButton("업데이트") { _, _ -> downloadAndInstall(rel) }
                .setNegativeButton("나중에") { _, _ -> updater.reset() }
                .setOnCancelListener { updater.reset() }
                .show()
        } catch (_: Exception) {
        }
    }

    private fun downloadAndInstall(rel: UpdateManager.Release) {
        if (updateBusy) return
        updateBusy = true
        lastRelease = rel
        toast("업데이트 다운로드 중…")
        Thread {
            val r = runCatching {
                updater.downloadAndVerify(rel) { pct ->
                    main.post { if (!isFinishing && pct >= 0) tvStatus.text = "업데이트 다운로드 $pct%" }
                }
            }
            main.post {
                updateBusy = false
                if (isFinishing || isDestroyed) return@post
                updateStatus()
                r.onSuccess { installApk(it) }
                    .onFailure { e ->
                        val code = (e as? UpdateManager.UpdateException)?.code ?: UpdateManager.ErrorCode.networkError
                        val detail = "[${code.name}] ${e.message ?: e.javaClass.simpleName}"
                        android.util.Log.w("WatchUpdater", "download failed $detail")
                        Toast.makeText(this, "업데이트 실패: ${updateMessage(code)}\n$detail", Toast.LENGTH_LONG).show()
                        tvStatus.text = detail
                    }
            }
        }.apply { isDaemon = true; name = "update-download" }.start()
    }

    private fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()

    private fun installApk(apk: File) {
        if (!canInstallPackages()) {
            pendingApk = apk
            toast("'알 수 없는 앱 설치'를 허용한 뒤 돌아와 주세요")
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                pendingApk = null
                updater.fail(UpdateManager.ErrorCode.permissionDenied)
                toast("설치 권한 화면을 열 수 없습니다")
            }
            return
        }
        try {
            val uri = ApkFileProvider.uriFor(this, apk)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, ApkFileProvider.APK_MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            savePosition()
            startActivity(intent)
            updater.onInstallLaunched(lastRelease)
        } catch (e: Exception) {
            updater.fail(UpdateManager.ErrorCode.installerUnavailable)
            toast(updateMessage(UpdateManager.ErrorCode.installerUnavailable))
        }
    }

    override fun onPause() {
        super.onPause()
        if (clockRegistered) {
            runCatching { unregisterReceiver(clockReceiver) }
            clockRegistered = false
        }
        savePosition()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    override fun onDestroy() {
        val b = book
        book = null
        io.execute { b?.close() }
        io.shutdown()
        super.onDestroy()
    }

    /**
     * 집중 모드: 시계·하단 진행률·하단 회전 버튼을 숨긴다.
     * INVISIBLE 로 자리를 유지해 본문 크기·줄바꿈이 바뀌지 않게 하고,
     * 회전 버튼 터치 영역은 GONE 으로 꺼서 그 자리 탭은 페이지 넘기기로 동작한다.
     */
    private fun setFocusMode(on: Boolean, save: Boolean = true) {
        focusMode = on
        val shown = if (on) View.INVISIBLE else View.VISIBLE
        tvClock.visibility = shown
        findViewById<View>(R.id.bottomBar).visibility = shown
        val hit = if (on) View.GONE else View.VISIBLE
        findViewById<View>(R.id.hitRotateCw).visibility = hit
        findViewById<View>(R.id.hitRotateCcw).visibility = hit
        if (save) prefs.edit().putBoolean("focusMode", on).apply()
    }

    /** 중앙 원(반지름 = 짧은 변의 15%) 안 탭 = 메뉴, 원 밖은 화면 중앙선 기준 위 = 앞장 / 아래 = 뒷장 */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun bindTapArea(area: View) {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (panelOpen()) return true
                // 천지인 패드가 열려 있으면 패드 밖 탭은 소비만 하고 무시(메뉴·페이지 넘김 없음)
                if (kpPad.visibility == View.VISIBLE) return true
                val cx = area.width / 2f
                val cy = area.height / 2f
                val r = minOf(area.width, area.height) * 0.15f
                val dx = e.x - cx
                val dy = e.y - cy
                when {
                    dx * dx + dy * dy <= r * r -> {
                        // 본문 검색 바가 열려 있는 동안에는 가운데 원으로 메뉴를 열지 않음
                        if (textSearchBar.visibility != View.VISIBLE) showMenu()
                    }
                    e.y < cy -> prevPage()
                    else -> nextPage()
                }
                return true
            }
        })
        area.setOnTouchListener { _, ev -> detector.onTouchEvent(ev); true }
    }

    private fun panelOpen() = filePanel.visibility == View.VISIBLE || menuPanel.visibility == View.VISIBLE

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> { if (!panelOpen()) prevPage(); return true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> { if (!panelOpen()) nextPage(); return true }
            KeyEvent.KEYCODE_BACK -> if (kpPad.visibility == View.VISIBLE) {
                showKeypad(false)
                return true
            } else if (textSearchBar.visibility == View.VISIBLE && !panelOpen()) {
                closeTextSearch()
                return true
            } else if (panelOpen()) {
                if (filePanel.visibility == View.VISIBLE) closeFilePanel()
                menuPanel.visibility = View.GONE
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun nextPage() {
        if (busy) return
        val b = book ?: return
        val c = chunk ?: return
        if (pageView.nextPage()) return
        if (c.index + 1 < b.chunkStarts.size) loadChunk(c.index + 1, 0) else toast("마지막 페이지")
    }

    private fun prevPage() {
        if (busy) return
        val c = chunk ?: return
        if (pageView.prevPage()) return
        if (c.index > 0) loadChunk(c.index - 1, -1) else toast("첫 페이지")
    }

    private fun loadChunk(index: Int, target: Int) {
        val b = book ?: return
        if (busy) return
        busy = true
        io.execute {
            val r = runCatching { b.loadChunk(index) }
            main.post {
                busy = false
                if (b !== book) return@post
                r.onSuccess { chunk = it; pageView.setContent(it.text, target) }
                    .onFailure { toast("읽기 실패") }
            }
        }
    }

    private fun currentBytePos(): Long {
        val c = chunk ?: return 0L
        val len = c.text.length.coerceAtLeast(1)
        return c.start + (c.end - c.start) * pageView.currentCharOffset() / len
    }

    private fun currentPercent(): Double {
        val b = book ?: return 0.0
        return if (b.size > 0) currentBytePos() * 100.0 / b.size else 100.0
    }

    private fun jumpPercent(delta: Int) {
        val b = book ?: return
        if (busy || b.size <= 0) return
        val target = (currentBytePos() + b.size * delta / 100).coerceIn(0L, b.size - 1)
        busy = true
        tvPct.text = "이동 중…"
        io.execute {
            val r = runCatching { b.loadChunk(b.indexForOffset(target)) }
            main.post {
                busy = false
                if (b !== book) return@post
                r.onSuccess { c ->
                    chunk = c
                    val span = (c.end - c.start).coerceAtLeast(1L)
                    val off = ((target - c.start).coerceAtLeast(0L) * c.text.length / span).toInt()
                    pageView.setContent(c.text, off.coerceIn(0, c.text.length))
                    updateMenuPct()
                }.onFailure { toast("이동 실패") }
            }
        }
    }

    private fun showMenu() {
        updateMenuPct()
        updateFontSizeLabel()
        updateSpacingLabels()
        menuPanel.visibility = View.VISIBLE
    }

    private fun updateMenuPct() {
        tvPct.text = if (book == null) "--%" else String.format(Locale.US, "%.1f%%", currentPercent())
    }

    private fun changeSpacing(dLine: Float, dPara: Float) {
        lineDp = (lineDp + dLine).coerceIn(0f, 24f)
        paraDp = (paraDp + dPara).coerceIn(0f, 40f)
        prefs.edit().putFloat("line", lineDp).putFloat("para", paraDp).apply()
        pageView.setSpacing(lineDp, paraDp)
        updateSpacingLabels()
    }

    private fun updateSpacingLabels() {
        tvLine.text = "줄간격 ${lineDp.toInt()}"
        tvPara.text = "문단 ${paraDp.toInt()}"
    }

    private fun showToc() {
        val b = book ?: return
        val p = path ?: return
        if (busy) return
        if (chaptersPath == p) { openTocList(); return }
        busy = true
        toast("목차 검색 중…")
        io.execute {
            val r = runCatching { b.scanChapters() }
            main.post {
                busy = false
                if (b !== book) return@post
                r.onSuccess {
                    chapters = it
                    chaptersPath = p
                    openTocList()
                }.onFailure { toast("목차 검색 실패") }
            }
        }
    }

    private fun openTocList() {
        menuPanel.visibility = View.GONE
        if (chapters.isEmpty()) { toast("회차/챕터를 찾지 못했습니다"); return }
        tocMode = true
        hideKeyboard()
        cjInput.clear()
        showKeypad(false)
        searchRow.visibility = View.GONE
        tvPath.text = "목차 (${chapters.size})"
        adapter.notifyDataSetChanged()
        val c = chunk
        val off = pageView.currentCharOffset()
        val cur = if (c == null) 0 else chapters.indexOfLast {
            it.chunkIndex < c.index || (it.chunkIndex == c.index && it.charOffset <= off)
        }.coerceAtLeast(0)
        fileList.setSelection(cur)
        filePanel.visibility = View.VISIBLE
    }

    private fun openFile(p: String, start: Long, charOff: Int) {
        busy = true
        tvStatus.text = "여는 중…"
        io.execute {
            val r = runCatching {
                val nb = TxtBook(File(p))
                try {
                    nb to nb.loadChunk(nb.indexForOffset(start))
                } catch (e: Exception) {
                    nb.close(); throw e
                }
            }
            main.post {
                busy = false
                r.onSuccess { (nb, c) ->
                    val old = book
                    book = nb
                    chunk = c
                    path = p
                    closeTextSearch()
                    chapters = emptyList()
                    chaptersPath = null
                    io.execute { old?.close() }
                    pageView.setContent(c.text, if (c.start == start) charOff else 0)
                    toast("${File(p).name} · ${nb.encodingName}")
                }.onFailure {
                    toast("파일을 열 수 없습니다")
                    tvStatus.text = "열기 버튼으로 TXT 선택"
                }
            }
        }
    }

    private fun savePosition() {
        val p = path ?: return
        val c = chunk ?: return
        prefs.edit()
            .putString("path", p)
            .putLong("start", c.start)
            .putInt("char", pageView.currentCharOffset())
            .apply()
    }

    private fun hasPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun openBrowser() {
        if (::textSearchBar.isInitialized) closeTextSearch()
        if (hasPermission()) { showBrowser(); return }
        if (Build.VERSION.SDK_INT >= 30) {
            pendingBrowse = true
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (e2: Exception) {
                    pendingBrowse = false
                    showBrowser()
                }
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) showBrowser()
        else toast("저장소 권한이 필요합니다")
    }

    private fun showBrowser() {
        menuPanel.visibility = View.GONE
        tocMode = false
        val saved = prefs.getString("dir", null)?.let { File(it) }
        val start = saved?.takeIf { it.isDirectory }
            ?: File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_DOWNLOADS)
        showDir(start)
        filePanel.visibility = View.VISIBLE
    }

    private fun showDir(d: File) {
        val list = d.listFiles() ?: run { toast("폴더를 읽을 수 없습니다"); return }
        tocMode = false
        dir = d
        allFiles.clear()
        list.filter { !it.name.startsWith(".") && (it.isDirectory || it.name.endsWith(".txt", true)) }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
            .forEach { allFiles.add(it) }
        tvPath.text = d.absolutePath
        searchRow.visibility = View.VISIBLE
        resetSearch(keepPad = false)
    }

    /** 검색어(대소문자 무시, 부분 일치)로 현재 폴더 목록 필터링 */
    private fun applyFileFilter() {
        val q = etSearch.text.toString()
        files.clear()
        if (q.isBlank()) files.addAll(allFiles)
        else allFiles.filterTo(files) { CheonjiinInput.matches(it.name, q) }
        adapter.notifyDataSetChanged()
        fileList.setSelection(0)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
        etSearch.clearFocus()
    }

    private fun closeFilePanel() {
        hideKeyboard()
        resetSearch(keepPad = false)
        filePanel.visibility = View.GONE
    }

    /** 검색어·천지인 입력 상태 초기화 */
    private fun resetSearch(keepPad: Boolean) {
        if (padTarget == 1) { resetTextQuery(); if (!keepPad) showKeypad(false); return }
        cjInput.clear()
        if (!keepPad) showKeypad(false)
        if (etSearch.text.isNotEmpty()) etSearch.setText("") else if (!tocMode) applyFileFilter()
    }

    private fun refreshSearchText() {
        if (padTarget == 1) {
            etTextSearch.setText(cjInput.text())
            scheduleTextSearch()
        } else {
            etSearch.setText(cjInput.text())
        }
    }

    /** 패드를 열고 닫는다. 헤더·검색칸·목록 크기는 그대로, 목록은 남은 높이에서 스크롤 */
    private fun showKeypad(show: Boolean) {
        kpPad.visibility = if (show) View.VISIBLE else View.GONE
        val dp = resources.displayMetrics.density
        val base = (18 * dp).toInt()
        filePanel.setPadding(filePanel.paddingLeft, filePanel.paddingTop, filePanel.paddingRight, base)
        if (show && padTarget == 0) {
            // 공용 패드는 화면 하단 오버레이: 파일 목록이 패드 위 공간에서 스크롤되도록 패드 높이만큼 여백
            kpPad.post {
                if (kpPad.visibility == View.VISIBLE && padTarget == 0) {
                    filePanel.setPadding(filePanel.paddingLeft, filePanel.paddingTop, filePanel.paddingRight, kpPad.height + (4 * dp).toInt())
                }
            }
        }
        filePanel.requestLayout()
        adapter.notifyDataSetChanged()
    }

    private fun openKeypadFor(target: Int) {
        if (padTarget != target) {
            cjInput.clear()
            padTarget = target
        }
        showKeypad(true)
    }

    // ---------------------------------------------------------------- 소설 내 단어 검색

    private fun openTextSearch() {
        if (book == null) { toast("먼저 파일을 여세요"); return }
        menuPanel.visibility = View.GONE
        if (textSearchBar.visibility != View.VISIBLE) {
            textSearchBar.visibility = View.VISIBLE
            padTarget = 1
            resetTextQuery()
        }
        openKeypadFor(1)
    }

    private fun closeTextSearch() {
        if (padTarget == 1) showKeypad(false)
        resetTextQuery()
        textSearchBar.visibility = View.GONE
        padTarget = 0
    }

    /** 본문 검색어·조합·결과·강조 초기화 */
    private fun resetTextQuery() {
        main.removeCallbacks(tsRunnable)
        tsGen++
        if (padTarget == 1) cjInput.clear()
        etTextSearch.setText("")
        tsHits = emptyList()
        tsIndex = -1
        tsCapped = false
        pageView.setHighlight(null)
        updateTsCount()
    }

    private fun scheduleTextSearch() {
        main.removeCallbacks(tsRunnable)
        main.postDelayed(tsRunnable, 500)
    }

    private fun runTextSearch() {
        val q = etTextSearch.text.toString().trim()
        val b = book ?: return
        val gen = ++tsGen
        if (q.isEmpty()) {
            tsHits = emptyList(); tsIndex = -1; tsCapped = false
            pageView.setHighlight(null)
            updateTsCount()
            return
        }
        tvTsCount.text = "검색 중…"
        val startChunk = chunk?.index ?: 0
        val startChar = pageView.currentCharOffset()
        val max = 3000
        io.execute {
            val r = runCatching { b.searchText(q, max) { gen != tsGen } }
            main.post {
                if (gen != tsGen || b !== book || isFinishing) return@post
                r.onSuccess { hits ->
                    tsHits = hits
                    tsCapped = hits.size >= max
                    pageView.setHighlight(q)
                    tsIndex = if (hits.isEmpty()) -1 else hits.indexOfFirst {
                        it.first > startChunk || (it.first == startChunk && it.second >= startChar)
                    }.let { if (it < 0) 0 else it }
                    updateTsCount()
                    if (tsIndex >= 0) gotoHit()
                }.onFailure {
                    tvTsCount.text = "오류"
                }
            }
        }
    }

    private fun stepHit(delta: Int) {
        if (tsHits.isEmpty()) return
        tsIndex = ((tsIndex + delta) % tsHits.size + tsHits.size) % tsHits.size
        updateTsCount()
        gotoHit()
    }

    private fun gotoHit() {
        val h = tsHits.getOrNull(tsIndex) ?: return
        val c = chunk
        if (c != null && c.index == h.first) pageView.jumpToChar(h.second)
        else loadChunk(h.first, h.second)
    }

    private fun updateTsCount() {
        tvTsCount.text = when {
            tsHits.isEmpty() -> if (etTextSearch.text.isBlank()) "-" else "0/0"
            else -> "${tsIndex + 1}/${tsHits.size}${if (tsCapped) "+" else ""}"
        }
    }

    private fun setupKeypad() {
        kpPad = findViewById(R.id.kpPad)
        etSearch.setOnClickListener { if (!tocMode) openKeypadFor(0) }
        textSearchBar = findViewById(R.id.textSearchBar)
        etTextSearch = findViewById(R.id.etTextSearch)
        tvTsCount = findViewById(R.id.tvTsCount)
        etTextSearch.setOnClickListener { openKeypadFor(1) }
        kpPad.isSoundEffectsEnabled = false
        textSearchBar.isSoundEffectsEnabled = false
        kpPad.setOnClickListener { }          // 패드 빈 공간 터치 소비
        textSearchBar.setOnClickListener { }  // 검색 바 빈 공간 터치 소비
        findViewById<View>(R.id.btnTsClose).setOnClickListener { closeTextSearch() }
        findViewById<View>(R.id.btnTsPrev).setOnClickListener { stepHit(-1) }
        findViewById<View>(R.id.btnTsNext).setOnClickListener { stepHit(1) }
        val vowels = mapOf(R.id.kpI to 'I', R.id.kpDot to 'D', R.id.kpEu to 'E')
        for ((id, stroke) in vowels) findViewById<View>(id).setOnClickListener { cjInput.pressVowel(stroke); refreshSearchText() }
        val consonants = listOf(R.id.kpG, R.id.kpN, R.id.kpD, R.id.kpB, R.id.kpS, R.id.kpJ, R.id.kpO)
        consonants.forEachIndexed { key, id ->
            findViewById<View>(id).setOnClickListener { cjInput.pressConsonant(key); refreshSearchText() }
        }
        findViewById<View>(R.id.kpSpace).setOnClickListener { cjInput.space(); refreshSearchText() }
        findViewById<View>(R.id.kpDel).setOnClickListener { cjInput.backspace(); refreshSearchText() }
        findViewById<View>(R.id.kpDel).setOnLongClickListener { resetSearch(keepPad = true); true }
        findViewById<View>(R.id.kpClear).setOnClickListener { resetSearch(keepPad = true) }
        findViewById<View>(R.id.kpClose).setOnClickListener { showKeypad(false) }
    }

    private fun browseUp() {
        if (tocMode) { closeFilePanel(); return }
        val p = dir?.parentFile
        if (p != null && p.listFiles() != null) showDir(p) else closeFilePanel()
    }

    private fun updateFontWeightLabel() {
        btnFontWeight.text = when (fontWeight) {
            0 -> "글꼴 보통"
            2 -> "글꼴 굵게"
            else -> "글꼴 중간"
        }
    }

    private fun normalizeAngle(deg: Int): Int = ((deg % 360) + 540) % 360 - 180

    private fun rotateBy(delta: Int) {
        rotationDeg = normalizeAngle(rotationDeg + delta)
        prefs.edit()
            .putInt("rot", rotationDeg)
            .putInt("rotDir", if (delta < 0) -1 else 1)
            .apply()
        applyRotation()
        showAngleBadge()
    }

    private val hideAngleBadge = Runnable { tvAngleBadge.visibility = View.GONE }

    private fun showAngleBadge() {
        tvAngleBadge.text = if (rotationDeg > 0) "+$rotationDeg°" else "$rotationDeg°"
        tvAngleBadge.visibility = View.VISIBLE
        main.removeCallbacks(hideAngleBadge)
        main.postDelayed(hideAngleBadge, 1000)
    }

    private var repeatDelta = 0
    private val repeatRotate = object : Runnable {
        override fun run() {
            if (repeatDelta == 0) return
            rotateBy(repeatDelta)
            main.postDelayed(this, 60)
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun bindRotateButton(button: View, delta: Int) {
        button.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    rotateBy(delta)
                    repeatDelta = delta
                    main.removeCallbacks(repeatRotate)
                    main.postDelayed(repeatRotate, 400)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    repeatDelta = 0
                    main.removeCallbacks(repeatRotate)
                }
            }
            true
        }
    }

    private fun applyRotation() {
        val w = pageHolder.width
        val h = pageHolder.height
        if (w == 0 || h == 0) return
        val quarter = Math.round(rotationDeg / 90.0).toInt()
        val swap = quarter % 2 != 0
        val bw = if (swap) h else w
        val bh = if (swap) w else h
        val residual = abs(rotationDeg - quarter * 90)
        val rad = Math.toRadians(residual.toDouble())
        val c = cos(rad)
        val sn = sin(rad)
        val base = pageView.basePad
        var padX = base
        var padY = base
        val k: Float
        if (residual in 1..5) {
            k = 1f - 0.008f * residual
            val det = c * c - sn * sn
            val cw = (bw * c - bh * sn) / (k * det)
            val ch = (bh * c - bw * sn) / (k * det)
            val angleMargin = (residual * resources.displayMetrics.density).toInt()
            padX = maxOf(base + angleMargin, Math.ceil((bw - cw) / 2.0).toInt() + 1)
            padY = maxOf(base, Math.ceil((bh - ch) / 2.0).toInt() + 1)
        } else if (residual > 5) {
            val cw = (bw - 2 * base).toDouble()
            val ch = (bh - 2 * base).toDouble()
            val boxW = cw * c + ch * sn
            val boxH = cw * sn + ch * c
            k = minOf(1.0, (bw - 2 * base) / boxW, (bh - 2 * base) / boxH).toFloat()
        } else {
            k = 1f
        }
        val lp = pageView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != bw || lp.height != bh) {
            lp.width = bw
            lp.height = bh
            lp.gravity = Gravity.CENTER
            pageView.layoutParams = lp
        }
        pageView.setContentPadding(padX, padY)
        pageView.pivotX = bw / 2f
        pageView.pivotY = bh / 2f
        pageView.rotation = rotationDeg.toFloat()
        pageView.scaleX = k
        pageView.scaleY = k
    }

    private fun changeFont(d: Float) {
        fontSp = (fontSp + d).coerceIn(10f, 40f)
        prefs.edit().putFloat("font", fontSp).apply()
        pageView.setTextSizeSp(fontSp)
        updateFontSizeLabel()
    }

    private fun updateFontSizeLabel() {
        tvFontSize.text = "글자 ${fontSp.toInt()}"
    }

    private fun updateStatus() {
        if (book == null || chunk == null) return
        tvStatus.text = String.format(Locale.US, "%.1f%%  %d/%d", currentPercent(), pageView.page + 1, pageView.pageCount)
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}

class TxtBook(file: File) : Closeable {

    data class Chunk(val index: Int, val start: Long, val end: Long, val text: String)
    data class Chapter(val title: String, val chunkIndex: Int, val charOffset: Int)

    private val raf = RandomAccessFile(file, "r")
    val size: Long = raf.length()
    var encodingName = "UTF-8"
        private set
    private var charset: Charset = Charsets.UTF_8
    private var dataStart = 0L
    private var utf16 = false
    private var bigEndian = false
    val chunkStarts = ArrayList<Long>()
    private val buf = ByteArray(CHUNK)

    init {
        detect()
        chunkStarts.add(dataStart)
    }

    private fun detect() {
        val h = ByteArray(3)
        val n = readAt(0, h, 3)
        fun b(i: Int) = h[i].toInt() and 0xFF
        when {
            n >= 3 && b(0) == 0xEF && b(1) == 0xBB && b(2) == 0xBF -> { dataStart = 3; encodingName = "UTF-8 BOM" }
            n >= 2 && b(0) == 0xFF && b(1) == 0xFE -> {
                charset = Charsets.UTF_16LE; dataStart = 2; utf16 = true; encodingName = "UTF-16 LE"
            }
            n >= 2 && b(0) == 0xFE && b(1) == 0xFF -> {
                charset = Charsets.UTF_16BE; dataStart = 2; utf16 = true; bigEndian = true; encodingName = "UTF-16 BE"
            }
            !isStrictUtf8() -> { charset = korean(); encodingName = "EUC-KR" }
        }
    }

    private fun isStrictUtf8(): Boolean {
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val limit = minOf(size, MAX_SCAN)
        val whole = limit == size
        val tmp = ByteArray(SCAN)
        val inBuf = ByteBuffer.allocate(SCAN + 8)
        val out = CharBuffer.allocate(SCAN + 8)
        var pos = 0L
        while (pos < limit) {
            val n = readAt(pos, tmp, minOf(SCAN.toLong(), limit - pos).toInt())
            if (n <= 0) break
            pos += n
            inBuf.put(tmp, 0, n).flip()
            out.clear()
            if (dec.decode(inBuf, out, whole && pos >= limit).isError) return false
            out.flip()
            while (out.hasRemaining()) if (out.get() == '�') return false
            inBuf.compact()
        }
        return !(whole && dec.flush(out.apply { clear() }).isError)
    }

    private fun korean(): Charset {
        for (n in arrayOf("x-windows-949", "windows-949", "MS949", "CP949", "EUC-KR")) {
            try { if (Charset.isSupported(n)) return Charset.forName(n) } catch (_: Exception) {}
        }
        return Charsets.ISO_8859_1
    }

    fun loadChunk(index: Int): Chunk {
        while (chunkStarts.size <= index) if (!appendNext()) throw IOException()
        val start = chunkStarts[index]
        val cut = boundary(start)
        val end = start + cut
        if (index == chunkStarts.size - 1 && end < size) chunkStarts.add(end)
        return Chunk(index, start, end, decode(cut))
    }

    fun indexForOffset(target: Long): Int {
        while (chunkStarts.last() < target) if (!appendNext()) break
        var i = chunkStarts.size - 1
        while (i > 0 && chunkStarts[i] > target) i--
        return i
    }

    /** 본문 전체에서 단어 검색(대소문자 무시). 결과: (청크 번호, 청크 내 문자 위치). cancelled()가 true면 중단 */
    fun searchText(query: String, max: Int, cancelled: () -> Boolean): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        if (query.isEmpty()) return out
        var i = 0
        while (out.size < max) {
            if (cancelled()) return out
            val c = try { loadChunk(i) } catch (e: IOException) { break }
            var pos = c.text.indexOf(query, 0, ignoreCase = true)
            while (pos >= 0 && out.size < max) {
                out.add(i to pos)
                pos = c.text.indexOf(query, pos + query.length, ignoreCase = true)
            }
            if (i + 1 >= chunkStarts.size) break
            i++
        }
        return out
    }

    fun scanChapters(): List<Chapter> {
        val out = ArrayList<Chapter>()
        var i = 0
        while (out.size < MAX_CHAPTERS) {
            val c = try { loadChunk(i) } catch (e: IOException) { break }
            val t = c.text
            var pos = 0
            while (pos < t.length) {
                var e = t.indexOf('\n', pos)
                if (e < 0) e = t.length
                if (e - pos in 1..80) {
                    val line = t.substring(pos, e).trim()
                    if (line.length in 1..40 && CHAPTER.containsMatchIn(line)) out.add(Chapter(line, i, pos))
                }
                pos = e + 1
            }
            if (i + 1 >= chunkStarts.size) break
            i++
        }
        return out
    }

    private fun appendNext(): Boolean {
        val s = chunkStarts.last()
        val c = boundary(s)
        if (c <= 0 || s + c >= size) return false
        chunkStarts.add(s + c)
        return true
    }

    private fun boundary(start: Long): Int {
        val want = minOf(CHUNK.toLong(), size - start).toInt()
        if (want <= 0) return 0
        val n = readAt(start, buf, want)
        if (n <= 0 || start + n >= size) return n
        return cut(n)
    }

    private fun cut(n: Int): Int {
        if (utf16) {
            val even = n and 1.inv()
            var i = even - 2
            while (i >= n / 2) {
                if (unit(i) == 0x0A) return i + 2
                i -= 2
            }
            return if (unit(even - 2) in 0xD800..0xDBFF) even - 2 else even
        }
        var i = n - 1
        while (i >= n / 2) {
            if (buf[i] == 0x0A.toByte()) return i + 1
            i--
        }
        if (charset == Charsets.UTF_8) {
            i = n - 1
            while (i > 0 && (buf[i].toInt() and 0xC0) == 0x80) i--
            val lead = buf[i].toInt() and 0xFF
            val len = when { lead >= 0xF0 -> 4; lead >= 0xE0 -> 3; lead >= 0xC0 -> 2; else -> 1 }
            return if (i + len <= n || i == 0) n else i
        }
        i = 0
        while (i < n) {
            val step = if ((buf[i].toInt() and 0xFF) < 0x80) 1 else 2
            if (i + step > n) break
            i += step
        }
        return if (i == 0) n else i
    }

    private fun unit(i: Int): Int {
        val a = buf[i].toInt() and 0xFF
        val b = buf[i + 1].toInt() and 0xFF
        return if (bigEndian) (a shl 8) or b else (b shl 8) or a
    }

    private fun decode(len: Int): String {
        if (len <= 0) return ""
        return charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(buf, 0, len)).toString()
            .replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    ").replace("﻿", "")
    }

    private fun readAt(pos: Long, dst: ByteArray, len: Int): Int {
        raf.seek(pos)
        var total = 0
        while (total < len) {
            val r = raf.read(dst, total, len - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    override fun close() {
        try { raf.close() } catch (_: Exception) {}
    }

    companion object {
        const val CHUNK = 32 * 1024
        private const val SCAN = 16 * 1024
        private const val MAX_SCAN = 4L * 1024 * 1024
        private const val MAX_CHAPTERS = 3000
        private val CHAPTER = Regex(
            """^[\[(<【〈《「\s]*(제\s*\d+\s*[화장편부권회절]|\d+\s*[화장회](?![가-힣])|(chapter|chap\.|ch\.|episode|ep\.?)\s*\d+|프롤로그|에필로그|외전|prologue|epilogue)""",
            RegexOption.IGNORE_CASE
        )
    }
}

class PageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = 0xFFF5F5F5.toInt()
        letterSpacing = 0.02f
    }
    private var weightLevel = 1

    private fun applyWeight() {
        when (weightLevel) {
            0 -> {
                paint.typeface = Typeface.SANS_SERIF
                paint.style = Paint.Style.FILL
                paint.strokeWidth = 0f
            }
            2 -> {
                paint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                paint.style = Paint.Style.FILL
                paint.strokeWidth = 0f
            }
            else -> {
                paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                paint.style = Paint.Style.FILL_AND_STROKE
                paint.strokeWidth = paint.textSize * 0.03f
            }
        }
    }

    fun setFontWeight(level: Int) {
        if (layout != null) pendingChar = currentCharOffset()
        weightLevel = level.coerceIn(0, 2)
        applyWeight()
        relayout()
    }
    private val density = resources.displayMetrics.density
    val basePad = (6 * density).toInt()
    private var padX = basePad
    private var padY = basePad
    private var text = ""
    private var layout: StaticLayout? = null
    private val pageLines = ArrayList<Int>()
    private var pendingChar = 0
    private var lineExtraPx = 4 * density
    private var paraExtraPx = (6 * density).toInt()

    var page = 0
        private set
    val pageCount get() = pageLines.size.coerceAtLeast(1)
    var tapListener: ((Boolean) -> Unit)? = null
    var longPressListener: (() -> Unit)? = null
    var pageChangedListener: (() -> Unit)? = null

    private val paraSpan = LineHeightSpan { t, _, end, _, _, fm ->
        if (paraExtraPx > 0 && end > 0 && t[end - 1] == '\n') {
            fm.descent += paraExtraPx
            fm.bottom += paraExtraPx
        }
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            tapListener?.invoke(e.x < width / 2f)
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            longPressListener?.invoke()
        }
    })

    init {
        setBackgroundColor(Color.BLACK)
    }

    fun setTextSizeSp(sp: Float) {
        if (layout != null) pendingChar = currentCharOffset()
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
        applyWeight()
        relayout()
    }

    fun setSpacing(lineDp: Float, paraDp: Float) {
        if (layout != null) pendingChar = currentCharOffset()
        lineExtraPx = lineDp * density
        paraExtraPx = (paraDp * density).toInt()
        relayout()
    }

    fun setContentPadding(px: Int, py: Int) {
        val nx = maxOf(basePad, px)
        val ny = maxOf(basePad, py)
        if (nx == padX && ny == padY) return
        if (layout != null) pendingChar = currentCharOffset()
        padX = nx
        padY = ny
        relayout()
    }

    private var highlight: String? = null

    /** 검색어 강조(null 이면 해제) */
    fun setHighlight(q: String?) {
        if (q == highlight) return
        if (layout != null) pendingChar = currentCharOffset()
        highlight = q
        relayout()
    }

    /** 같은 청크 안에서 문자 위치가 있는 페이지로 이동 */
    fun jumpToChar(off: Int) {
        val l = layout ?: return
        if (text.isEmpty()) return
        val line = l.getLineForOffset(off.coerceIn(0, text.length))
        val np = pageLines.indexOfLast { it <= line }.coerceAtLeast(0)
        if (np != page) {
            page = np
            invalidate()
            pageChangedListener?.invoke()
        }
    }

    fun setContent(t: String, target: Int) {
        text = t
        layout = null
        pendingChar = target
        relayout()
    }

    fun currentCharOffset(): Int {
        val l = layout ?: return pendingChar.coerceAtLeast(0)
        return if (pageLines.isEmpty()) 0 else l.getLineStart(pageLines[page])
    }

    fun nextPage(): Boolean {
        if (layout == null || page >= pageLines.size - 1) return false
        page++
        invalidate()
        pageChangedListener?.invoke()
        return true
    }

    fun prevPage(): Boolean {
        if (layout == null || page <= 0) return false
        page--
        invalidate()
        pageChangedListener?.invoke()
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (layout != null) pendingChar = currentCharOffset()
        relayout()
    }

    private fun relayout() {
        val w = width - padX * 2
        val h = height - padY * 2
        if (w <= 0 || h <= 0) return
        val sp = SpannableString(text)
        if (text.isNotEmpty()) sp.setSpan(paraSpan, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        val hl = highlight
        if (!hl.isNullOrEmpty()) {
            var pos = text.indexOf(hl, 0, ignoreCase = true)
            while (pos >= 0) {
                sp.setSpan(android.text.style.BackgroundColorSpan(0x996B5A00.toInt()), pos, pos + hl.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                pos = text.indexOf(hl, pos + hl.length, ignoreCase = true)
            }
        }
        val l = StaticLayout.Builder.obtain(sp, 0, sp.length, paint, w)
            .setLineSpacing(lineExtraPx, 1.06f)
            .setIncludePad(false)
            .build()
        layout = l
        pageLines.clear()
        pageLines.add(0)
        var startLine = 0
        for (i in 1 until l.lineCount) {
            if (l.getLineBottom(i) - l.getLineTop(startLine) > h) {
                startLine = i
                pageLines.add(i)
            }
        }
        page = if (pendingChar < 0) pageLines.size - 1 else {
            val line = l.getLineForOffset(pendingChar.coerceIn(0, text.length))
            pageLines.indexOfLast { it <= line }.coerceAtLeast(0)
        }
        pendingChar = 0
        invalidate()
        pageChangedListener?.invoke()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val l = layout ?: return
        if (text.isEmpty()) return
        val first = pageLines[page]
        val endLine = if (page + 1 < pageLines.size) pageLines[page + 1] else l.lineCount
        val top = l.getLineTop(first)
        canvas.save()
        canvas.translate(padX.toFloat(), (padY - top).toFloat())
        canvas.clipRect(0, top, width - padX * 2, l.getLineTop(endLine))
        l.draw(canvas)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        gestures.onTouchEvent(event) || super.onTouchEvent(event)
}
