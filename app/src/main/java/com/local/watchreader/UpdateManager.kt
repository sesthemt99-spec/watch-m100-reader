package com.local.watchreader

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * GitHub Releases 기반 자가 업데이트 (릴리즈·자가 업데이트 규약 정렬판).
 *
 * - 채널: 정식 릴리스만(`/releases/latest`). `vX.Y.Z-rc.N`, `-beta.N`, `-rcN` 프리릴리스는 받지 않음.
 * - 에셋 쌍: `<app-slug>-<tag>.apk` + `<app-slug>-<tag>.apk.sha256` (확인값 누락·불일치 → 파일 삭제 + checksumMismatch)
 * - 상태머신 8단계 / 에러코드 13종, ETag(304) 캐시, 403/429 쿨다운, `.part` 이어받기, 전역 정리(24h/6h)
 * - 저장 네임스페이스: `watch_m100_reader_updater:`
 *
 * 네트워크/파일 작업 메서드는 모두 백그라운드 스레드에서 호출해야 한다.
 */
class UpdateManager(private val context: Context) {

    @Suppress("EnumEntryName")
    enum class State { idle, checking, upToDate, available, downloading, verifying, readyToInstall, failed }

    @Suppress("EnumEntryName")
    enum class ErrorCode {
        networkError,
        timeout,
        httpError,
        rateLimited,
        parseError,
        noUpdateAsset,
        checksumMismatch,
        downloadIncomplete,
        storageError,
        invalidPackage,
        signatureMismatch,
        permissionDenied,
        installerUnavailable
    }

    class UpdateException(val code: ErrorCode, message: String) : Exception(message)

    data class Release(
        val tag: String,
        val versionName: String,
        val apkName: String,
        val apkUrl: String,
        val apkSize: Long,
        val shaName: String,
        val shaUrl: String?,
        /** 에셋 이름의 -vc<코드> (없으면 null) */
        val versionCode: Long? = null,
        /** GitHub 에셋 digest 의 sha256 hex (없으면 null) */
        val digestSha: String? = null,
        /** 에셋 식별값(digest 또는 updated_at+size). 같은 버전이어도 바뀌면 업데이트 대상 */
        val assetId: String? = null,
        /** 같은 versionCode 재설치 허용(자산 교체로 인한 업데이트) */
        val sameCodeReinstall: Boolean = false
    )

    companion object {
        const val APP_SLUG = "watch-m100-reader"
        private const val API_LATEST =
            "https://api.github.com/repos/sesthemt99-spec/watch-m100-reader/releases/latest"
        private const val NS = "watch_m100_reader_updater:"
        private const val PREFS = "watch_m100_reader_updater"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_JSON_BYTES = 2 * 1024 * 1024
        private const val UPDATE_DIR = "updates"
        private const val DEFAULT_COOLDOWN_MS = 15L * 60 * 1000
        private const val MAX_COOLDOWN_MS = 6L * 60 * 60 * 1000
        private const val PART_MAX_AGE_MS = 24L * 60 * 60 * 1000
        private const val APK_MAX_AGE_MS = 6L * 60 * 60 * 1000
        private val VC_SUFFIX = Regex("""-vc(\d+)\.apk$""", RegexOption.IGNORE_CASE)
        private val SHA_HEX = Regex("""\b([0-9a-fA-F]{64})\b""")
        private val SEMVER = Regex("""v?(\d+)\.(\d+)\.(\d+)(?:-(rc|beta)\.?(\d+))?""", RegexOption.IGNORE_CASE)

        private val TRANSITIONS: Map<State, Set<State>> = mapOf(
            State.idle to setOf(State.checking),
            State.checking to setOf(State.upToDate, State.available, State.failed),
            State.upToDate to setOf(State.idle, State.checking),
            State.available to setOf(State.downloading, State.idle, State.checking),
            State.downloading to setOf(State.verifying, State.failed),
            State.verifying to setOf(State.readyToInstall, State.failed),
            State.readyToInstall to setOf(State.idle, State.failed, State.checking),
            State.failed to setOf(State.idle, State.checking, State.downloading)
        )
    }

    private val pm: PackageManager = context.packageManager
    private val store: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(k: String) = NS + k

    @Volatile
    var state: State = State.idle
        private set

    @Volatile
    var lastError: ErrorCode? = null
        private set

    /** 상태 변경 알림 (호출 스레드에서 실행됨) */
    var listener: ((State, ErrorCode?) -> Unit)? = null

    @Synchronized
    private fun transition(to: State, error: ErrorCode? = null): Boolean {
        if (to == state) return true
        if (to != State.failed && to != State.idle && TRANSITIONS[state]?.contains(to) != true) return false
        state = to
        lastError = if (to == State.failed) error else null
        listener?.invoke(to, lastError)
        return true
    }

    fun reset() {
        transition(State.idle)
    }

    /** 실패 상태로 전이시키고 같은 코드의 예외를 돌려준다(throw 용). */
    fun fail(code: ErrorCode, message: String = code.name): UpdateException {
        android.util.Log.w("WatchUpdater", "failed: $code - $message")
        transition(State.failed, code)
        return UpdateException(code, message)
    }

    // ---------------------------------------------------------------- 버전

    @Suppress("DEPRECATION")
    private fun codeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    fun currentVersionCode(): Long = codeOf(pm.getPackageInfo(context.packageName, 0))

    fun currentVersionName(): String = pm.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"

    /** a > b 이면 양수. 같은 core 에서는 정식 > rc > beta. 해석 불가면 null. */
    private fun compareVersions(a: String, b: String): Int? {
        val ma = SEMVER.find(a.trim()) ?: return null
        val mb = SEMVER.find(b.trim()) ?: return null
        for (i in 1..3) {
            val d = ma.groupValues[i].toInt().compareTo(mb.groupValues[i].toInt())
            if (d != 0) return d
        }
        fun rank(m: MatchResult): Pair<Int, Int> = when (m.groupValues[4].lowercase(Locale.ROOT)) {
            "" -> 2 to 0
            "rc" -> 1 to (m.groupValues[5].toIntOrNull() ?: 0)
            else -> 0 to (m.groupValues[5].toIntOrNull() ?: 0)
        }
        val ra = rank(ma)
        val rb = rank(mb)
        return if (ra.first != rb.first) ra.first.compareTo(rb.first) else ra.second.compareTo(rb.second)
    }

    // ---------------------------------------------------------------- 쿨다운

    fun cooldownRemainingMs(): Long =
        (store.getLong(key("cooldownUntil"), 0L) - System.currentTimeMillis()).coerceAtLeast(0L)

    private fun startCooldown(conn: HttpURLConnection) {
        val now = System.currentTimeMillis()
        val retryAfter = conn.getHeaderField("Retry-After")?.trim()
        var wait: Long? = retryAfter?.toLongOrNull()?.let { it * 1000 }
        if (wait == null && retryAfter != null) {
            wait = try {
                SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(retryAfter)?.time?.minus(now)
            } catch (_: Exception) {
                null
            }
        }
        if (wait == null) {
            wait = conn.getHeaderField("X-RateLimit-Reset")?.trim()?.toLongOrNull()?.let { it * 1000 - now }
        }
        val ms = (wait?.takeIf { it > 0 } ?: DEFAULT_COOLDOWN_MS).coerceAtMost(MAX_COOLDOWN_MS)
        store.edit().putLong(key("cooldownUntil"), now + ms).apply()
    }

    // ---------------------------------------------------------------- 확인

    fun lastCheckAt(): Long = store.getLong(key("lastCheckAt"), 0L)

    /** 새 정식 릴리스가 있으면 반환(상태 available), 없으면 null(상태 upToDate). 실패 시 UpdateException. */
    fun check(): Release? {
        if (!transition(State.checking)) {
            reset()
            transition(State.checking)
        }
        try {
            val remain = cooldownRemainingMs()
            if (remain > 0) throw UpdateException(ErrorCode.rateLimited, "${(remain + 59_999) / 60_000}분 후 다시 시도")
            val json = try {
                JSONObject(fetchLatestJson())
            } catch (e: JSONException) {
                throw UpdateException(ErrorCode.parseError, "JSON 해석 실패: ${e.message}")
            }
            store.edit().putLong(key("lastCheckAt"), System.currentTimeMillis()).apply()
            if (json.optBoolean("draft") || json.optBoolean("prerelease")) {
                transition(State.upToDate); return null
            }
            val tag = json.optString("tag_name")
            if (tag.isBlank()) throw UpdateException(ErrorCode.parseError, "tag_name 없음")

            // 에셋 수집: .apk 후보와 .apk.sha256
            data class Asset(val name: String, val url: String, val size: Long, val digest: String?, val updatedAt: String)
            val apks = ArrayList<Asset>()
            val shas = HashMap<String, String>()
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    val url = a.optString("browser_download_url")
                    when {
                        name.endsWith(".apk.sha256", true) -> shas[name.removeSuffix(".sha256")] = url
                        name.endsWith(".apk", true) && url.startsWith("https://") -> apks.add(
                            Asset(
                                name, url, a.optLong("size", -1L),
                                a.optString("digest").takeIf { it.startsWith("sha256:") }
                                    ?.removePrefix("sha256:")?.lowercase(Locale.ROOT),
                                a.optString("updated_at")
                            )
                        )
                    }
                }
            }
            // 우선순위: -vc<코드>가 가장 큰 APK → 규약 이름(<slug>-<tag>.apk) → 첫 APK
            val pick = apks.maxByOrNull { VC_SUFFIX.find(it.name)?.groupValues?.get(1)?.toLongOrNull() ?: -1L }
                ?.takeIf { VC_SUFFIX.containsMatchIn(it.name) }
                ?: apks.firstOrNull { it.name == "$APP_SLUG-$tag.apk" }
                ?: apks.firstOrNull()
                ?: throw UpdateException(ErrorCode.noUpdateAsset, "APK 없음")

            val remoteCode = VC_SUFFIX.find(pick.name)?.groupValues?.get(1)?.toLongOrNull()
            val remoteName = pick.name.removePrefix("$APP_SLUG-").replace(VC_SUFFIX, "")
                .removeSuffix(".apk").removePrefix("v").takeIf { SEMVER.containsMatchIn(it) } ?: tag.removePrefix("v")
            val assetId = pick.digest ?: "${pick.updatedAt}#${pick.size}"
            val curCode = currentVersionCode()
            val stored = store.getString(key("installedAssetId"), null)

            val sameVersion: Boolean
            val newer: Boolean = when {
                remoteCode != null && remoteCode > curCode -> { sameVersion = false; true }
                remoteCode != null && remoteCode < curCode -> { sameVersion = false; false }
                remoteCode != null -> { sameVersion = true; false }
                else -> {
                    val cmp = compareVersions(remoteName, currentVersionName())
                        ?: throw UpdateException(ErrorCode.parseError, "버전 해석 실패: tag_name=$tag, apk=${pick.name}")
                    sameVersion = cmp == 0
                    cmp > 0
                }
            }
            var reinstall = false
            if (!newer && sameVersion) {
                if (stored == null) {
                    // 기준선 기록: 지금 설치본이 이 자산이라고 본다
                    store.edit().putString(key("installedAssetId"), assetId).apply()
                } else if (stored != assetId) {
                    reinstall = true
                }
            }
            if (!newer && !reinstall) {
                transition(State.upToDate); return null
            }
            val rel = Release(
                tag = tag,
                versionName = remoteName,
                apkName = pick.name,
                apkUrl = pick.url,
                apkSize = pick.size,
                shaName = pick.name + ".sha256",
                shaUrl = shas[pick.name],
                versionCode = remoteCode,
                digestSha = pick.digest,
                assetId = assetId,
                sameCodeReinstall = reinstall
            )
            transition(State.available)
            return rel
        } catch (e: UpdateException) {
            throw fail(e.code, e.message ?: e.code.name)
        } catch (e: Exception) {
            val code = mapException(e)
            throw fail(code, "${e.javaClass.simpleName}: ${e.message ?: "-"}")
        }
    }

    private fun mapException(e: Exception): ErrorCode = when (e) {
        is UpdateException -> e.code
        is SocketTimeoutException -> ErrorCode.timeout
        is InterruptedIOException -> ErrorCode.timeout
        is IOException -> ErrorCode.networkError
        is JSONException -> ErrorCode.parseError
        else -> ErrorCode.networkError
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

    private fun fetchLatestJson(): String {
        val cachedBody = store.getString(key("latestBody"), null)
        val cachedEtag = store.getString(key("latestEtag"), null)
        val conn = open(API_LATEST, "application/vnd.github+json")
        try {
            if (cachedBody != null && cachedEtag != null) conn.setRequestProperty("If-None-Match", cachedEtag)
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val body = readSmall(conn)
                    store.edit()
                        .putString(key("latestBody"), body)
                        .putString(key("latestEtag"), conn.getHeaderField("ETag"))
                        .apply()
                    return body
                }
                HttpURLConnection.HTTP_NOT_MODIFIED -> return cachedBody
                    ?: throw UpdateException(ErrorCode.httpError, "304 without cache")
                HttpURLConnection.HTTP_NOT_FOUND -> throw UpdateException(ErrorCode.noUpdateAsset, "정식 릴리스 없음")
                403, 429 -> {
                    startCooldown(conn)
                    throw UpdateException(ErrorCode.rateLimited, "HTTP $code")
                }
                else -> throw UpdateException(ErrorCode.httpError, "HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun readSmall(conn: HttpURLConnection): String {
        val out = ByteArrayOutputStream()
        conn.inputStream.use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_JSON_BYTES) throw UpdateException(ErrorCode.parseError, "응답이 너무 큼")
            }
        }
        return out.toString("UTF-8")
    }

    // ---------------------------------------------------------------- 다운로드 + 검증

    private fun updatesDir(): File = File(context.cacheDir, UPDATE_DIR).apply { mkdirs() }

    /** 다운로드(이어받기 포함) → SHA-256 강제 검증 → 패키지 검증. 성공 시 readyToInstall. */
    fun downloadAndVerify(rel: Release, progress: (Int) -> Unit): File {
        if (!transition(State.downloading)) throw fail(ErrorCode.downloadIncomplete, "잘못된 상태: $state")
        val dir = updatesDir()
        val apk = File(dir, rel.apkName)
        val part = File(dir, rel.apkName + ".part")
        val shaFile = File(dir, rel.apkName + ".sha256")
        try {
            dir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part") && f.name != part.name) f.delete()
            }
            if (store.getString(key("partUrl"), null) != rel.apkUrl) part.delete()
            store.edit().putString(key("partUrl"), rel.apkUrl).apply()
            apk.delete()
            shaFile.delete()

            downloadToPart(rel, part, progress, restartAllowed = true)
            if (!part.renameTo(apk)) throw UpdateException(ErrorCode.storageError, "파일 저장 실패")
            store.edit().remove(key("partUrl")).apply()
        } catch (e: UpdateException) {
            throw fail(e.code, e.message ?: e.code.name)
        } catch (e: Exception) {
            val code = mapException(e)
            throw fail(code, "${e.javaClass.simpleName}: ${e.message ?: "-"}")
        }

        transition(State.verifying)
        try {
            val expected = rel.shaUrl?.let { fetchSha(it) } ?: rel.digestSha
            val actual = sha256(apk)
            if (expected == null || !expected.equals(actual, ignoreCase = true)) {
                apk.delete()
                throw UpdateException(ErrorCode.checksumMismatch, "SHA-256 확인값 누락 또는 불일치")
            }
            shaFile.writeText("$expected  ${apk.name}\n")
            verifyPackage(apk, rel.sameCodeReinstall)?.let { code ->
                apk.delete(); shaFile.delete()
                throw UpdateException(code, code.name)
            }
        } catch (e: UpdateException) {
            throw fail(e.code, e.message ?: e.code.name)
        } catch (e: Exception) {
            apk.delete(); shaFile.delete()
            throw fail(ErrorCode.storageError, e.message ?: "검증 실패")
        }
        transition(State.readyToInstall)
        return apk
    }

    private fun downloadToPart(rel: Release, part: File, progress: (Int) -> Unit, restartAllowed: Boolean) {
        var have = if (part.exists()) part.length() else 0L
        if (rel.apkSize > 0 && have > rel.apkSize) { part.delete(); have = 0L }
        if (rel.apkSize > 0 && have == rel.apkSize) return
        val conn = open(rel.apkUrl, "application/octet-stream")
        try {
            if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
            val code = conn.responseCode
            val append = when (code) {
                HttpURLConnection.HTTP_PARTIAL -> true
                HttpURLConnection.HTTP_OK -> { have = 0L; false }
                416 -> {
                    part.delete()
                    if (!restartAllowed) throw UpdateException(ErrorCode.downloadIncomplete, "HTTP 416")
                    conn.disconnect()
                    downloadToPart(rel, part, progress, restartAllowed = false)
                    return
                }
                else -> throw UpdateException(ErrorCode.httpError, "HTTP $code")
            }
            val total = if (rel.apkSize > 0) rel.apkSize else (have + conn.contentLengthLong.coerceAtLeast(0))
            var done = have
            var lastPct = -2
            try {
                conn.inputStream.use { input ->
                    FileOutputStream(part, append).use { output ->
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
            } catch (e: IOException) {
                // 연결 끊김: .part 보존 → 다음 시도에서 Range 이어받기
                throw e
            }
            if (rel.apkSize > 0 && part.length() != rel.apkSize) {
                if (part.length() > rel.apkSize) part.delete()
                throw UpdateException(ErrorCode.downloadIncomplete, "크기 불일치 ${part.length()}/${rel.apkSize}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchSha(url: String): String? = try {
        val conn = open(url, "application/octet-stream")
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) null
            else SHA_HEX.find(readSmall(conn))?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        } finally {
            conn.disconnect()
        }
    } catch (_: Exception) {
        null
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun verifyPackage(apk: File, allowSameCode: Boolean): ErrorCode? {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val info = pm.getPackageArchiveInfo(apk.path, flags) ?: return ErrorCode.invalidPackage
        if (info.packageName != context.packageName) return ErrorCode.invalidPackage
        val code = codeOf(info)
        val current = currentVersionCode()
        if (code < current || (code == current && !allowSameCode)) return ErrorCode.invalidPackage
        val mine = signerHashes(pm.getPackageInfo(context.packageName, flags))
        val theirs = signerHashes(info)
        if (mine.isNotEmpty() && theirs.isNotEmpty() && mine != theirs) return ErrorCode.signatureMismatch
        return null
    }

    @Suppress("DEPRECATION")
    private fun signerHashes(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.orEmpty().map { s -> md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }

    /** 설치 화면을 띄운 뒤 호출 */
    fun onInstallLaunched(rel: Release?) {
        rel?.assetId?.let { store.edit().putString(key("installedAssetId"), it).apply() }
        transition(State.idle)
    }

    // ---------------------------------------------------------------- 전역 정리

    /**
     * 앱 시작·재진입 시 호출.
     * - 24시간 지난 `.part` 삭제
     * - 6시간 초과 또는 이미 설치된(버전 코드 ≤ 현재) APK 삭제
     * - 짝 잃은 `.sha256` 삭제
     */
    fun cleanup() {
        if (state == State.downloading || state == State.verifying) return
        val dir = File(context.cacheDir, UPDATE_DIR)
        val files = dir.listFiles() ?: return
        val now = System.currentTimeMillis()
        val current = runCatching { currentVersionCode() }.getOrDefault(Long.MAX_VALUE)
        for (f in files) {
            val age = now - f.lastModified()
            when {
                f.name.endsWith(".part") -> if (age > PART_MAX_AGE_MS) f.delete()
                f.name.endsWith(".apk") -> {
                    val installed = runCatching {
                        pm.getPackageArchiveInfo(f.path, 0)?.let { codeOf(it) <= current } ?: true
                    }.getOrDefault(true)
                    if (age > APK_MAX_AGE_MS || installed) f.delete()
                }
            }
        }
        dir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".sha256") && !File(dir, f.name.removeSuffix(".sha256")).exists()) f.delete()
        }
        if (dir.listFiles()?.none { it.name.endsWith(".part") } == true) {
            store.edit().remove(key("partUrl")).apply()
        }
    }
}
