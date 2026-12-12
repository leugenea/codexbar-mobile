package io.github.leugenea.codexbarmobile.credentials

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExistingCredentialWriteTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cancellationAndFailedRenameLeaveOriginalBytesWithoutDirectorySync() {
        expectWrite(ExistingCredentialWrite.ABANDONED, oldBytes, false, 0, 0)
        expectWrite(ExistingCredentialWrite.OLD, oldBytes, true, 1, 0, renameFailures = setOf(1))
    }

    @Test fun transientPostRenameFailureConfirmsTheNewBytesWithoutRepeatingRename() {
        expectWrite(ExistingCredentialWrite.NEW, newBytes, true, 1, 1)
        expectWrite(ExistingCredentialWrite.NEW, newBytes, true, 1, 2, syncFailures = setOf(1))
    }

    @Test fun ongoingPostRenameFailureRestoresTheOriginalBeforeReportingItActive() {
        expectWrite(ExistingCredentialWrite.OLD, oldBytes, true, 2, 3, syncFailures = setOf(1, 2))
        expectWrite(ExistingCredentialWrite.OLD_UNSYNCED, oldBytes, true, 2, 4, syncFailures = setOf(1, 2, 3, 4))
    }

    @Test fun failedRollbackRenameReportsTheNewBytesAreAlreadyActive() {
        expectWrite(ExistingCredentialWrite.NEW_UNSYNCED, newBytes, true, 2, 2,
            renameFailures = setOf(2), syncFailures = setOf(1, 2))
    }

    private fun expectWrite(expected: ExistingCredentialWrite, active: ByteArray, admitted: Boolean, renames: Int, syncs: Int,
        renameFailures: Set<Int> = emptySet(), syncFailures: Set<Int> = emptySet()) {
        val directory = folder.newFolder()
        val target = File(directory, "key.bin").apply { writeBytes(oldBytes) }
        var rename = 0
        var sync = 0
        val file = AtomicCredentialFile(target) { if (++rename in renameFailures) throw IOException() }
        val result = file.replaceExisting(newBytes, sync = {
            // Every sync follows a real rename, even when the durability check fails.
            assertTrue("Sync sees the installed ciphertext", target.readBytes().contentEquals(if (rename == 1) newBytes else oldBytes))
            if (++sync in syncFailures) throw IOException()
        }) {
            assertTrue("Decision still sees the previous ciphertext", target.readBytes().contentEquals(oldBytes))
            admitted
        }
        assertEquals(expected, result)
        assertTrue("Expected ciphertext remains at the same path", target.readBytes().contentEquals(active))
        assertEquals(renames, rename)
        assertEquals(syncs, sync)
        assertEquals(listOf("key.bin"), directory.list()?.toList())
    }

    private val oldBytes = byteArrayOf(0, 1, 0)
    private val newBytes = byteArrayOf(1, 0, 1)
}
