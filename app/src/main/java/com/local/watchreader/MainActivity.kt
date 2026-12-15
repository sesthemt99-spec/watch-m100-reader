package com.local.watchreader

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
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

class MainActivity : Activity() {

    private lateinit var container: FrameLayout
    private lateinit var rotRoot: FrameLayout
    private lateinit var pageView: PageView
    private lateinit var tvStatus: TextView
    private lateinit var filePanel: View
    private lateinit var tvPath: TextView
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
    private var pendingBrowse = false

    private val files = ArrayList<File>()
    private var dir: File? = null

    private val adapter = object : BaseAdapter() {
        override fun getCount() = files.size
        override fun getItem(p: Int): Any = files[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
            val tv = (cv as? TextView) ?: TextView(this@MainActivity).apply {
                setTextColor(0xFFE0E0E0.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                val d = (8 * resources.displayMetrics.density).toInt()
                setPadding(d, d, d, d)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val f = files[p]
            tv.text = if (f.isDirectory) "▸ ${f.name}" else "· ${f.name}"
            return tv
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        container = findViewById(R.id.container)
        rotRoot = findViewById(R.id.rotRoot)
        pageView = findViewById(R.id.pageView)
        tvStatus = findViewById(R.id.tvStatus)
        filePanel = findViewById(R.id.filePanel)
        tvPath = findViewById(R.id.tvPath)
        fileList = findViewById(R.id.fileList)

        prefs = getSharedPreferences("reader", MODE_PRIVATE)
        fontSp = prefs.getFloat("font", 16f)
        rotationDeg = prefs.getInt("rot", 0)

        pageView.setTextSizeSp(fontSp)
        pageView.tapListener = { left -> if (left) prevPage() else nextPage() }
        pageView.pageChangedListener = { updateStatus(); savePosition() }

        findViewById<Button>(R.id.btnOpen).setOnClickListener { openBrowser() }
        findViewById<Button>(R.id.btnSmaller).setOnClickListener { changeFont(-2f) }
        findViewById<Button>(R.id.btnBigger).setOnClickListener { changeFont(2f) }
        findViewById<Button>(R.id.btnRotate).setOnClickListener {
            rotationDeg = (rotationDeg + 90) % 360
            prefs.edit().putInt("rot", rotationDeg).apply()
            applyRotation()
        }
        findViewById<Button>(R.id.btnUp).setOnClickListener { browseUp() }
        findViewById<Button>(R.id.btnClose).setOnClickListener { filePanel.visibility = View.GONE }

        fileList.adapter = adapter
        fileList.setOnItemClickListener { _, _, pos, _ ->
            val f = files[pos]
            if (f.isDirectory) showDir(f) else {
                filePanel.visibility = View.GONE
                prefs.edit().putString("dir", f.parent).apply()
                openFile(f.absolutePath, 0L, 0)
            }
        }

        container.addOnLayoutChangeListener { _, l, t, r, b, oL, oT, oR, oB ->
            if (r - l != oR - oL || b - t != oB - oT) container.post { applyRotation() }
        }

        val last = prefs.getString("path", null)
        if (last != null) openFile(last, prefs.getLong("start", 0L), prefs.getInt("char", 0))
        else tvStatus.text = "열기 버튼으로 TXT 선택"
    }

    override fun onResume() {
        super.onResume()
        if (pendingBrowse && hasPermission()) {
            pendingBrowse = false
            showBrowser()
        }
    }

    override fun onPause() {
        super.onPause()
        savePosition()
    }

    override fun onDestroy() {
        val b = book
        book = null
        io.execute { b?.close() }
        io.shutdown()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> { if (filePanel.visibility != View.VISIBLE) prevPage(); return true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> { if (filePanel.visibility != View.VISIBLE) nextPage(); return true }
            KeyEvent.KEYCODE_BACK -> if (filePanel.visibility == View.VISIBLE) {
                filePanel.visibility = View.GONE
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
        val saved = prefs.getString("dir", null)?.let { File(it) }
        val start = saved?.takeIf { it.isDirectory }
            ?: File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_DOWNLOADS)
        showDir(start)
        filePanel.visibility = View.VISIBLE
    }

    private fun showDir(d: File) {
        val list = d.listFiles() ?: run { toast("폴더를 읽을 수 없습니다"); return }
        dir = d
        files.clear()
        list.filter { !it.name.startsWith(".") && (it.isDirectory || it.name.endsWith(".txt", true)) }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
            .forEach { files.add(it) }
        tvPath.text = d.absolutePath
        adapter.notifyDataSetChanged()
        fileList.setSelection(0)
    }

    private fun browseUp() {
        val p = dir?.parentFile
        if (p != null && p.listFiles() != null) showDir(p) else filePanel.visibility = View.GONE
    }

    private fun applyRotation() {
        val w = container.width
        val h = container.height
        if (w == 0 || h == 0) return
        val swap = rotationDeg % 180 != 0
        val lw = if (swap) h else w
        val lh = if (swap) w else h
        val lp = rotRoot.layoutParams
        if (lp.width != lw || lp.height != lh) {
            lp.width = lw
            lp.height = lh
            rotRoot.layoutParams = lp
        }
        rotRoot.pivotX = lw / 2f
        rotRoot.pivotY = lh / 2f
        rotRoot.translationX = (w - lw) / 2f
        rotRoot.translationY = (h - lh) / 2f
        rotRoot.rotation = rotationDeg.toFloat()
    }

    private fun changeFont(d: Float) {
        fontSp = (fontSp + d).coerceIn(10f, 40f)
        prefs.edit().putFloat("font", fontSp).apply()
        pageView.setTextSizeSp(fontSp)
    }

    private fun updateStatus() {
        val b = book ?: return
        val c = chunk ?: return
        val len = c.text.length.coerceAtLeast(1)
        val pos = c.start + (c.end - c.start) * pageView.currentCharOffset() / len
        val pct = if (b.size > 0) pos * 100.0 / b.size else 100.0
        tvStatus.text = String.format(Locale.US, "%.1f%%  %d/%d", pct, pageView.page + 1, pageView.pageCount)
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}

class TxtBook(file: File) : Closeable {

    data class Chunk(val index: Int, val start: Long, val end: Long, val text: String)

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
    }
}

class PageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0E0E0.toInt() }
    private val pad = (6 * resources.displayMetrics.density).toInt()
    private var text = ""
    private var layout: StaticLayout? = null
    private val pageLines = ArrayList<Int>()
    private var pendingChar = 0

    var page = 0
        private set
    val pageCount get() = pageLines.size.coerceAtLeast(1)
    var tapListener: ((Boolean) -> Unit)? = null
    var pageChangedListener: (() -> Unit)? = null

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            tapListener?.invoke(e.x < width / 2f)
            return true
        }
    })

    init {
        setBackgroundColor(Color.BLACK)
    }

    fun setTextSizeSp(sp: Float) {
        if (layout != null) pendingChar = currentCharOffset()
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
        relayout()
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
        val w = width - pad * 2
        val h = height - pad * 2
        if (w <= 0 || h <= 0) return
        val l = StaticLayout.Builder.obtain(text, 0, text.length, paint, w)
            .setLineSpacing(0f, 1.15f)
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
        canvas.translate(pad.toFloat(), (pad - top).toFloat())
        canvas.clipRect(0, top, width - pad * 2, l.getLineTop(endLine))
        l.draw(canvas)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        gestures.onTouchEvent(event) || super.onTouchEvent(event)
}
