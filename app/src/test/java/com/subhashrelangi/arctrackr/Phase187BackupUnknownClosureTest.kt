package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.*
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Phase 1.8 Final Corrective Patch — DEF-187-01 Mandatory 20-Scenario Backup Closure Suite.
 *
 * Proves that pending `type = "Unknown"` Review items export, encrypt, validate, restore (FULL & MERGE),
 * preserve precision/evidence/accounts, block bulk approval, keep confirmed totals untouched, and that
 * non-pending `Unknown` & invalid types remain strictly rejected.
 */
class Phase187BackupUnknownClosureTest {

    private class Harness {
        val expenses = FakeExpenseDao()
        val categories = FakeTransactionCategoryDao()
        val accounts = FakeKnownFinancialAccountDao()
        val rules = FakeUserCategoryRuleDao()
        val aliases = FakeMerchantAliasDao()
        val budgets = FakeBudgetDao()
        val manager = BackupManager(null, expenses, categories, accounts, rules, aliases, budgets)
    }

    private fun pendingUnknown(
        id: Int,
        key: String,
        amount: Double = 300.0,
        accountId: String? = "acc_hdfc_4821",
        suffix: String? = "4821",
        ts: Long = 1798648440000L,
        precision: String = TimestampPrecision.EXPLICIT_DATE_TIME.name
    ) = Expense(
        id = id, amount = amount, merchant = "AmbiguousTxn$id", dateMillis = ts,
        type = "Unknown", notificationKey = key, isPending = true,
        source = "SMS_HISTORY", accountId = accountId, accountSuffix = suffix,
        timestampSource = "CONTENT", timestampPrecision = precision
    )

    private fun confirmedDebit(id: Int, key: String, amount: Double = 500.0) = Expense(
        id = id, amount = amount, merchant = "Swiggy", dateMillis = 1798640000000L,
        type = "Debit", notificationKey = key, isPending = false, source = "SMS_HISTORY",
        accountId = "acc_hdfc_4821", accountSuffix = "4821", categoryId = "food_dining",
        timestampSource = "CONTENT", timestampPrecision = TimestampPrecision.EXPLICIT_DATE_TIME.name
    )

    private suspend fun seedAccount(h: Harness) {
        h.categories.insertAll(BuiltInCategories.ALL)
        h.accounts.insert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4821", InstrumentType.BANK_ACCOUNT).copy(id = "acc_hdfc_4821"))
    }

    @Test
    fun cases01_02_03_04_exportAndFullRestore_singleMultipleAndMixedPendingUnknown() = runBlocking {
        // 1. Single pending Unknown
        val h1 = Harness(); seedAccount(h1)
        h1.expenses.insert(pendingUnknown(1, "sms_u1"))
        val out1 = ByteArrayOutputStream()
        assertTrue(h1.manager.exportFullBackup(out1).isSuccess)

        // 2 & 3. Multiple pending Unknown + mixed confirmed
        val h2 = Harness(); seedAccount(h2)
        h2.expenses.insert(pendingUnknown(1, "sms_u1", 300.0))
        h2.expenses.insert(pendingUnknown(2, "sms_u2", 450.0))
        h2.expenses.insert(confirmedDebit(3, "sms_d1", 500.0))
        val out2 = ByteArrayOutputStream()
        assertTrue(h2.manager.exportFullBackup(out2).isSuccess)

        // 4. Full restore into empty database
        val payload = BackupSerializer.fromJsonString(out2.toByteArray().decodeToString())
        val dst = Harness()
        assertTrue(dst.manager.performImport(payload, ImportMode.FULL_RESTORE).isSuccess)
        val rows = dst.expenses.getAllExpensesList()
        assertEquals(3, rows.size)
        assertEquals(2, rows.count { it.type == "Unknown" && it.isPending })
        assertEquals(1, rows.count { it.type == "Debit" && !it.isPending })
        // 18. Confirmed totals strictly exclude pending Unknown (500.0 only)
        val summary = AnalyticsManager(dst.expenses).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(500.0, summary.totalExpenses, 0.0)
        assertEquals(0.0, summary.totalIncome, 0.0)
        // 20. Excluded from bulk approval
        val pendingIds = rows.filter { it.isPending }.map { it.id }
        assertEquals(0, dst.expenses.approvePendingTransactions(pendingIds))
        assertEquals(2, dst.expenses.getPendingExpensesList().size)
    }

    private fun observation(id: Int, source: String, key: String, time: Long) =
        TransactionEvidence(id, source, key, provider = "HDFC", receivedAt = time, transactionAt = time,
            timestampSource = "CONTENT", status = null, currency = "INR", paymentRail = null,
            referenceId = null, utr = null, rrn = null, upiTransactionId = null, upiId = null,
            bank = "HDFC", cardSuffix = null, parserVersion = 1,
            timestampPrecision = TimestampPrecision.EXPLICIT_DATE_TIME.name)

    @Test
    fun cases05_06_07_mergeRestore_repeatedWithoutDuplicates_andMultipleEvidence() = runBlocking {
        val src = Harness(); seedAccount(src)
        val savedId = src.expenses.insertCaptured(
            pendingUnknown(0, "sms_multi_ev", 750.0),
            observation(0, "SMS_HISTORY", "sms_multi_ev", 1798648440000L)
        ).id
        src.expenses.saveEvidence(observation(savedId, "NOTIFICATION", "notif_multi_ev", 1798648445000L))

        val out = ByteArrayOutputStream()
        assertTrue(src.manager.exportFullBackup(out).isSuccess)
        val payload = BackupSerializer.fromJsonString(out.toByteArray().decodeToString())

        // 5. Merge into populated DB
        val dst = Harness(); seedAccount(dst)
        dst.expenses.insert(confirmedDebit(10, "sms_existing", 250.0))
        assertTrue(dst.manager.performImport(payload, ImportMode.MERGE).isSuccess)
        assertEquals(2, dst.expenses.getAllExpensesList().size)
        val restored = dst.expenses.getAllExpensesList().single { it.type == "Unknown" }
        assertTrue(restored.isPending)
        assertEquals(750.0, restored.amount, 0.0)
        assertEquals(TimestampPrecision.EXPLICIT_DATE_TIME.name, restored.timestampPrecision)
        assertEquals("acc_hdfc_4821", restored.accountId)
        assertEquals(2, dst.expenses.evidenceFor(listOf(restored.id)).size)

        // 6. Repeated merge -> zero duplicates!
        assertTrue(dst.manager.performImport(payload, ImportMode.MERGE).isSuccess)
        assertEquals(2, dst.expenses.getAllExpensesList().size)
    }

    @Test
    fun cases08_09_10_19_resolvedDebitCredit_dismissedTombstone_andManualResolution() = runBlocking {
        val h = Harness(); seedAccount(h)
        val r1 = h.expenses.insert(pendingUnknown(1, "sms_res_d", 300.0)).toInt()
        val r2 = h.expenses.insert(pendingUnknown(2, "sms_res_c", 450.0)).toInt()
        val r3 = h.expenses.insert(pendingUnknown(3, "sms_dis", 600.0)).toInt()

        // 19. Manually resolve r1 -> Debit, r2 -> Credit; 10. Dismiss r3 (tombstone)
        h.expenses.update(h.expenses.getExpenseById(r1)!!.copy(type = "Debit", isPending = false, categoryId = "food_dining"))
        h.expenses.update(h.expenses.getExpenseById(r2)!!.copy(type = "Credit", isPending = false, categoryId = "income"))
        h.expenses.deleteSelfTransferAware(r3)
        assertTrue(h.expenses.isSourceKeyTombstoned("sms_dis"))

        // 8 & 9. Export resolved Debit & Credit cleanly
        val out = ByteArrayOutputStream()
        assertTrue(h.manager.exportFullBackup(out).isSuccess)
        val payload = BackupSerializer.fromJsonString(out.toByteArray().decodeToString())
        assertEquals(1, payload.transactions.count { it.type == "Debit" && !it.isPending })
        assertEquals(1, payload.transactions.count { it.type == "Credit" && !it.isPending })
        assertEquals(0, payload.transactions.count { it.notificationKey == "sms_dis" })
    }

    @Test
    fun cases11_12_13_14_15_validationRejections_legacy_andCorruption() = runBlocking {
        val validAccount = AccountBackupDto.fromAccount(
            KnownFinancialAccount.create("hdfc", "HDFC Bank", "4821", InstrumentType.BANK_ACCOUNT).copy(id = "acc_hdfc_4821")
        )
        fun payloadOf(tx: ExpenseBackupDto, version: Int = 12) = ArcTrackrBackupPayload(
            metadata = BackupMetadata(appVersion = "1.1.1", databaseSchemaVersion = version),
            accounts = listOf(validAccount),
            transactions = listOf(tx)
        )

        // 11. Invalid non-pending Unknown -> MUST REJECT!
        val nonPendingUnknown = ExpenseBackupDto.fromExpense(pendingUnknown(1, "k1").copy(isPending = false))
        assertTrue(BackupValidator.validate(payloadOf(nonPendingUnknown)) is ValidationResult.Failure)

        // 12. Unsupported type -> MUST REJECT!
        val badType = ExpenseBackupDto.fromExpense(pendingUnknown(2, "k2").copy(type = "Crypto", isPending = true))
        assertTrue(BackupValidator.validate(payloadOf(badType)) is ValidationResult.Failure)

        // 13. Legacy pre-v12 backup compatibility (no timestampPrecision/evidence fields)
        val legacyTx = ExpenseBackupDto(id = 3, amount = 200.0, merchant = "LegacyShop", dateMillis = 1798648440000L, type = "Debit", isPending = false, timestampPrecision = null, evidence = null)
        assertTrue(BackupValidator.validate(payloadOf(legacyTx, 11)) is ValidationResult.Success)

        // 14 & 15. Wrong password & corrupted payload
        val encOut = ByteArrayOutputStream()
        val h = Harness(); seedAccount(h); h.expenses.insert(pendingUnknown(1, "k_enc"))
        assertTrue(h.manager.exportEncryptedFullBackup(encOut, "StrongPass#123".toCharArray()).isSuccess)
        val encBytes = encOut.toByteArray()
        assertTrue(h.manager.parsePayload(encBytes.decodeToString(), "WrongPass!".toCharArray()).isFailure)
        val corrupted = encBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertTrue(h.manager.parsePayload(corrupted.decodeToString(), "StrongPass#123".toCharArray()).isFailure)

        // SQLite rollback is exercised in the device test. The fake DAO has no transaction boundary.
        val valid = pendingUnknown(1, "sms_ok")
        for (bad in listOf(valid.copy(type = "unknown"), valid.copy(amount = 0.0),
            valid.copy(amount = Double.NaN), valid.copy(amount = -1.0), valid.copy(amount = Double.POSITIVE_INFINITY),
            valid.copy(merchant = ""), valid.copy(dateMillis = 0), valid.copy(accountId = "orphan"),
            valid.copy(timestampPrecision = "BAD"), valid.copy(accountSuffix = "9999"),
            valid.copy(relationshipType = "REFUND"))) {
            assertTrue(BackupValidator.validate(payloadOf(ExpenseBackupDto.fromExpense(bad))) is ValidationResult.Failure)
        }
        val missingAccount = payloadOf(ExpenseBackupDto.fromExpense(valid)).copy(accounts = emptyList())
        assertTrue(h.manager.performImport(missingAccount, ImportMode.FULL_RESTORE).isFailure)
        assertEquals("k_enc", h.expenses.getAllExpensesList().single().notificationKey)
        val event = observation(1, "SMS_HISTORY", "sms_ok", valid.dateMillis)
        val dto = ExpenseBackupDto.fromExpense(valid)
        for (invalid in listOf(listOf(event, event), listOf(event.copy(expenseId = 2)))) {
            assertTrue(BackupValidator.validate(payloadOf(dto.copy(evidence = invalid))) is ValidationResult.Failure)
        }
        val legacy = payloadOf(legacyTx, 11)
        val dst = Harness()
        dst.manager.performImport(BackupSerializer.fromJsonString(BackupSerializer.toJsonString(legacy)), ImportMode.FULL_RESTORE).getOrThrow()
        assertEquals("UNKNOWN_LEGACY", dst.expenses.getAllExpensesList().single().timestampPrecision)
    }
}
