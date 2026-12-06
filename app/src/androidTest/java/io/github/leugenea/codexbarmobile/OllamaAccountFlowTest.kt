package io.github.leugenea.codexbarmobile

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.leugenea.codexbarmobile.account.*
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceClient
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.OllamaKeySlot
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage
import io.github.leugenea.codexbarmobile.ollama.toOllamaKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class OllamaAccountFlowTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = AccountSelectionFixture()
    private val requests = CopyOnWriteArrayList<Int>()
    @Volatile private var reply = Reply(200, LEGACY)
    private val client = OllamaBalanceClient("0.1.0") { http, request ->
        check(request.url.toString() == "https://ollama.com/api/balance" && request.method == "GET")
        requests += when (request.header("Authorization")) {
            "Bearer $FIRST" -> 1
            "Bearer $SECOND" -> 2
            else -> error("Unexpected synthetic authorization")
        }
        val scripted = reply
        object : Call by http.newCall(request) {
            override fun enqueue(responseCallback: Callback) {
                responseCallback.onResponse(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(scripted.status).message("Fixture").body(scripted.body.toResponseBody()).build())
            }
        }
    }

    @After fun cleanup() = fixture.cleanup()

    @Test fun failedVerificationPreservesCodexThenExplicitConnectSwitchRelaunchRefreshAndRemove() {
        fixture.prepare(entries = 1)
        fixture.ollamaRead = client::await
        fixture.start()
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fixture.phase(fixture.runtime(fixture.a), ConnectionPhase.RESTORED)
            fixture.settle(fixture.runtime(fixture.a))
            val codexBefore = fixture.bytes(fixture.a)
            openAccounts(compose)
            click("accounts-add")
            click("add-type-ollama")
            val name = "Synthetic Ollama"
            compose.onNodeWithTag("add-account-name").performTextReplacement(name)
            enterKey(FIRST)
            val field = compose.onNodeWithTag("ollama-key").fetchSemanticsNode().config
            assertTrue("Key field exposes password semantics", field.contains(SemanticsProperties.Password))
            assertFalse("Displayed text does not contain the fixture bearer", field[SemanticsProperties.EditableText].text.contains(FIRST))
            assertTrue("Raw input semantics must be blank", field[SemanticsProperties.InputText].text.isEmpty())
            assertTrue("Autofill cannot save the draft", field[SemanticsProperties.FillableData].textValue.isNullOrEmpty())
            scenario.recreate()
            openAccounts(compose)
            click("accounts-add")
            click("add-type-ollama")
            compose.onNodeWithTag("add-account-name").performTextReplacement(name)
            compose.onNodeWithTag("add-account-submit").assertIsNotEnabled()
            assertTrue(requests.isEmpty())

            val rejected = listOf(Reply(401) to R.string.ollama_invalid_key, Reply(429) to R.string.ollama_rate_limited,
                Reply(503) to R.string.ollama_read_failed, Reply(200, "{}") to R.string.ollama_balance_unavailable)
            rejected.forEachIndexed { index, (response, error) ->
                reply = response
                enterKey(FIRST)
                click("add-account-submit")
                awaitTag("add-account-error")
                compose.onNodeWithTag("add-account-error").assertTextEquals(fixture.context.getString(error))
                compose.onNodeWithTag("add-account-submit").assertIsNotEnabled()
                assertEquals(index + 1, requests.size)
                assertEquals(listOf(fixture.a), fixture.catalog.snapshot().entries)
                assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
                assertNull(fixture.catalog.snapshot().candidate)
                assertFalse(File(fixture.directory, "ollama-credentials").exists())
            }
            assertTrue(codexBefore == fixture.bytes(fixture.a))
            assertEquals(0L, fixture.aTransport.requests.get())

            reply = Reply(200, LEGACY)
            submit(FIRST)
            awaitTag("ollama-usage")
            compose.onNodeWithText("Remaining: 62.5%").assertExists()
            compose.onNodeWithText("Remaining: Unavailable").assertExists()
            compose.onNodeWithText("Session quota").assertExists()
            compose.onNodeWithText("Weekly quota").assertExists()
            assertEquals(2, compose.onAllNodesWithText("Resets at:", substring = true).fetchSemanticsNodes().size)
            compose.onNodeWithText("Resets at: Unavailable").assertExists()
            compose.onNodeWithText("Purchased credits").assertExists()
            compose.onNodeWithText("Balance: 0 USD").assertExists()
            val first = currentOllama()
            assertNoCodexAuthority(first)
            assertEncrypted(first, FIRST)
            assertEquals(5, requests.size)

            openAccounts(compose)
            click("accounts-add")
            click("add-type-ollama")
            compose.onNodeWithTag("add-account-name").performTextReplacement(name)
            submit(SECOND)
            awaitTag("add-account-error")
            compose.onNodeWithTag("add-account-error").assertTextEquals(fixture.context.getString(R.string.ollama_name_conflict))
            assertEquals(5, requests.size)
            compose.onNodeWithTag("add-account-name").performTextReplacement("Synthetic other")
            reply = Reply(200, MONTHLY)
            submit(SECOND)
            awaitTag("ollama-usage")
            val second = currentOllama()
            compose.onNodeWithText("Included monthly quota").assertExists()
            compose.onNodeWithText("Balance: 7.25 USD").assertExists()
            compose.onNodeWithText("Allowance: 20 USD").assertExists()
            compose.onNodeWithText("Balance: Unavailable").assertExists()
            compose.onNodeWithText("Period ends (exclusive): Unavailable").assertExists()
            pick(first)
            compose.onNodeWithText("Remaining: 62.5%").assertExists()
            assertEquals(6, requests.size) // Selecting an Ollama account doesn't enqueue a read.
            assertEncrypted(second, SECOND)
        }

        val first = currentOllama()
        val second = fixture.catalog.snapshot().entries.single { it.type == AccountType.OLLAMA_CLOUD && it != first }
        reopen()
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitTag("ollama-usage")
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            assertEquals(6, requests.size)
            status(R.string.ollama_refresh_prompt)
            reply = Reply(429)
            click("ollama-refresh")
            status(R.string.ollama_rate_limited)
            reply = Reply(200, MONTHLY)
            click("ollama-refresh")
            compose.waitUntil(8_000) { compose.onAllNodesWithText("Included monthly quota").fetchSemanticsNodes().size == 1 }
            reply = Reply(401)
            click("ollama-refresh")
            status(R.string.ollama_saved_unauthorized)
            assertEquals(listOf(1, 1, 1), requests.takeLast(3))
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            assertEncrypted(first, FIRST)
            compose.onNodeWithTag("ollama-refresh").assertIsNotEnabled()

            openAddressedSettings(compose, second.storage.id)
            compose.onNodeWithTag("history-export").assertDoesNotExist()
            click("remove-account")
            click("remove-account-cancel")
            assertEncrypted(second, SECOND)
            click("remove-account")
            click("remove-account-confirm")
            awaitTag("accounts-screen")
            assertRemoved(second.storage)
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            assertEncrypted(first, FIRST)
            openAddressedSettings(compose, first.storage.id)
            click("remove-account")
            click("remove-account-confirm")
            awaitTag("accounts-screen")
            assertRemoved(first.storage)
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertTrue(fixture.keyExists(fixture.a))
            // Exactly Codex's pre-existing removal fallback policy; no Ollama request.
            assertEquals(9, requests.size)
        }
    }

    @Test fun confirmedRemovalAndOrphanCleanupDeleteOnlyExactTypedKeysAfterInterruption() {
        fixture.prepare(entries = 0)
        val failAdmission = AtomicBoolean(true)
        val catalogFile = CatalogFile(File(fixture.directory, "account-catalog"))
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") }, beforeDirectorySync = {
            if (failAdmission.get() && catalogFile.read().entries.isNotEmpty()) throw IOException("held admission sync")
        })
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val held = fixture.receipt("first admission has an installed but unconfirmed replacement") {
            owner.connectOllama("Synthetic first", key(FIRST))
        } as OllamaConnectResult.Pending
        val address = held.address
        assertTrue(fixture.catalog.snapshots.value.entries.isEmpty())
        assertEquals(address, catalogFile.read().entries.single().storage)
        assertEquals(OllamaConnectResult.Pending(address), fixture.receipt("retry stays fenced") { owner.confirmOllamaAddition(address) })
        failAdmission.set(false)
        assertEquals(OllamaConnectResult.Added, fixture.receipt("retry confirms the same stored slot") { owner.confirmOllamaAddition(address) })
        assertEquals(1, requests.size)
        assertEncrypted(currentOllama(), FIRST)

        assertEquals(OllamaConnectResult.Added, fixture.receipt("add a surviving peer") {
            owner.connectOllama("Synthetic second", key(SECOND))
        })
        val peer = currentOllama()
        val abandoned = requireNotNull(fixture.catalog.reserveAddition(requireNotNull(AccountDisplayName.from("Synthetic orphan")), AccountType.OLLAMA_CLOUD))
        assertTrue(slot(abandoned).write(key(FIRST)))
        assertNotNull(fixture.catalog.beginHistoryFreeDeletion(address))
        reopen(install = false)
        assertTrue(fixture.receipt("cold recovery and explicit retry drain the exact reservations") { fixture.owner.recoverAddition() })
        assertNull(fixture.catalog.snapshot().candidate)
        assertRemoved(abandoned)
        val oldRoot = requireNotNull(fixture.owner.dashboard().value)
        assertEquals(peer.storage, fixture.owner.historyFreeSettings(peer.storage.id))
        assertTrue(fixture.receipt("retry deletion from its typed journal") { fixture.owner.removeHistoryFree(address) })
        assertRemoved(address)
        assertSame(oldRoot, fixture.owner.dashboard().value)
        assertEncrypted(peer, SECOND)
        assertEquals(listOf(1, 2), requests.toList())
    }

    @Test fun staleSelectionAndLostKeyCannotSendAReadOrChangeThePeer() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        fixture.receipt("add both synthetic accounts") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val stale = requireNotNull(owner.dashboard().value)
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic second", key(SECOND)))
            owner.refreshOllama(stale)
            assertEquals(listOf(1, 2), requests.toList())
            val peer = currentOllama()
            val first = fixture.catalog.snapshot().entries.single { it.storage.id == stale.id }
            // Lost alias cannot cause a request, fallback key, or destructive cleanup.
            slot(first.storage).deleteKey()
            assertTrue(owner.select(first.storage.id))
            owner.refreshOllama(requireNotNull(owner.dashboard().value))
            assertSame(OllamaUsage.StorageFailure, owner.ollamaUsage.value[first.storage.id])
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            assertEquals(listOf(first, peer), fixture.catalog.snapshot().entries)
            assertEncrypted(peer, SECOND)
            assertEquals(listOf(1, 2), requests.toList())
        }
    }

    @Test fun durableSelectionDuringKeyReadRejectsStaleRefreshBeforeDashboardCatchesUp() {
        fixture.prepare(entries = 0)
        val selectionSync = fixture.gate()
        val keyRead = fixture.gate()
        val holdSelection = AtomicBoolean(false)
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") }, beforeDirectorySync = {
            if (holdSelection.compareAndSet(true, false)) selectionSync.pause("successor directory sync")
        })
        fixture.ollamaRead = client::await
        fixture.ollamaKeyRead = { slot -> requireNotNull(slot.read()).also { keyRead.pause("protected key read") } }
        val owner = fixture.start()
        fixture.receipt("durable selection overtakes the held key read") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val first = currentOllama()
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic second", key(SECOND)))
            val second = currentOllama()
            assertTrue(owner.select(first.storage.id))
            val dashboard = owner.dashboard()
            val predecessor = requireNotNull(dashboard.value)
            assertEquals(first.storage.id, predecessor.id)
            val before = owner.ollamaUsage.value
            reply = Reply(200, MONTHLY)
            holdSelection.set(true)
            coroutineScope {
                try {
                    val select = async { owner.select(second.storage.id) }
                    // Enter the off-lane commit before the key read blocks the mutation lane.
                    withContext(Dispatchers.IO) { selectionSync.await("successor sync entered") }
                    val stale = async { owner.refreshOllama(predecessor) }
                    withContext(Dispatchers.IO) { keyRead.await("predecessor key read entered") }
                    selectionSync.release()
                    fixture.catalog.snapshots.first { it.selected == second.storage.id }
                    assertSame(predecessor, dashboard.value)
                    keyRead.release()
                    stale.await()
                    assertTrue(select.await())
                } finally {
                    selectionSync.release()
                    keyRead.release()
                }
            }
            assertEquals(listOf(1, 2), requests.toList())
            assertEquals(before, owner.ollamaUsage.value)
            val current = requireNotNull(dashboard.value)
            assertEquals(second.storage.id, current.id)
            owner.refreshOllama(current)
            assertEquals(listOf(1, 2, 2), requests.toList())
            assertNotEquals(before[second.storage.id], owner.ollamaUsage.value[second.storage.id])
            assertTrue(owner.ollamaUsage.value[second.storage.id] is OllamaUsage.Read)
        }
    }

    @Test fun cancellingVerificationWhileResponseIsHeldDoesNotCreateAnAccountOrSlot() {
        fixture.prepare(entries = 0)
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        fixture.ollamaRead = {
            entered.complete(Unit)
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        val owner = fixture.start()
        fixture.receipt("cancel an in-memory verification") {
            kotlinx.coroutines.coroutineScope {
                val attempt = async { owner.connectOllama("Synthetic cancelled", key(FIRST)) }
                entered.await()
                attempt.cancel()
                cancelled.await()
            }
        }
        assertTrue(fixture.catalog.snapshot().entries.isEmpty())
        assertNull(fixture.catalog.snapshot().candidate)
        assertFalse(File(fixture.directory, "ollama-credentials").exists())
    }

    private fun reopen(install: Boolean = true) {
        fixture.receipt("drain the previous process owner") { fixture.owner.shutdown() }
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") })
        fixture.start()
        if (install) fixture.installActivity()
    }

    private fun key(value: String) = requireNotNull(value.toOllamaKey())
    private fun slot(address: AccountStorage) = OllamaKeySlot(fixture.directory, fixture.context.packageName, address.credentialSlot)
    private fun aliasExists(address: AccountStorage) = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .containsAlias("${fixture.context.packageName}.ollama-credentials.${address.credentialSlot}")

    private fun assertEncrypted(entry: CatalogEntry, expected: String) {
        val address = entry.storage
        val slot = slot(address)
        assertTrue(aliasExists(address))
        assertTrue("Opaque readback must match the addressed bearer", slot.read()?.copyBytes()?.contentEquals(expected.toByteArray()) == true)
        assertFalse("The ciphertext file must not contain the cleartext bearer", File(slot.directory, "key.bin").readBytes()
            .toString(Charsets.ISO_8859_1).contains(expected))
    }

    private fun assertRemoved(address: AccountStorage) {
        assertFalse(aliasExists(address))
        assertFalse(slot(address).directory.exists())
        assertNull(fixture.catalog.entry(address.id))
    }

    private fun assertNoCodexAuthority(entry: CatalogEntry) {
        assertNull(entry.partition)
        assertNull(fixture.owner.runtime(entry.storage.id))
        assertNull(fixture.owner.dashboard().value?.historyContext())
        assertFalse(File(fixture.directory, "usage-history-${entry.storage.id}").exists())
        assertFalse(fixture.keyExists(entry))
    }

    private fun currentOllama() = fixture.catalog.snapshot().let { snapshot ->
        snapshot.entries.single { it.storage.id == snapshot.selected && it.type == AccountType.OLLAMA_CLOUD }
    }
    private fun enterKey(value: String) { compose.onNodeWithTag("ollama-key").performTextReplacement(value) }
    private fun submit(value: String) { enterKey(value); click("add-account-submit") }
    private fun click(tag: String) { compose.onNodeWithTag(tag).performClick() }
    private fun awaitTag(tag: String) { compose.waitUntil(8_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 } }
    private fun status(id: Int) {
        val expected = fixture.context.getString(id)
        compose.waitUntil(8_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("ollama-status").assertTextEquals(expected)
    }
    private fun pick(entry: CatalogEntry) {
        click("account-picker")
        click("account-pick-${entry.storage.id}")
        compose.waitUntil(8_000) { fixture.owner.dashboard().value?.id == entry.storage.id }
    }

    private data class Reply(val status: Int, val body: String = "")

    private companion object {
        const val FIRST = "synthetic-alpha-key-not-for-network"
        const val SECOND = "synthetic-beta-key-not-for-network"
        const val LEGACY = """{"included":{"session":{"remaining_percent":62.5,"resets_at":"2027-01-03T02:10:00Z"}},"purchased":{"balance_usd":0}}"""
        const val MONTHLY = """{"included":{"balance_usd":7.25,"allowance_usd":20,"period":{"from":"2027-01-01T00:00:00Z"}}}"""
    }
}
