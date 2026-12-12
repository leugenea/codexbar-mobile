package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.credentials.AndroidCredentialCipher
import io.github.leugenea.codexbarmobile.credentials.AtomicCredentialFile
import io.github.leugenea.codexbarmobile.credentials.CredentialResult
import io.github.leugenea.codexbarmobile.credentials.ExistingCredentialWrite
import io.github.leugenea.codexbarmobile.credentials.SealedCredential
import io.github.leugenea.codexbarmobile.credentials.SensitiveValue
import java.io.File
import java.util.UUID

internal const val OLLAMA_KEY_LIMIT = 4096
private const val IV_SIZE = 12
private const val TAG_SIZE = 16

internal fun CharSequence.isOllamaKey() = length in 1..OLLAMA_KEY_LIMIT && all { it in '!'..'~' }

internal fun String.toOllamaKey(): SensitiveValue? {
    if (!isOllamaKey()) return null
    val bytes = toByteArray(Charsets.US_ASCII)
    return try { SensitiveValue.copyOf(bytes) } finally { bytes.fill(0) }
}

/** A single bearer, with a separate slot, Keystore alias and authenticated format from Codex. */
internal class OllamaKeySlot(root: File, packageName: String, slot: UUID) {
    val directory = File(root, "ollama-credentials/$slot")
    private val target = File(directory, "key.bin")
    private val file = AtomicCredentialFile(target)
    private val cipher = AndroidCredentialCipher("$packageName.ollama-credentials.$slot")
    private val aad = "ollama-cloud-key-v1:$slot".toByteArray(Charsets.US_ASCII)

    fun write(key: SensitiveValue): Boolean = guarded(false) {
        checkPath()
        val plaintext = key.copyBytes()
        try {
            check(valid(plaintext))
            check(!file.exists())
            val sealed = cipher.encrypt(plaintext, aad, existingFile = false)
            check(sealed.iv.size == IV_SIZE)
            val pending = file.stage(sealed.iv + sealed.ciphertext)
            try { pending.commit() is CredentialResult.Success } finally { pending.discard() }
        } finally { plaintext.fill(0) }
    }

    fun replace(key: SensitiveValue, admit: () -> Boolean): ExistingCredentialWrite = guarded(ExistingCredentialWrite.OLD) {
        checkPath()
        val plaintext = key.copyBytes()
        val sealed = try {
            check(valid(plaintext))
            cipher.encrypt(plaintext, aad, existingFile = true)
        } finally { plaintext.fill(0) }
        check(sealed.iv.size == IV_SIZE)
        file.replaceExisting(sealed.iv + sealed.ciphertext, admit = admit)
    }

    fun read(): SensitiveValue? = guarded(null) {
        checkPath()
        val bytes = file.read()
        check(bytes.size in (IV_SIZE + TAG_SIZE + 1)..(IV_SIZE + TAG_SIZE + OLLAMA_KEY_LIMIT))
        val plaintext = cipher.decrypt(SealedCredential(bytes.copyOf(IV_SIZE), bytes.copyOfRange(IV_SIZE, bytes.size)), aad)
        try { if (valid(plaintext)) SensitiveValue.copyOf(plaintext) else null } finally { plaintext.fill(0) }
    }

    fun deleteKey() {
        cipher.deleteKey()
        check(!cipher.containsKey())
    }

    private fun valid(bytes: ByteArray) = bytes.size in 1..OLLAMA_KEY_LIMIT && bytes.all { it.toInt() in 33..126 }

    private fun checkPath() { check(target.canonicalFile == target.absoluteFile) }

    private fun <T> guarded(fallback: T, action: () -> T): T = try { action() } catch (_: Exception) { fallback }
}
