package io.github.leugenea.codexbarmobile.credentials

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

internal interface CredentialFile {
    fun exists(): Boolean
    fun read(): ByteArray
    fun stage(bytes: ByteArray): PreparedCredentialWrite
    fun delete()
}

/** Old and new describe the readable target, not a promise about recovery after power loss. */
internal enum class ExistingCredentialWrite { ABANDONED, OLD, OLD_UNSYNCED, NEW, NEW_UNSYNCED }

/** Same-directory rename after checked fsync; unlike AtomicFile, failures are not just logged. */
internal class AtomicCredentialFile(
    internal val target: File,
    private val beforeRename: () -> Unit = {},
) : CredentialFile {
    override fun exists(): Boolean = target.exists()

    override fun read(): ByteArray = target.inputStream().use { input ->
        val bytes = ByteArray(CredentialBinaryFormat.MAX_FILE + 1)
        var size = 0
        while (size < bytes.size) {
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) break
            size += count
        }
        require(size <= CredentialBinaryFormat.MAX_FILE)
        bytes.copyOf(size)
    }

    override fun stage(bytes: ByteArray): PreparedCredentialWrite = Replacement(stageFile(bytes))

    private fun stageFile(bytes: ByteArray): File {
        val directory = target.parentFile!!
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException()
        val temporary = File.createTempFile("credential-", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
        } catch (failure: Exception) {
            temporary.delete()
            throw failure
        }
        return temporary
    }

    /** Stage both ciphertexts before admission. Only a successful rename changes the active bytes. */
    fun replaceExisting(bytes: ByteArray, sync: (File) -> Unit = ::syncDirectory,
        admit: () -> Boolean): ExistingCredentialWrite {
        val rollback = stageFile(read())
        try {
            val replacement = stageFile(bytes)
            try {
                if (!admit()) return ExistingCredentialWrite.ABANDONED
                if (!install(replacement)) return ExistingCredentialWrite.OLD
                if (syncReplacement(sync)) return ExistingCredentialWrite.NEW
                if (!install(rollback)) return ExistingCredentialWrite.NEW_UNSYNCED
                return if (syncReplacement(sync)) ExistingCredentialWrite.OLD else ExistingCredentialWrite.OLD_UNSYNCED
            } finally { discardStaged(replacement) }
        } finally { discardStaged(rollback) }
    }

    private fun discardStaged(staged: File) {
        try { staged.delete() } catch (_: SecurityException) { /* Cleanup cannot change the active ciphertext. */ }
    }

    private fun install(staged: File): Boolean = try {
        beforeRename()
        staged.renameTo(target)
    } catch (_: Exception) { false }

    private fun syncReplacement(sync: (File) -> Unit): Boolean = syncOnce(sync) || syncOnce(sync)

    private fun syncOnce(sync: (File) -> Unit): Boolean = try {
        sync(target.parentFile!!)
        true
    } catch (_: Exception) { false }

    private inner class Replacement(private val temporary: File) : PreparedCredentialWrite {
        private var consumed = false
        override fun commit(): CredentialResult<Unit> {
            if (consumed) return CredentialResult.Failure(CredentialFailure.FAILED_WRITE)
            consumed = true
            return try {
                beforeRename()
                if (!temporary.renameTo(target)) throw IOException()
                syncDirectory(target.parentFile!!)
                CredentialResult.Success(Unit)
            } catch (_: Exception) {
                CredentialResult.Failure(CredentialFailure.FAILED_WRITE)
            }
        }
        override fun discard() { consumed = true; temporary.delete() }
    }

    override fun delete() {
        if (target.exists() && !target.delete()) throw IOException()
        if (target.parentFile!!.isDirectory) syncDirectory(target.parentFile!!)
    }
}

/** Linux/Android directory barrier: rename/unlink must settle before publication. */
internal fun syncDirectory(directory: File) {
    java.nio.channels.FileChannel.open(directory.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
}
