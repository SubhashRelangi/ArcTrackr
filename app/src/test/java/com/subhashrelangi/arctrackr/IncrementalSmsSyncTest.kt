package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.*
import com.subhashrelangi.arctrackr.settings.InMemoryMonitoringSettingsRepository
import com.subhashrelangi.arctrackr.utils.IgnoreRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class IncrementalSmsSyncTest {
    private val time = 1794639600000L
    private val sms = SmsRecord(17, "VK-HDFCBK",
        "A/c **1234 debited by Rs 500.00 to SWIGGY. UPI Ref 431908123456. Bal Rs 12,450.00", time)
    private val inbox = InMemorySmsReader(records = listOf(sms))
    private val dao = FakeExpenseDao()
    private var checkpoint: SmsCheckpoint? = null
    private var since: Long? = time
    private val seen = mutableListOf<Long>()

    private fun sync(
        save: (SmsCheckpoint) -> Boolean = { checkpoint = it; true },
        process: suspend (SmsRecord) -> Boolean = { seen.add(it.id) }
    ) = IncrementalSmsSync(inbox, { since }, { checkpoint }, save, process)

    private suspend fun ingest(row: SmsRecord): Boolean =
        TransactionPersistenceManager.processSourceEvent(row.toSourceEvent(), dao)
            .none { it is ExpensePersistenceResult.Error }

    @Test
    fun permissionOrOneTimeImportDoesNotAuthorizeBackgroundReads() {
        val repo = InMemoryMonitoringSettingsRepository()
        repo.setInitialSmsImportCompleted(true)
        repo.setInitialOnboardingCompleted(true)
        assertNull(repo.smsSyncStart(true))
        repo.setSmsTrackingEnabled(true)
        assertNotNull(repo.smsSyncStart(true))
        assertNull(repo.smsSyncStart(false))
        repo.setGlobalEnabled(false)
        assertNull(repo.smsSyncStart(true))
        repo.setGlobalEnabled(true)
        repo.setNotificationTrackingEnabled(false)
        assertNotNull(repo.smsSyncStart(true))
        repo.setDemoMode(true)
        assertNull(repo.smsSyncStart(true))
        repo.setDemoMode(false)
        repo.setSetupInProgress(true)
        assertNull(repo.smsSyncStart(true))
        repo.setSetupInProgress(false)
        repo.setSmsTrackingEnabled(false)
        assertNull(repo.smsSyncStart(true))
    }

    @Test
    fun activationBoundsExcludeHistoryFutureAndPausedMessages() = runBlocking {
        inbox.records = listOf(sms.copy(id = 16, dateMillis = time - 1), sms,
            sms.copy(id = 18, dateMillis = time + 10), sms.copy(id = 19, dateMillis = time + 20))
        assertEquals(SyncOutcome.COMPLETE, sync().run(time))
        assertEquals(listOf(17L), seen)
        since = null
        assertEquals(SyncOutcome.STOPPED, sync().run(time + 10))
        since = time + 15
        sync().run(time + 20)
        assertEquals(listOf(17L, 19L), seen)
    }

    @Test
    fun equalTimestampPagesAndDelayedOlderIdSurviveRestart() = runBlocking {
        inbox.records = (2L..206L).reversed().map { sms.copy(id = it) }
        assertEquals(SyncOutcome.COMPLETE, sync().run(time + 60000))
        assertEquals((2L..206L).toList(), seen)
        assertEquals(206L, checkpoint!!.lastId)
        inbox.records += sms.copy(id = 1)
        sync().run(time + 90000)
        assertEquals((2L..206L).toList() + 1L, seen)
        sync().run(time + 400000)
        assertTrue(checkpoint!!.recent.isEmpty())
        assertEquals(206, seen.size)
    }

    @Test
    fun interruptedPageResumesFromLastSuccessfulBatch() = runBlocking {
        inbox.records = (1L..102L).map { sms.copy(id = it, dateMillis = time + it) }
        val interrupted = sync { row -> if (row.id == 101L) false else seen.add(row.id) }
        assertEquals(SyncOutcome.RETRY, interrupted.run(time + 102))
        assertEquals(100L, checkpoint!!.lastId)
        sync().run(time + 102)
        assertEquals((1L..102L).toList(), seen)
    }

    @Test
    fun permissionAndProviderFailuresLeaveProgressUntouched() = runBlocking {
        inbox.hasPermission = false
        assertEquals(SyncOutcome.STOPPED, sync().run(time))
        inbox.hasPermission = true
        inbox.shouldFailWithNullCursor = true
        assertEquals(SyncOutcome.RETRY, sync().run(time))
        assertNull(checkpoint)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun disableDuringPageStopsRemainingRowsAndBlocksCommit() = runBlocking {
        inbox.records += sms.copy(id = 18)
        val interrupted = sync { row ->
            since = null
            val res = TransactionPersistenceManager.processCapturedNotificationAll(
                row.toSourceEvent().toCapturedNotificationInfo(), dao, mayPersist = { since != null }
            )
            assertTrue(res.single() is ExpensePersistenceResult.Rejected)
            seen.add(row.id)
        }
        assertEquals(SyncOutcome.STOPPED, interrupted.run(time))
        assertEquals(listOf(17L), seen)
        assertNull(checkpoint)
        assertEquals(0, dao.getCount())
    }

    @Test
    fun failedWriteAndFailedCheckpointCanBothReplayWithoutDuplication() = runBlocking {
        dao.failOnInsert = true
        assertEquals(SyncOutcome.RETRY, sync(process = ::ingest).run(time))
        assertNull(checkpoint)
        dao.failOnInsert = false
        assertEquals(SyncOutcome.RETRY, sync({ false }, ::ingest).run(time))
        assertNull(checkpoint)
        assertEquals(SyncOutcome.COMPLETE, sync(process = ::ingest).run(time))
        assertEquals("sms_17", dao.getAllExpensesList().single().notificationKey)
        assertEquals(17L, checkpoint!!.lastId)
    }

    @Test
    fun missedBankSmsEnrichesExistingNotificationAndStaysDeleted() = runBlocking {
        val alert = CapturedNotificationInfo("com.google.android.apps.nbu.paisa.user", "pay", time - 1000,
            text = "You paid ₹500 to SWIGGY. UPI Ref 431908123456")
        TransactionPersistenceManager.processCapturedNotification(alert, dao)
        assertEquals(SyncOutcome.COMPLETE, sync(process = ::ingest).run(time))
        val payment = dao.getAllExpensesList().single()
        assertEquals("1234", payment.accountSuffix)
        assertEquals(2, dao.evidenceFor(listOf(payment.id)).size)
        dao.deleteSelfTransferAware(payment.id)
        checkpoint = null
        sync(process = ::ingest).run(time)
        assertEquals(0, dao.getCount())
    }

    @Test
    fun personalPromotionalAndIgnoredSendersCannotCreateExpenses() = runBlocking {
        inbox.records += sms.copy(id = 18, address = "+919876543210")
        inbox.records += sms.copy(id = 19, address = "VK-HDFCBK-P")
        val filtered = sync { row ->
            seen.add(row.id)
            TransactionPersistenceManager.processCapturedNotificationAll(
                row.toSourceEvent().toCapturedNotificationInfo(), dao,
                ignoreRules = listOf(IgnoreRule("custom", "Sender", "Exact match", row.address))
            ).none { it is ExpensePersistenceResult.Error }
        }
        assertEquals(SyncOutcome.COMPLETE, filtered.run(time))
        // EXT-004: numeric/mobile sender (id=18) is no longer silently dropped pre-pipeline;
        // it reaches process() where IgnoreRule blocks it. Only confirmed -P promo (id=19) is skipped.
        assertEquals(listOf(17L, 18L), seen)
        assertEquals(0, dao.getCount())
    }

    @Test
    fun previewIndexPreservesReferenceConflictsAndMatchesAcrossTimeBuckets() {
        val window = TransactionDeduplicator.FINGERPRINT_CORRELATION_WINDOW_MS
        val index = SmsPreviewIndex()
        val candidate = StructuredTransactionCandidate("sms_17", sms.address, window * 5000,
            amount = 500.0, direction = TransactionDirection.DEBIT, referenceId = "123456789012")
        val near = TransactionRecord("near", timestamp = candidate.postTime - 1,
            direction = TransactionDirection.DEBIT, amount = 500.0)
        index.add(near)
        index.add(near.copy(id = "reference", transactionTimestamp = 1L, amount = 600.0,
            referenceId = candidate.referenceId))
        index.add(near.copy(id = "unrelated", amount = 720.0))
        repeat(1000) {
            index.add(near.copy(id = "old-$it", transactionTimestamp = window * it))
        }
        assertEquals(setOf("near", "reference"), index.candidates(candidate).map { it.id }.toSet())
    }

    @Test
    fun manualAndAutomaticImportOfSameRowShareOneLedgerEntry() = runBlocking {
        val manager = HistoricalSmsImportManager(inbox, dao)
        val preview = manager.scan(time, time) as SmsScanResult.Success
        assertEquals(1, preview.newTransactionsCount)
        assertEquals(0, dao.getCount())
        sync(process = ::ingest).run(time)
        val manual = manager.importTransactions(preview) as SmsImportResult.Success
        assertEquals(0, manual.insertedCount)
        assertEquals(1, dao.getCount())
        assertEquals(500.0, dao.getAllExpensesList().single().amount, 0.0)
    }
}
