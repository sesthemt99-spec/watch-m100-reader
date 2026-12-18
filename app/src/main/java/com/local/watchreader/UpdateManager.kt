package com.local.watchreader

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * GitHub Releases 기반 업데이트 확인/다운로드/검증.
 * 모든 메서드는 백그라운드 스레드에서 호출해야 한다(네트워크/파일 I/O).
 */
class UpdateManager(private val context: Context) {

    data class Release(
        val versionCode: Long,
        val versionName: String,
        val tag: String,
        val url: String,
        val size: Long,
        val fileName: String
    )

    companion object {
        private const val API =
            "https://api.github.com/repos/sesthemt99-spec/watch-m100-reader/releases?per_page=20"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_JSON_BYTES = 2 * 1024 * 1024
        private const val UPDATE_DIR = "updates"
        private const val APK_NAME = "update.apk"
        private val VC_SUFFIX = Regex("""-vc(\d+)\.apk$""", RegexOption.IGNORE_CASE)
        private val LEGACY_NAME = Regex("""^watch-m100-reader-1\.0\.(\d+)\.apk$""", RegexOption.IGNORE_CASE)
    }

    private val pm: PackageManager = context.packageManager

    @Suppress("DEPRECATION")
    private fun codeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    fun currentVersionCode(): Long = codeOf(pm.getPackageInfo(context.packageName, 0))

    fun currentVersionName(): String = pm.getPackageInfo(context.packageName, 0).versionName ?: "?"

    /** 새 버전이 있으면 반환, 없으면 null. 네트워크 오류는 IOException 등으로 던진다. */
    fun findUpdate(): Release? {
        val newest = fetchNewest() ?: return null
        return newest.takeIf { it.versionCode > currentVersionCode() && it.url.startsWith("https://") }
    }

    private fun fetchNewest(): Release? {
        val releases = JSONArray(httpGetString(API))
        var best: Release? = null
        for (i in 0 until releases.length()) {
            val rel = releases.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft")) continue
            val tag = rel.optString("tag_name")
            val assets = rel.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                val name = a.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val code = (VC_SUFFIX.find(name) ?: LEGACY_NAME.find(name))
                    ?.groupValues?.get(1)?.toLongOrNull() ?: continue
                val candidate = Release(
                    versionCode = code,
                    versionName = versionNameOf(name, tag),
                    tag = tag,
                    url = a.optString("browser_download_url"),
                    size = a.optLong("size", -1L),
                    fileName = name
                )
                if (best == null || candidate.versionCode > best.versionCode) best = candidate
            }
        }
        return best
    }

    private fun versionNameOf(fileName: String, tag: String): String {
        val core = fileName.removePrefix("watch-m100-reader-")
            .replace(VC_SUFFIX, "")
            .removeSuffix(".apk")
            .removePrefix("v")
        return core.ifBlank { tag.removePrefix("v") }
    }

    private fun open(url: String, accept: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", "WatchM100Reader/${currentVersionName()}")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }

    private fun httpGetString(url: String): String {
        val conn = open(url, "application/vnd.github+json")
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_JSON_BYTES) throw IOException("응답이 너무 큽니다")
                }
            }
            return out.toString("UTF-8")
        } finally {
            conn.disconnect()
        }
    }

    /** APK를 캐시(updates/)에 내려받는다. progress는 0~100(크기를 모르면 -1). */
    fun download(rel: Release, progress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, UPDATE_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val part = File(dir, "$APK_NAME.part")
        val target = File(dir, APK_NAME)
        val conn = open(rel.url, "application/octet-stream")
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: rel.size
            var done = 0L
            var lastPct = -2
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != lastPct) { lastPct = pct; progress(pct) }
                    }
                }
            }
            if (rel.size > 0 && part.length() != rel.size) {
                part.delete()
                throw IOException("다운로드 크기 불일치")
            }
            if (!part.renameTo(target)) throw IOException("파일 저장 실패")
            return target
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    /** 내려받은 APK 검증. 문제가 없으면 null, 있으면 사용자에게 보여줄 메시지. */
    fun verify(apk: File): String? {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val info = pm.getPackageArchiveInfo(apk.path, flags) ?: return "APK를 읽을 수 없습니다"
        if (info.packageName != context.packageName) return "다른 앱의 APK입니다"
        if (codeOf(info) <= currentVersionCode()) return "새 버전이 아닙니다"
        val mine = signerHashes(pm.getPackageInfo(context.packageName, flags))
        val theirs = signerHashes(info)
        if (mine.isNotEmpty() && theirs.isNotEmpty() && mine != theirs) {
            return "서명이 달라 업데이트할 수 없습니다(기존 앱 삭제 후 설치 필요)"
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun signerHashes(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.orEmpty().map { s -> md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }
}
