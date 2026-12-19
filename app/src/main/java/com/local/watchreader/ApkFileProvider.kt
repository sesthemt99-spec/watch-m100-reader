package com.local.watchreader

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileNotFoundException

/**
 * androidx FileProvider 대신 쓰는 최소 구현.
 * res/xml/file_paths.xml 의 <cache-path> 항목만 content:// URI로 읽기 전용 공유한다.
 */
class ApkFileProvider : ContentProvider() {

    private val roots: Map<String, File> by lazy { loadRoots(context!!) }

    override fun onCreate(): Boolean = true

    override fun attachInfo(context: Context, info: ProviderInfo) {
        super.attachInfo(context, info)
        if (info.exported) throw SecurityException("ApkFileProvider must not be exported")
        if (!info.grantUriPermissions) throw SecurityException("ApkFileProvider must grant URI permissions")
    }

    private fun fileFor(uri: Uri): File {
        val segments = uri.pathSegments
        if (segments.size < 2) throw FileNotFoundException("Bad uri: $uri")
        val root = roots[segments[0]] ?: throw FileNotFoundException("Unknown root: ${segments[0]}")
        val file = File(root, segments.drop(1).joinToString(File.separator)).canonicalFile
        if (!file.path.startsWith(root.path + File.separator)) throw SecurityException("Path outside root")
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only provider")
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String =
        if (uri.lastPathSegment?.endsWith(".apk", true) == true) APK_MIME else "application/octet-stream"

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor {
        val file = fileFor(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val names = ArrayList<String>()
        val values = ArrayList<Any?>()
        for (c in cols) {
            when (c) {
                OpenableColumns.DISPLAY_NAME -> { names.add(c); values.add(file.name) }
                OpenableColumns.SIZE -> { names.add(c); values.add(file.length()) }
            }
        }
        return MatrixCursor(names.toTypedArray(), 1).apply { addRow(values.toTypedArray()) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    companion object {
        const val APK_MIME = "application/vnd.android.package-archive"

        fun authority(context: Context) = "${context.packageName}.update_files"

        private fun loadRoots(context: Context): Map<String, File> {
            val map = HashMap<String, File>()
            val parser = context.resources.getXml(R.xml.file_paths)
            try {
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG && parser.name == "cache-path") {
                        val name = parser.getAttributeValue(null, "name")
                        val path = parser.getAttributeValue(null, "path") ?: ""
                        if (!name.isNullOrEmpty()) map[name] = File(context.cacheDir, path).canonicalFile
                    }
                    ev = parser.next()
                }
            } finally {
                parser.close()
            }
            return map
        }

        fun uriFor(context: Context, file: File): Uri {
            val f = file.canonicalFile
            for ((name, root) in loadRoots(context)) {
                if (f.path.startsWith(root.path + File.separator)) {
                    val rel = f.path.substring(root.path.length + 1)
                    return Uri.Builder().scheme("content").authority(authority(context))
                        .encodedPath("/" + Uri.encode(name) + "/" + Uri.encode(rel, "/"))
                        .build()
                }
            }
            throw IllegalArgumentException("No configured root for $f")
        }
    }
}
