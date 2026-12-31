package com.spw.fm.store

import com.spw.fm.engine.*
import com.spw.fm.BuildInfo

import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/** 可注入的文件读写端口，便于离线测试恢复与原子替换语义。 */
internal interface JsonFileAccess {
    fun read(path: Path): String?
    fun writeAtomic(path: Path, content: String)
}

internal object NioJsonFileAccess : JsonFileAccess {
    override fun read(path: Path): String? = try {
        Files.readString(path, StandardCharsets.UTF_8)
    } catch (_: NoSuchFileException) {
        null
    }

    override fun writeAtomic(path: Path, content: String) {
        path.parent?.let(Files::createDirectories)
        val temporary = path.resolveSibling("${path.fileName}.${UUID.randomUUID()}.tmp")
        Files.writeString(temporary, content, StandardCharsets.UTF_8)
        try {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
