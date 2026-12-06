package io.github.leugenea.codexbarmobile.account

import android.content.Context
import io.github.leugenea.codexbarmobile.credentials.AndroidCredentialCipher
import io.github.leugenea.codexbarmobile.credentials.KeystoreCredentialStore
import io.github.leugenea.codexbarmobile.credentials.syncDirectory
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryStore
import io.github.leugenea.codexbarmobile.ollama.OllamaKeySlot
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Only a checked catalog reservation (or deletion receipt) authorizes physical cleanup. */
internal class AdditionArtifacts(private val context: Context, private val root: File) {
    fun ollamaSlot(address: AccountStorage): OllamaKeySlot {
        require(address.type == AccountType.OLLAMA_CLOUD)
        return OllamaKeySlot(root, context.packageName, address.credentialSlot)
    }

    private fun slot(address: AccountStorage) = if (address.type == AccountType.OLLAMA_CLOUD) ollamaSlot(address).directory
        else KeystoreCredentialStore.file(context, address.credentialSlot).parentFile!!

    fun sync(address: AccountStorage) {
        val credential = slot(address)
        syncDirectory(credential)
        syncDirectory(credential.parentFile!!)
        if (address.type == AccountType.CODEX) syncDirectory(address.historyDirectory(root))
        syncDirectory(root)
    }

    fun remove(address: AccountStorage): Boolean {
        val key = runCatching {
            if (address.type == AccountType.OLLAMA_CLOUD) ollamaSlot(address).deleteKey()
            else AndroidCredentialCipher(KeystoreCredentialStore.alias(context, address.credentialSlot)).deleteKey()
        }
        val credential = runCatching { removeDirectory(slot(address)) }
        val history = runCatching {
            removeDirectory(when (address.type) {
                AccountType.CODEX -> address.historyDirectory(root)
                AccountType.OLLAMA_CLOUD -> OllamaHistoryStore.directory(root, address)
            })
        }
        return key.isSuccess && credential.isSuccess && history.isSuccess
    }

    private fun removeDirectory(directory: File) {
        // Reject redirected directories and unexpected nested structures. Never traverse them.
        require(directory.canonicalFile == directory.absoluteFile)
        if (Files.exists(directory.toPath(), NOFOLLOW_LINKS)) {
            require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
            requireNotNull(directory.listFiles()).forEach {
                require(!Files.isDirectory(it.toPath(), NOFOLLOW_LINKS))
                Files.delete(it.toPath())
            }
            Files.delete(directory.toPath())
        }
        directory.parentFile?.takeIf(File::isDirectory)?.let(::syncDirectory)
        syncDirectory(root)
    }
}
