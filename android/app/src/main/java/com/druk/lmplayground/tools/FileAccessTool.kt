package com.druk.lmplayground.tools

import android.os.Environment
import com.druk.llamacpp.tools.Tool
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "AI file access": lets the loaded model work with files in shared storage
 * the way the user could with a file manager — list, read, write, move, copy,
 * delete and search.
 *
 * Needs the "All files access" special permission (MANAGE_EXTERNAL_STORAGE),
 * which the user grants from Settings → Tools when they switch this tool on.
 * Relative paths resolve against the root of shared storage
 * (/storage/emulated/0), so "Download/notes.txt" works.
 */
class FileAccessTool : Tool {

    override val name = NAME

    override val description =
        "You have real access to the user's files through this tool; never say you can't access files, call it instead. " +
            "Work with files on the phone's shared storage (Download, Documents, DCIM, Pictures, Music, etc.) like a file manager. " +
            "Paths may be absolute or relative to the storage root, e.g. 'Download/notes.txt'. " +
            "Actions: list (folder contents), read (text file, use offset for long files), write (create/overwrite text file), " +
            "append, mkdir, move (also renames), copy, delete (set recursive=true for non-empty folders), info, " +
            "search (find files whose name contains 'query' under 'path'). Always list or search first if unsure a path exists."

    override val parametersSchema = """
        {"type":"object","properties":{
          "action":{"type":"string","enum":["list","read","write","append","mkdir","move","copy","delete","info","search"]},
          "path":{"type":"string","description":"File or folder path. Relative paths start at the storage root. Use '' or '/' for the root."},
          "destination":{"type":"string","description":"Target path for move/copy."},
          "content":{"type":"string","description":"Text to write or append."},
          "query":{"type":"string","description":"Case-insensitive part of a file name, for search."},
          "offset":{"type":"integer","description":"Character offset to start reading from (read only)."},
          "recursive":{"type":"boolean","description":"Allow deleting a non-empty folder."}
        },"required":["action"]}
    """.trimIndent()

    private val root: File get() = Environment.getExternalStorageDirectory()

    override fun execute(arguments: String): String {
        return try {
            if (!Environment.isExternalStorageManager()) {
                return error(
                    "File access permission is not granted. Tell the user to open Settings → Tools in LM Playground " +
                        "and tap 'AI file access' to grant 'All files access'."
                )
            }
            val args = JSONObject(arguments)
            when (val action = args.optString("action")) {
                "list" -> list(resolve(args.optString("path")))
                "read" -> read(resolve(args.optString("path")), args.optInt("offset", 0))
                "write" -> write(resolve(args.optString("path")), args.optString("content"), append = false)
                "append" -> write(resolve(args.optString("path")), args.optString("content"), append = true)
                "mkdir" -> mkdir(resolve(args.optString("path")))
                "move" -> move(resolve(args.optString("path")), resolve(args.optString("destination")))
                "copy" -> copy(resolve(args.optString("path")), resolve(args.optString("destination")))
                "delete" -> delete(resolve(args.optString("path")), args.optBoolean("recursive", false))
                "info" -> info(resolve(args.optString("path")))
                "search" -> search(resolve(args.optString("path")), args.optString("query"))
                else -> error("Unknown action '$action'")
            }
        } catch (e: Exception) {
            error(e.message ?: e.javaClass.simpleName)
        }
    }

    // --- actions ----------------------------------------------------------

    private fun list(dir: File): String {
        if (!dir.exists()) return error("Not found: ${display(dir)}")
        if (!dir.isDirectory) return info(dir)
        val children = dir.listFiles()?.sortedWith(
            compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })
        ).orEmpty()
        val shown = children.take(MAX_LIST)
        val entries = JSONArray()
        for (f in shown) {
            entries.put(
                if (f.isDirectory) "${f.name}/"
                else "${f.name} (${humanSize(f.length())})"
            )
        }
        return JSONObject()
            .put("path", display(dir))
            .put("count", children.size)
            .put("entries", entries)
            .apply { if (children.size > MAX_LIST) put("note", "Showing first $MAX_LIST of ${children.size}") }
            .toString()
    }

    private fun read(file: File, offset: Int): String {
        if (!file.exists()) return error("Not found: ${display(file)}")
        if (file.isDirectory) return error("${display(file)} is a folder; use action=list")
        if (file.length() > MAX_READ_BYTES) {
            return error("File is ${humanSize(file.length())}; too large to read (limit ${humanSize(MAX_READ_BYTES)}).")
        }
        val bytes = file.readBytes()
        if (looksBinary(bytes)) {
            return error("${display(file)} is a binary file (${humanSize(file.length())}); it can't be read as text.")
        }
        val text = String(bytes, Charsets.UTF_8)
        val start = offset.coerceIn(0, text.length)
        val end = (start + MAX_READ_CHARS).coerceAtMost(text.length)
        return JSONObject()
            .put("path", display(file))
            .put("total_chars", text.length)
            .put("offset", start)
            .put("content", text.substring(start, end))
            .apply { if (end < text.length) put("next_offset", end) }
            .toString()
    }

    private fun write(file: File, content: String, append: Boolean): String {
        if (file.isDirectory) return error("${display(file)} is a folder")
        file.parentFile?.mkdirs()
        if (append) file.appendText(content) else file.writeText(content)
        return ok("${if (append) "Appended to" else "Wrote"} ${display(file)} (${humanSize(file.length())})")
    }

    private fun mkdir(dir: File): String {
        if (dir.isDirectory) return ok("Folder already exists: ${display(dir)}")
        return if (dir.mkdirs()) ok("Created ${display(dir)}") else error("Could not create ${display(dir)}")
    }

    private fun move(src: File, dst: File): String {
        if (!src.exists()) return error("Not found: ${display(src)}")
        val target = if (dst.isDirectory) File(dst, src.name) else dst
        if (target.exists()) return error("Destination already exists: ${display(target)}")
        target.parentFile?.mkdirs()
        if (!src.renameTo(target)) {
            src.copyRecursively(target, overwrite = false)
            src.deleteRecursively()
        }
        return ok("Moved ${display(src)} → ${display(target)}")
    }

    private fun copy(src: File, dst: File): String {
        if (!src.exists()) return error("Not found: ${display(src)}")
        val target = if (dst.isDirectory) File(dst, src.name) else dst
        if (target.exists()) return error("Destination already exists: ${display(target)}")
        target.parentFile?.mkdirs()
        src.copyRecursively(target, overwrite = false)
        return ok("Copied ${display(src)} → ${display(target)}")
    }

    private fun delete(file: File, recursive: Boolean): String {
        if (!file.exists()) return error("Not found: ${display(file)}")
        if (file.canonicalPath == root.canonicalPath) return error("Refusing to delete the storage root")
        if (file.isDirectory && !file.list().isNullOrEmpty() && !recursive) {
            return error("${display(file)} is a non-empty folder; set recursive=true to delete it and everything in it")
        }
        val okDeleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
        return if (okDeleted) ok("Deleted ${display(file)}") else error("Could not delete ${display(file)}")
    }

    private fun info(file: File): String {
        if (!file.exists()) return error("Not found: ${display(file)}")
        return JSONObject()
            .put("path", display(file))
            .put("type", if (file.isDirectory) "folder" else "file")
            .apply { if (file.isFile) put("size", humanSize(file.length())) }
            .put("modified", DATE_FORMAT.format(Date(file.lastModified())))
            .toString()
    }

    private fun search(dir: File, query: String): String {
        if (query.isBlank()) return error("search needs a non-empty 'query'")
        if (!dir.isDirectory) return error("Not a folder: ${display(dir)}")
        val needle = query.lowercase()
        val hits = JSONArray()
        var scanned = 0
        val walk = dir.walkTopDown()
            .maxDepth(MAX_SEARCH_DEPTH)
            .onEnter { it == dir || (!it.name.startsWith(".") && it.name != "Android") }
        for (f in walk) {
            if (hits.length() >= MAX_SEARCH_RESULTS || scanned > MAX_SEARCH_SCAN) break
            scanned++
            if (f != dir && f.name.lowercase().contains(needle)) {
                hits.put(display(f) + if (f.isDirectory) "/" else "")
            }
        }
        return JSONObject()
            .put("query", query)
            .put("under", display(dir))
            .put("results", hits)
            .apply { if (hits.length() >= MAX_SEARCH_RESULTS) put("note", "Result limit reached; search a narrower folder") }
            .toString()
    }

    // --- helpers ----------------------------------------------------------

    private fun resolve(path: String): File {
        val p = path.trim().removePrefix("~").trim()
        if (p.isEmpty() || p == "/") return root
        val f = File(p)
        val candidate = if (f.isAbsolute && (p.startsWith("/storage") || p.startsWith("/sdcard"))) f else File(root, p.trimStart('/'))
        return candidate.canonicalFile
    }

    private fun display(f: File): String {
        val rootPath = root.canonicalPath
        val path = f.canonicalPath
        return if (path == rootPath) "/" else path.removePrefix("$rootPath/")
    }

    private fun looksBinary(bytes: ByteArray): Boolean {
        val sample = bytes.take(4096)
        return sample.count { it == 0.toByte() } > 0
    }

    private fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

    private fun ok(message: String) = JSONObject().put("ok", message).toString()
    private fun error(message: String) = JSONObject().put("error", message).toString()

    companion object {
        const val NAME = "file_access"
        private const val MAX_LIST = 200
        private const val MAX_READ_CHARS = 12_000
        private const val MAX_READ_BYTES = 8L * 1024 * 1024
        private const val MAX_SEARCH_RESULTS = 100
        private const val MAX_SEARCH_SCAN = 50_000
        private const val MAX_SEARCH_DEPTH = 8
        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    }
}
