package com.ailamp.app

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.share.DiskShare
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.EnumSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/** SMB file bridge for the NanoBot tools. */
class SmbAgentFiles {
    fun run(settingsJson: String, password: String, operation: String, path: String, argument: String): String {
        val settings = JSONObject(settingsJson)
        val base = pathParts(settings.optString("directory"))
        val relative = pathParts(path)
        val target = (base + relative).joinToString("\\")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        return SmbConnectionCheck().withSession(
            settings.getString("host"), settings.getInt("port"), settings.optString("domain"),
            settings.optString("username"), password, settings.optString("auth") == "none"
        ) { session ->
            session.connectShare(settings.getString("share")).use { resource ->
                val share = resource as? DiskShare ?: error("share")
                require(operation != "upload" || relative.isNotEmpty())
                verifyPath(share, base + if (operation == "upload") relative.dropLast(1) else relative)
                val result = when (operation) {
                    "list_dir", "find" -> browse(share, base, relative, operation == "find", argument, deadline)
                    "download" -> download(share, target, File(argument), deadline)
                    "upload" -> upload(share, target, File(argument), deadline)
                    else -> error("operation")
                }
                result.toString()
            }
        }
    }

    private fun pathParts(path: String): List<String> {
        if (path.isEmpty() || path == ".") return emptyList()
        return path.split('/').also { parts ->
            require(parts.all(::validName))
        }
    }

    private fun validName(name: String): Boolean =
        name.isNotEmpty() && name.length <= 255 && !name.endsWith('.') && !name.endsWith(' ') &&
            name.none { it in "\\/:\"<>|*?" || it.isISOControl() }

    private fun hasAttribute(attributes: Long, flag: FileAttributes): Boolean =
        attributes and flag.value != 0L

    private fun verifyPath(share: DiskShare, parts: List<String>) {
        var prefix = ""
        for (part in parts) {
            prefix = if (prefix.isEmpty()) part else "$prefix\\$part"
            val attributes = share.getFileInformation(prefix).basicInformation.fileAttributes
            require(!hasAttribute(attributes, FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT))
        }
    }

    private fun browse(
        share: DiskShare, base: List<String>, start: List<String>, recursive: Boolean, glob: String, deadline: Long,
    ): JSONObject {
        val pattern = glob.lowercase(Locale.ROOT)
        val entries = JSONArray()
        val pending = ArrayDeque<List<String>>()
        pending.add(start)
        var visited = 0
        var scanned = 0
        var truncated = false
        while (pending.isNotEmpty()) {
            if (visited >= 64 || System.nanoTime() >= deadline) {
                truncated = true
                break
            }
            val directory = pending.removeFirst()
            visited++
            share.openDirectory(
                (base + directory).joinToString("\\"),
                EnumSet.of(AccessMask.FILE_LIST_DIRECTORY), EnumSet.noneOf(FileAttributes::class.java),
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)
            ).use { handle ->
                val iterator = handle.iterator()
                while (iterator.hasNext()) {
                    if (scanned++ >= 4096 || entries.length() >= 100 || System.nanoTime() >= deadline) {
                        truncated = true
                        break
                    }
                    val entry = iterator.next()
                    val name = entry.fileName
                    if (!validName(name) || hasAttribute(entry.fileAttributes, FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT)) continue
                    val child = directory + name
                    val isDirectory = hasAttribute(entry.fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY)
                    if (recursive && isDirectory) {
                        if (child.size - start.size <= 12 && pending.size < 64) pending.add(child)
                        else truncated = true
                    }
                    if (!recursive || matchesGlob(name.lowercase(Locale.ROOT), pattern)) {
                        entries.put(JSONObject().put("name", name).put("path", child.joinToString("/"))
                            .put("type", if (isDirectory) "directory" else "file")
                            .put("size", entry.endOfFile))
                    }
                }
            }
            if (scanned >= 4096 || entries.length() >= 100) {
                truncated = truncated || pending.isNotEmpty()
                break
            }
        }
        return JSONObject().put("entries", entries).put("truncated", truncated)
    }

    private fun matchesGlob(name: String, pattern: String): Boolean {
        var offset = 0
        var token = 0
        var star = -1
        var next = 0
        while (offset < name.length) {
            when {
                pattern.getOrNull(token) == '*' -> {
                    star = token++
                    next = offset
                }
                pattern.getOrNull(token) == '?' || pattern.getOrNull(token) == name[offset] -> {
                    offset++
                    token++
                }
                star >= 0 -> {
                    token = star + 1
                    offset = ++next
                }
                else -> return false
            }
        }
        while (pattern.getOrNull(token) == '*') token++
        return token == pattern.length
    }

    private fun download(share: DiskShare, target: String, destination: File, deadline: Long): JSONObject {
        require(target.isNotEmpty())
        var total = 0L
        share.openFile(
            target, EnumSet.of(AccessMask.GENERIC_READ), EnumSet.noneOf(FileAttributes::class.java),
            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)
        ).use { file ->
            val info = file.fileInformation
            require(!hasAttribute(info.basicInformation.fileAttributes, FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT))
            if (info.standardInformation.endOfFile > MAX_BYTES) return JSONObject().put("status", "too_large")
            file.inputStream.use { input ->
                destination.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        check(System.nanoTime() < deadline)
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_BYTES) return JSONObject().put("status", "too_large")
                        output.write(buffer, 0, count)
                    }
                }
            }
            return JSONObject().put("status", "ok").put("size", total)
                .put("last_write", info.basicInformation.lastWriteTime.toString())
        }
    }

    private fun upload(share: DiskShare, target: String, source: File, deadline: Long): JSONObject {
        val temporary = target.substringBeforeLast('\\', "").let { parent ->
            val name = ".ailamp-upload-${UUID.randomUUID()}"
            if (parent.isEmpty()) name else "$parent\\$name"
        }
        var created = false
        var total = 0L
        try {
            share.openFile(
                temporary, EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                EnumSet.noneOf(FileAttributes::class.java), SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_CREATE,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)
            ).use { file ->
                created = true
                source.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (System.nanoTime() >= deadline) return JSONObject().put("status", "timeout")
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (total + count > MAX_BYTES) return JSONObject().put("status", "too_large")
                        check(file.write(buffer, total, 0, count) == count.toLong())
                        total += count
                    }
                }
                file.flush()
                try {
                    file.rename(target, false)
                } catch (error: SMBApiException) {
                    if (error.status == NtStatus.STATUS_OBJECT_NAME_COLLISION) {
                        return JSONObject().put("status", "exists")
                    }
                    throw error
                }
                created = false
            }
            return JSONObject().put("status", "ok").put("size", total)
        } finally {
            if (created) runCatching { share.rm(temporary) }
        }
    }

    private companion object {
        const val MAX_BYTES = 16L * 1024 * 1024
    }
}
