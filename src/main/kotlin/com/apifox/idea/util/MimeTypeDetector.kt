package com.apifox.idea.util

import java.io.File
import java.io.RandomAccessFile
import java.net.URLConnection
import java.nio.file.Files

/**
 * 纯离线、跨平台一致的文件 MIME Type 探测工具。
 * 优先级：显式指定的媒体类型 -> 权威标准扩展名映射表 -> 文件魔数嗅探 -> JDK/系统探测 -> application/octet-stream 兜底。
 */
object MimeTypeDetector {

    const val DEFAULT_BINARY_MIME = "application/octet-stream"

    private val EXTENSION_MIME_MAP: Map<String, String> = mapOf(
        // 版式与办公文档
        "pdf" to "application/pdf",
        "ofd" to "application/ofd",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "wps" to "application/vnd.ms-works",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "odp" to "application/vnd.oasis.opendocument.presentation",
        "rtf" to "application/rtf",
        "csv" to "text/csv",

        // 图片
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "svg" to "image/svg+xml",
        "bmp" to "image/bmp",
        "ico" to "image/x-icon",
        "tif" to "image/tiff",
        "tiff" to "image/tiff",
        "avif" to "image/avif",
        "heic" to "image/heic",

        // 文本与配置数据
        "json" to "application/json",
        "xml" to "application/xml",
        "txt" to "text/plain",
        "log" to "text/plain",
        "conf" to "text/plain",
        "ini" to "text/plain",
        "properties" to "text/plain",
        "html" to "text/html",
        "htm" to "text/html",
        "css" to "text/css",
        "js" to "application/javascript",
        "mjs" to "application/javascript",
        "md" to "text/markdown",
        "markdown" to "text/markdown",
        "yml" to "application/x-yaml",
        "yaml" to "application/x-yaml",
        "sql" to "application/sql",

        // 压缩包与归档
        "zip" to "application/zip",
        "gz" to "application/gzip",
        "gzip" to "application/gzip",
        "tgz" to "application/gzip",
        "tar" to "application/x-tar",
        "7z" to "application/x-7z-compressed",
        "rar" to "application/vnd.rar",
        "bz2" to "application/x-bzip2",
        "xz" to "application/x-xz",
        "jar" to "application/java-archive",
        "war" to "application/java-archive",
        "apk" to "application/vnd.android.package-archive",
        "wasm" to "application/wasm",

        // 音视频与字体
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg",
        "aac" to "audio/aac",
        "flac" to "audio/flac",
        "m4a" to "audio/mp4",
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        "avi" to "video/x-msvideo",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
        "woff" to "font/woff",
        "woff2" to "font/woff2",
        "ttf" to "font/ttf",
        "otf" to "font/otf"
    )

    fun detectContentType(file: File, explicitContentType: String? = null): String {
        val explicit = explicitContentType?.trim()
        if (!explicit.isNullOrBlank() && explicit.contains("/")) {
            return explicit
        }

        val lowerName = file.name.lowercase()
        if (lowerName.endsWith(".tar.gz")) {
            return "application/gzip"
        }

        val ext = file.extension.lowercase()
        if (ext.isNotEmpty()) {
            EXTENSION_MIME_MAP[ext]?.let { return it }
        }

        sniffMagicBytes(file)?.let { return it }

        val guessed = runCatching { URLConnection.guessContentTypeFromName(file.name) }
            .getOrNull()
            ?.takeIf { it.contains("/") }
        if (guessed != null) {
            return guessed
        }

        if (file.exists()) {
            val probed = runCatching { Files.probeContentType(file.toPath()) }
                .getOrNull()
                ?.takeIf { it.contains("/") }
            if (probed != null) {
                return probed
            }
        }

        return DEFAULT_BINARY_MIME
    }

    private fun sniffMagicBytes(file: File): String? {
        if (!file.exists() || !file.isFile || file.length() < 4) return null
        return runCatching {
            val buf = ByteArray(16)
            val readLen = RandomAccessFile(file, "r").use { raf ->
                raf.read(buf)
            }
            if (readLen < 4) return@runCatching null

            when {
                // %PDF-
                readLen >= 5 &&
                    buf[0] == 0x25.toByte() &&
                    buf[1] == 0x50.toByte() &&
                    buf[2] == 0x44.toByte() &&
                    buf[3] == 0x46.toByte() &&
                    buf[4] == 0x2D.toByte() -> "application/pdf"

                // PNG
                readLen >= 8 &&
                    buf[0] == 0x89.toByte() &&
                    buf[1] == 0x50.toByte() &&
                    buf[2] == 0x4E.toByte() &&
                    buf[3] == 0x47.toByte() &&
                    buf[4] == 0x0D.toByte() &&
                    buf[5] == 0x0A.toByte() &&
                    buf[6] == 0x1A.toByte() &&
                    buf[7] == 0x0A.toByte() -> "image/png"

                // JPEG
                buf[0] == 0xFF.toByte() &&
                    buf[1] == 0xD8.toByte() &&
                    buf[2] == 0xFF.toByte() -> "image/jpeg"

                // GIF87a / GIF89a
                readLen >= 6 &&
                    buf[0] == 'G'.code.toByte() &&
                    buf[1] == 'I'.code.toByte() &&
                    buf[2] == 'F'.code.toByte() &&
                    buf[3] == '8'.code.toByte() &&
                    (buf[4] == '7'.code.toByte() || buf[4] == '9'.code.toByte()) &&
                    buf[5] == 'a'.code.toByte() -> "image/gif"

                // ZIP (PK\x03\x04)
                buf[0] == 0x50.toByte() &&
                    buf[1] == 0x4B.toByte() &&
                    buf[2] == 0x03.toByte() &&
                    buf[3] == 0x04.toByte() -> "application/zip"

                else -> null
            }
        }.getOrNull()
    }
}
