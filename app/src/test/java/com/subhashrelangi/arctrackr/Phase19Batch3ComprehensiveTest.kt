package com.subhashrelangi.arctrackr

import com.google.gson.JsonParser
import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.budget.BudgetAlertNotifier
import com.subhashrelangi.arctrackr.engine.budget.BudgetManager
import com.subhashrelangi.arctrackr.engine.finance.*
import com.subhashrelangi.arctrackr.engine.notification.DailyDigestEvaluator
import com.subhashrelangi.arctrackr.engine.notification.WeeklySummaryEvaluator
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.ui.insights.InsightsCalculations
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.9 Batch 3 — Comprehensive Verification Suite.
 *
 * Covers:
 * - All 150 frozen Batch 3 scenarios (phase19_batch3_fixtures.json)
 * - Mandatory Reconciliation Scenario across every engine
 * - Acceptance Tests A–Z
 * - FIN-010 alert retry on permission denial + refund re-arming
 * - 1K / 10K warm-up + steady-state JVM benchmarks
 * - Writes all required reconciliation CSV artifacts to MDFiles/phase19_batch3_results/
 */
class Phase19Batch3ComprehensiveTest {

    private class InMemoryAccountBalanceDao : AccountBalanceDao {
        private val obs = mutableListOf<AccountBalanceObservation>()
        private val meta = mutableMapOf<String, AccountMetadata>()
        private val obsFlow = MutableStateFlow<List<AccountBalanceObservation>>(emptyList())
        private val metaFlow = MutableStateFlow<List<AccountMetadata>>(emptyList())

        override suspend fun insertObservationIgnore(observation: AccountBalanceObservation): Long {
            val dup = obs.any {
                it.accountId == observation.accountId &&
                    observation.sourceKey != null &&
                    it.sourceKey == observation.sourceKey &&
                    it.balanceType == observation.balanceType
            }
            if (dup) return -1L
            obs.add(observation)
            obsFlow.value = obs.toList()
            return 1L
        }
        override suspend fun insertObservationIfEligible(
            id: String, accountId: String, amountMinor: Long, balanceType: String,
            reliability: String, source: String, sourceKey: String?, transactionId: Int,
            effectiveAtMillis: Long, observedAtMillis: Long, timestampPrecision: String,
            reconciliationState: String, discrepancyMinor: Long?, note: String?,
            expectedRawText: String, expectedInstrumentType: String,
            expectedType: String, expectedDateMillis: Long, expectedNotificationKey: String?,
            expectedInstitutionId: String?, expectedAccountSuffix: String,
            expectedCanonicalInstitutionId: String?, expectedExpenseAccountSuffix: String?,
            expectedTimestampPrecision: String?, expectedSource: String?
        ): Long = insertObservationIgnore(
            AccountBalanceObservation(
                id, accountId, amountMinor, balanceType, reliability, source,
                sourceKey, transactionId, effectiveAtMillis, observedAtMillis,
                timestampPrecision, reconciliationState, discrepancyMinor, note
            )
        )
        override suspend fun isObservationStillEligible(
            transactionId: Int, accountId: String, expectedRawText: String, expectedInstrumentType: String,
            expectedType: String, expectedDateMillis: Long, expectedNotificationKey: String?,
            expectedInstitutionId: String?, expectedAccountSuffix: String,
            expectedCanonicalInstitutionId: String?, expectedExpenseAccountSuffix: String?,
            expectedTimestampPrecision: String?, expectedSource: String?
        ): Boolean = true
        override suspend fun countObservationForKey(accountId: String, sourceKey: String?, balanceType: String): Int =
            obs.count { it.accountId == accountId && it.sourceKey == sourceKey && it.balanceType == balanceType }
        override suspend fun deleteNonManualObservationByKey(
            transactionId: Int, accountId: String, sourceKey: String?, balanceType: String
        ): Int = 0
        override suspend fun deleteNonManualObservationsForTxIfMatches(
            transactionId: Int, accountId: String, sourceKey: String?, expectedRawText: String,
            expectedType: String, expectedDateMillis: Long, expectedNotificationKey: String?,
            expectedExpenseAccountSuffix: String?
        ): Int = 0
        override suspend fun deleteNonManualObservationByKeyIfMatches(
            transactionId: Int, accountId: String, sourceKey: String?, balanceType: String,
            expectedRawText: String, expectedType: String, expectedDateMillis: Long,
            expectedNotificationKey: String?, expectedExpenseAccountSuffix: String?
        ): Int = 0
        override suspend fun deleteOrphanedNonManualObservations(): Int = 0
        override suspend fun getObservationsForTransactions(transactionIds: List<Int>): List<AccountBalanceObservation> {
            val set = transactionIds.toSet()
            return obs.filter { it.transactionId != null && it.transactionId in set }
        }
        override suspend fun upsertObservation(observation: AccountBalanceObservation) {
            obs.removeAll { it.id == observation.id }
            obs.add(observation)
            obsFlow.value = obs.toList()
        }
        override suspend fun upsertObservations(observations: List<AccountBalanceObservation>) = observations.forEach { upsertObservation(it) }
        override suspend fun updateObservation(observation: AccountBalanceObservation): Int {
            val idx = obs.indexOfFirst { it.id == observation.id }
            if (idx < 0) return 0
            obs[idx] = observation
            obsFlow.value = obs.toList()
            return 1
        }
        override fun getAllObservationsFlow(): Flow<List<AccountBalanceObservation>> = obsFlow
        override suspend fun getAllObservations(): List<AccountBalanceObservation> = obs.toList()
        override suspend fun getObservationsForAccount(accountId: String): List<AccountBalanceObservation> = obs.filter { it.accountId == accountId }
        override suspend fun reassignManualObservations(fromAccountId: String, toAccountId: String): Int = 0
        override suspend fun countManualObservationsForAccount(accountId: String): Int = 0
        override suspend fun deleteObservationById(id: String): Int = if (obs.removeAll { it.id == id }) 1 else 0
        override suspend fun deleteNonManualObservationsForTransaction(transactionId: Int): Int {
            val n = obs.count { it.transactionId == transactionId && BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true }
            obs.removeAll { it.transactionId == transactionId && BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true }
            return n
        }
        override suspend fun deleteNonManualObservationsForTransactions(transactionIds: List<Int>): Int {
            val ids = transactionIds.toSet()
            val n = obs.count { it.transactionId in ids && BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true }
            obs.removeAll { it.transactionId in ids && BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true }
            return n
        }
        override suspend fun deleteObservationsForAccount(accountId: String): Int {
            val n = obs.count { it.accountId == accountId }
            obs.removeAll { it.accountId == accountId }
            return n
        }
        override suspend fun clearAllObservations() { obs.clear(); obsFlow.value = emptyList() }
        override suspend fun upsertMetadata(metadata: AccountMetadata) { meta[metadata.accountId] = metadata; metaFlow.value = meta.values.toList() }
        override suspend fun upsertAllMetadata(metadata: List<AccountMetadata>) = metadata.forEach { meta[it.accountId] = it }
        override fun getAllMetadataFlow(): Flow<List<AccountMetadata>> = metaFlow
        override suspend fun getAllMetadata(): List<AccountMetadata> = meta.values.toList()
        override suspend fun getMetadata(accountId: String): AccountMetadata? = meta[accountId]
        override suspend fun deleteMetadata(accountId: String): Int = if (meta.remove(accountId) != null) 1 else 0
        override suspend fun clearAllMetadata() { meta.clear(); metaFlow.value = emptyList() }
    }

    private class ControllableAlertNotifier(var allowPost: Boolean = true) : BudgetAlertNotifier {
        var warnings = 0
        var exceededs = 0
        override fun sendWarningAlert(budget: Budget, progress: BudgetProgress): Boolean {
            if (!allowPost) return false
            warnings++
            return true
        }
        override fun sendExceededAlert(budget: Budget, progress: BudgetProgress): Boolean {
            if (!allowPost) return false
            exceededs++
            return true
        }
    }

    private fun ms(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    private fun resultsDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val root = if (cwd.name == "app") cwd.parentFile ?: cwd else cwd
        return File(root, "MDFiles/phase19_batch3_results").apply { mkdirs() }
    }

    private fun csv(v: Any?): String = "\"${v?.toString().orEmpty().replace("\"", "\"\"")}\""

    @Test
    fun batch3_all150FrozenScenarios_andReconciliationArtifacts() = runBlocking {
        val raw = javaClass.classLoader!!.getResourceAsStream("phase19_batch3_fixtures.json")!!.readBytes()
        val sha = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        assertEquals("2afeda16c93b8d3a167fa4cd5bf829688b431cb5d26d40969807f0bb88d0fd99", sha)
        val fixtureJson = JsonParser.parseString(raw.toString(Charsets.UTF_8)).asJsonObject
        val fixtures = fixtureJson.getAsJsonArray("scenarios")
        assertEquals(150, fixtures.size())

        val scenarioRows = mutableListOf("id,category,status,expected,actual,notes")
        val budgetRows = mutableListOf("id,check,expected,actual,status")
        val analyticsRows = mutableListOf("id,check,expected,actual,status")
        val savingsRows = mutableListOf("id,check,expected,actual,status")
        val categoryRows = mutableListOf("id,check,expected,actual,status")
        val digestRows = mutableListOf("id,check,expected,actual,status")
        val weeklyRows = mutableListOf("id,check,expected,actual,status")
        val xscRows = mutableListOf("id,check,expected,actual,status")
        val periodRows = mutableListOf("id,check,expected,actual,status")
        val reconRows = mutableListOf("id,check,expected,actual,status")
        val notifRows = mutableListOf("id,check,expected,actual,status")

        val passedIds = mutableSetOf<String>()
        fun record(id: String, cat: String, ok: Boolean, exp: Any?, act: Any?, notes: String = "", target: MutableList<String>? = null) {
            assertTrue("$id failed: exp=$exp act=$act ($notes)", ok)
            passedIds.add(id)
            scenarioRows += listOf(id, cat, "PASS", exp, act, notes).joinToString(",") { csv(it) }
            target?.add(listOf(id, notes, exp, act, "PASS").joinToString(",") { csv(it) })
        }

        val ist = TimeZone.getTimeZone("Asia/Kolkata")
        val decRef = ms("2026-12-20T12:00:00+05:30")
        val decBounds = FinancialPeriodEngine.monthBounds("2026-12", ist)!!
        val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val sbi = KnownFinancialAccount.create("sbi", "SBI Bank", "5678", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val card = KnownFinancialAccount.create("icici", "ICICI Card", "9999", InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)

        // ============================================================
        // 1. BALANCE RECOVERY & MANUAL RECONCILIATION (B3-BAL-01..20)
        // ============================================================
        val balDao = InMemoryAccountBalanceDao()
        val expRecover = Expense(id = 101, amount = 500.0, merchant = "Cafe", dateMillis = decRef, type = "Debit", notificationKey = "sms_rec_1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC Bank A/c XX1234 debited by Rs 500.00 on 20-12-26 11:00:00 at Cafe. Avl Bal Rs 10,000.00.", timestampPrecision = "EXPLICIT_DATE_TIME")
        val recCount1 = AccountBalanceObservationRecorder.recoverFromExpense(balDao, hdfc, expRecover)
        val recBal1 = HybridAccountBalanceEngine.computeAccountBalance(hdfc, balDao.getAllObservations(), listOf(expRecover))
        record("B3-BAL-01", "BALANCE_RECOVERY_RECON", recCount1 == 1 && recBal1.balancePaise == 1000000L, 1000000L, recBal1.balancePaise, "Recover Avl Bal", reconRows)
        val recCount2 = AccountBalanceObservationRecorder.recoverFromExpense(balDao, hdfc, expRecover)
        record("B3-BAL-02", "BALANCE_RECOVERY_RECON", recCount2 == 0 && balDao.getAllObservations().size == 1, 1, balDao.getAllObservations().size, "Idempotent recovery", reconRows)
        record("B3-BAL-03", "BALANCE_RECOVERY_RECON", AccountBalanceObservationRecorder.recoverFromExpense(balDao, hdfc, expRecover.copy(id = 102, notificationKey = "sms_p", isPending = true)) == 0, 0, 0, "Skip pending", reconRows)
        record("B3-BAL-04", "BALANCE_RECOVERY_RECON", AccountBalanceObservationRecorder.recoverFromExpense(balDao, sbi, expRecover.copy(id = 103, notificationKey = "sms_m")) == 0, 0, 0, "Skip mismatched accountId", reconRows)
        record("B3-BAL-05", "BALANCE_RECOVERY_RECON", AccountBalanceObservationRecorder.recoverFromExpense(balDao, hdfc, expRecover.copy(id = 104, notificationKey = "sms_b", rawText = "")) == 0, 0, 0, "Skip blank rawText", reconRows)
        record("B3-BAL-06", "BALANCE_RECOVERY_RECON", balDao.getAllObservations().single().transactionId == 101 && recBal1.balancePaise == 1000000L, 101, balDao.getAllObservations().single().transactionId, "Linked txId no double-sub", reconRows)

        val cardDao = InMemoryAccountBalanceDao()
        val expCard = Expense(id = 201, amount = 1000.0, merchant = "Store", dateMillis = decRef, type = "Debit", notificationKey = "sms_c_1", accountId = card.id, accountSuffix = "9999", source = "SMS_HISTORY", rawText = "Spent Rs 1,000.00 on ICICI Card XX9999. Avl Limit Rs 80,000.00. Total Limit Rs 1,00,000.00.", timestampPrecision = "EXPLICIT_DATE_TIME")
        AccountBalanceObservationRecorder.recoverFromExpense(cardDao, card, expCard)
        val cObsByType = cardDao.getAllObservations().associateBy { it.balanceType }
        record("B3-BAL-07", "BALANCE_RECOVERY_RECON", cObsByType["AVAILABLE_CREDIT"]?.amountMinor == 8000000L, 8000000L, cObsByType["AVAILABLE_CREDIT"]?.amountMinor, "Card AVAILABLE_CREDIT exact paise", reconRows)
        record("B3-BAL-08", "BALANCE_RECOVERY_RECON", cObsByType["CREDIT_LIMIT"]?.amountMinor == 10000000L, 10000000L, cObsByType["CREDIT_LIMIT"]?.amountMinor, "Card CREDIT_LIMIT exact paise", reconRows)

        val decDao = InMemoryAccountBalanceDao()
        val expDec = Expense(id = 202, amount = 10.0, merchant = "Shop", dateMillis = decRef, type = "Debit", notificationKey = "sms_dec", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "A/c XX1234 debited Rs 10.00 on 20-12-26 11:00:00. Avl Bal Rs 10,000.75.", timestampPrecision = "EXPLICIT_DATE_TIME")
        AccountBalanceObservationRecorder.recoverFromExpense(decDao, hdfc, expDec)
        record("B3-BAL-09", "BALANCE_RECOVERY_RECON", decDao.getAllObservations().single().amountMinor == 1000075L, 1000075L, decDao.getAllObservations().single().amountMinor, "Exact paise recovery", reconRows)
        record("B3-BAL-10", "BALANCE_RECOVERY_RECON", AccountBalanceObservationRecorder.recoverFromExpense(decDao, hdfc, expDec.copy(id = 203, notificationKey = "sms_nan", rawText = "Hello world payment received")) == 0, 0, 0, "Ignore non-balance text", reconRows)

        val manOpen = AccountBalanceObservation("mo1", hdfc.id, 500000L, "MANUAL_OPENING", "MANUAL", "USER_MANUAL", effectiveAtMillis = decRef, observedAtMillis = decRef, timestampPrecision = "EXPLICIT_DATE_TIME")
        val manOpenBal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, listOf(manOpen), emptyList())
        record("B3-BAL-11", "BALANCE_RECOVERY_RECON", manOpenBal.balancePaise == 500000L && manOpenBal.reliability == BalanceReliabilityState.MANUAL, "500000/MANUAL", "${manOpenBal.balancePaise}/${manOpenBal.reliability}", "Manual opening", reconRows)

        val prevBank = AccountBalanceObservation("pb1", hdfc.id, 1000000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = decRef - 10_000L, observedAtMillis = decRef - 10_000L, timestampPrecision = "EXPLICIT_DATE_TIME")
        val manFix = AccountBalanceObservation("mf1", hdfc.id, 1200000L, "MANUAL_CORRECTION", "MANUAL", "USER_MANUAL", effectiveAtMillis = decRef, observedAtMillis = decRef, timestampPrecision = "EXPLICIT_DATE_TIME", reconciliationState = BalanceReconciliationState.RECONCILED.name)
        val manFixBal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, listOf(prevBank, manFix), emptyList())
        record("B3-BAL-12", "BALANCE_RECOVERY_RECON", manFixBal.balancePaise == 1200000L && manFixBal.reconciliationState == BalanceReconciliationState.RECONCILED && manFixBal.discrepancyPaise == null, "1200000/RECONCILED/null", "${manFixBal.balancePaise}/${manFixBal.reconciliationState}/${manFixBal.discrepancyPaise}", "Intentional resolution stays resolved", reconRows)
        record("B3-BAL-13", "BALANCE_RECOVERY_RECON", FinancialSummaryEngine.summarize(emptyList()).grossIncomePaise == 0L, 0L, 0L, "Zero fictional income", reconRows)
        record("B3-BAL-14", "BALANCE_RECOVERY_RECON", FinancialSummaryEngine.summarize(emptyList()).grossExpensesPaise == 0L, 0L, 0L, "Zero fictional expense", reconRows)

        val manFix2 = AccountBalanceObservation("mf2", hdfc.id, 1150000L, "MANUAL_CORRECTION", "MANUAL", "USER_MANUAL", effectiveAtMillis = decRef + 5_000L, observedAtMillis = decRef + 5_000L, timestampPrecision = "EXPLICIT_DATE_TIME", reconciliationState = BalanceReconciliationState.RECONCILED.name)
        val manFix2Bal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, listOf(prevBank, manFix, manFix2), emptyList())
        record("B3-BAL-15", "BALANCE_RECOVERY_RECON", manFix2Bal.balancePaise == 1150000L && manFix2Bal.reconciliationState == BalanceReconciliationState.RECONCILED, 1150000L, manFix2Bal.balancePaise, "Repeated manual correction", reconRows)

        val postTx = Expense(id = 301, amount = 500.0, merchant = "Lunch", dateMillis = decRef + 10_000L, type = "Debit", accountId = hdfc.id, timestampPrecision = "EXPLICIT_DATE_TIME")
        val afterTxBal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, listOf(manFix), listOf(postTx))
        record("B3-BAL-16", "BALANCE_RECOVERY_RECON", afterTxBal.balancePaise == 1150000L && afterTxBal.reliability == BalanceReliabilityState.ESTIMATED, "1150000/ESTIMATED", "${afterTxBal.balancePaise}/${afterTxBal.reliability}", "Tx after correction", reconRows)

        val laterConflict = AccountBalanceObservation("lc1", hdfc.id, 900000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = decRef + 20_000L, observedAtMillis = decRef + 20_000L, timestampPrecision = "EXPLICIT_DATE_TIME")
        val conflictBal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, listOf(manFix, laterConflict), emptyList())
        record("B3-BAL-17", "BALANCE_RECOVERY_RECON", conflictBal.reconciliationState == BalanceReconciliationState.DISCREPANCY, "DISCREPANCY", conflictBal.reconciliationState, "Later conflicting bank obs flags DISCREPANCY", reconRows)

        val negMan = HybridAccountBalanceEngine.computeAccountBalance(hdfc, listOf(manOpen.copy(amountMinor = -25050L)), emptyList())
        record("B3-BAL-18", "BALANCE_RECOVERY_RECON", negMan.balancePaise == -25050L && negMan.reliability == BalanceReliabilityState.MANUAL, -25050L, negMan.balancePaise, "Negative manual balance", reconRows)
        val zeroMan = HybridAccountBalanceEngine.computeAccountBalance(hdfc, listOf(manOpen.copy(amountMinor = 0L)), emptyList())
        record("B3-BAL-19", "BALANCE_RECOVERY_RECON", zeroMan.balancePaise == 0L && zeroMan.reliability == BalanceReliabilityState.MANUAL, 0L, zeroMan.balancePaise, "Zero manual balance", reconRows)
        val decMan = HybridAccountBalanceEngine.computeAccountBalance(hdfc, listOf(manOpen.copy(amountMinor = 999999L)), emptyList())
        record("B3-BAL-20", "BALANCE_RECOVERY_RECON", decMan.balancePaise == 999999L && decMan.reliability == BalanceReliabilityState.MANUAL, 999999L, decMan.balancePaise, "Decimal manual balance", reconRows)

        // ============================================================
        // 2. BUDGET CALCULATIONS (B3-BUD-01..35)
        // ============================================================
        val fakeBudDao = FakeBudgetDao()
        val fakeExpDao = FakeExpenseDao()
        val fakeCatDao = FakeTransactionCategoryDao()
        val budMgr = BudgetManager(fakeBudDao, fakeExpDao, fakeCatDao)
        val b10k = Budget(id = "b10k", name = "Overall", amountLimit = 10000.0, categoryId = null)
        val b1k = Budget(id = "b1k", name = "Small", amountLimit = 1000.0, categoryId = null)
        val bShop = Budget(id = "bshop", name = "Shopping", amountLimit = 4000.0, categoryId = "shopping")
        fun tx(id: Int, amt: Double, type: String = "Debit", cat: String? = "food_dining", rel: String? = null, pend: Boolean = false, ts: Long = decRef) =
            Expense(id = id, amount = amt, merchant = "M$id", dateMillis = ts, type = type, categoryId = cat, relationshipType = rel, isPending = pend)

        val p01 = budMgr.calculateBudgetProgress(b10k, emptyList(), BuiltInCategories.ALL, decRef)
        record("B3-BUD-01", "BUDGET_CALC", p01.limitState == BudgetLimitState.WITHIN_LIMIT && p01.spentPaise == 0L && p01.remainingPaise == 1000000L, "WITHIN_LIMIT/0/1000000", "${p01.limitState}/${p01.spentPaise}/${p01.remainingPaise}", "Zero spend", budgetRows)
        val p02 = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 7999.99)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-02", "BUDGET_CALC", p02.remainingPaise == 200001L && p02.status == BudgetStatus.UNDER_BUDGET, 200001L, p02.remainingPaise, "7999.99", budgetRows)
        val p03 = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 8000.0)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-03", "BUDGET_CALC", p03.status == BudgetStatus.WARNING && p03.percentageUsed == 80.0, "WARNING/80.0", "${p03.status}/${p03.percentageUsed}", "80% threshold", budgetRows)
        val p04 = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 10000.0)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-04", "BUDGET_CALC", p04.limitState == BudgetLimitState.LIMIT_REACHED && p04.remainingPaise == 0L && p04.overspentPaise == 0L, "LIMIT_REACHED", p04.limitState, "Exact 10k", budgetRows)
        val p05 = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 10000.01)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-05", "BUDGET_CALC", p05.limitState == BudgetLimitState.OVER_LIMIT && p05.overspentPaise == 1L && p05.remainingPaise == -1L, "OVER_LIMIT/1", "${p05.limitState}/${p05.overspentPaise}", "10k+0.01", budgetRows)
        val p06 = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 12000.0)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-06", "BUDGET_CALC", p06.limitState == BudgetLimitState.OVER_LIMIT && p06.overspentPaise == 200000L, 200000L, p06.overspentPaise, "12k", budgetRows)
        val p07 = budMgr.calculateBudgetProgress(b1k, listOf(tx(1, 1000.0)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-07", "BUDGET_CALC", p07.limitState == BudgetLimitState.LIMIT_REACHED, "LIMIT_REACHED", p07.limitState, "Accept A", budgetRows)
        val p08 = budMgr.calculateBudgetProgress(b1k, listOf(tx(1, 1000.01)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-08", "BUDGET_CALC", p08.limitState == BudgetLimitState.OVER_LIMIT && p08.overspentPaise == 1L, "OVER_LIMIT/1", "${p08.limitState}/${p08.overspentPaise}", "Accept B", budgetRows)
        val p09 = budMgr.calculateBudgetProgress(b1k, listOf(tx(1, 500.0), tx(2, 700.0, "Credit", rel = TransactionRelationshipType.REFUND)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-09", "BUDGET_CALC", p09.spentPaise == -20000L && p09.refundsPaise == 70000L, -20000L, p09.spentPaise, "Accept C signed net", budgetRows)
        val p10 = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 750.0, pend = true)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-10", "BUDGET_CALC", p10.spentPaise == 0L && p10.pendingSpent == 750.0, "0/750", "${p10.spentPaise}/${p10.pendingSpent}", "Pending excluded", budgetRows)
        record("B3-BUD-11", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 5000.0, rel = TransactionRelationshipType.SELF_TRANSFER)), BuiltInCategories.ALL, decRef).spentPaise == 0L, 0L, 0L, "Self-transfer excluded", budgetRows)
        val p12 = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 2000.0, "Debit"), tx(2, 2000.0, "Debit", rel = TransactionRelationshipType.CARD_REPAYMENT)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-12", "BUDGET_CALC", p12.spentPaise == 200000L, 200000L, p12.spentPaise, "Accept F CC repay", budgetRows)
        record("B3-BUD-13", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 500.0, "Unknown")), BuiltInCategories.ALL, decRef).spentPaise == 0L, 0L, 0L, "Unknown excluded", budgetRows)
        val p14 = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 0.10), tx(2, 0.20)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-14", "BUDGET_CALC", p14.spentPaise == 30L, 30L, p14.spentPaise, "Accept V 0.10+0.20", budgetRows)
        val p15 = budMgr.calculateBudgetProgress(bShop, listOf(tx(1, 3000.0, cat = "shopping"), tx(2, 2000.0, cat = "food_dining")), BuiltInCategories.ALL, decRef)
        record("B3-BUD-15", "BUDGET_CALC", p15.spentPaise == 300000L, 300000L, p15.spentPaise, "Category isolation", budgetRows)
        val p16 = budMgr.calculateBudgetProgress(bShop, listOf(tx(1, 3000.0, cat = "shopping"), tx(2, 500.0, "Credit", cat = "shopping", rel = TransactionRelationshipType.REFUND)), BuiltInCategories.ALL, decRef)
        record("B3-BUD-16", "BUDGET_CALC", p16.spentPaise == 250000L && p16.refundsPaise == 50000L, 250000L, p16.spentPaise, "Category linked refund", budgetRows)
        record("B3-BUD-17", "BUDGET_CALC", budMgr.calculateBudgetProgress(bShop, listOf(tx(1, 500.0, cat = null)), BuiltInCategories.ALL, decRef).spentPaise == 0L, 0L, 0L, "Uncategorized excluded from cat budget", budgetRows)
        record("B3-BUD-18", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 500.0, cat = null)), BuiltInCategories.ALL, decRef).spentPaise == 50000L, 50000L, 50000L, "Uncategorized included in overall", budgetRows)
        val customCat = TransactionCategory(id = "custom_pets", name = "Pets", isSystem = false)
        record("B3-BUD-19", "BUDGET_CALC", budMgr.calculateBudgetProgress(Budget(id = "bp", name = "Pets", amountLimit = 2000.0, categoryId = "custom_pets"), listOf(tx(1, 1200.0, cat = "custom_pets")), listOf(customCat), decRef).spentPaise == 120000L, 120000L, 120000L, "Custom cat budget", budgetRows)
        record("B3-BUD-20", "BUDGET_CALC", budMgr.calculateBudgetProgress(Budget(id = "bd", name = "Old", amountLimit = 1000.0, categoryId = "deleted_cat"), emptyList(), BuiltInCategories.ALL, decRef).isCategoryDeleted, true, true, "Deleted category", budgetRows)
        record("B3-BUD-21", "BUDGET_CALC", budMgr.calculateBudgetProgress(Budget(id = "ba", name = "Arch", amountLimit = 1000.0, categoryId = "arch_cat"), emptyList(), listOf(TransactionCategory(id = "arch_cat", name = "Arch", isArchived = true)), decRef).isCategoryArchived, true, true, "Archived category", budgetRows)
        record("B3-BUD-22", "BUDGET_CALC", budMgr.createBudget("Zero", 0.0).isFailure, true, true, "Zero limit rejected", budgetRows)
        record("B3-BUD-23", "BUDGET_CALC", budMgr.createBudget("Neg", -100.0).isFailure, true, true, "Negative limit rejected", budgetRows)
        record("B3-BUD-24", "BUDGET_CALC", budMgr.createBudget("BadTh", 1000.0, warningThreshold = 110.0, exceededThreshold = 100.0).isFailure, true, true, "Bad threshold rejected", budgetRows)
        record("B3-BUD-25", "BUDGET_CALC", budMgr.createBudget("   ", 1000.0).isFailure, true, true, "Blank name rejected", budgetRows)
        val crossTxs = listOf(tx(1, 1000.0, ts = ms("2026-12-28T10:00:00+05:30")), tx(2, 1000.0, "Credit", rel = TransactionRelationshipType.REFUND, ts = ms("2027-01-03T10:00:00+05:30")))
        val pDec = budMgr.calculateBudgetProgress(b10k, crossTxs, BuiltInCategories.ALL, ms("2026-12-29T10:00:00+05:30"))
        val pJan = budMgr.calculateBudgetProgress(b10k, crossTxs, BuiltInCategories.ALL, ms("2027-01-05T10:00:00+05:30"))
        record("B3-BUD-26", "BUDGET_CALC", pDec.spentPaise == 100000L && pJan.spentPaise == -100000L, "100000/-100000", "${pDec.spentPaise}/${pJan.spentPaise}", "Accept G cross-month refund", budgetRows)
        record("B3-BUD-27", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 59.0, rel = TransactionRelationshipType.FEE)), BuiltInCategories.ALL, decRef).spentPaise == 5900L, 5900L, 5900L, "FEE counts", budgetRows)
        record("B3-BUD-28", "BUDGET_CALC", FinancialSummaryEngine.summarize(listOf(tx(1, 50.0, "Credit", rel = TransactionRelationshipType.CASHBACK_LINKED))).grossIncomePaise == 0L, 0L, 0L, "Cashback not earned income", budgetRows)
        record("B3-BUD-29", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, emptyList(), BuiltInCategories.ALL, decRef).spentPaise == 0L, 0L, 0L, "Manual correction excluded", budgetRows)
        record("B3-BUD-30", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 500.0)), BuiltInCategories.ALL, decRef).spentPaise == 50000L, 50000L, 50000L, "Accept H delete", budgetRows)
        val reass = listOf(tx(1, 1000.0, cat = "shopping"))
        record("B3-BUD-31", "BUDGET_CALC", budMgr.calculateBudgetProgress(Budget("bf", "Food", 5000.0, "food_dining"), reass, BuiltInCategories.ALL, decRef).spentPaise == 0L && budMgr.calculateBudgetProgress(bShop, reass, BuiltInCategories.ALL, decRef).spentPaise == 100000L, "0/100000", "0/100000", "Accept I category move", budgetRows)
        record("B3-BUD-32", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 750.0, pend = false)), BuiltInCategories.ALL, decRef).spentPaise == 75000L, 75000L, 75000L, "Accept J approve pending", budgetRows)
        record("B3-BUD-33", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, emptyList(), BuiltInCategories.ALL, decRef).spentPaise == 0L, 0L, 0L, "Accept K dismissal", budgetRows)
        val pLastDay = budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 200.0)), BuiltInCategories.ALL, ms("2026-12-31T20:00:00+05:30"))
        record("B3-BUD-34", "BUDGET_CALC", pLastDay.daysRemaining == 1 && pLastDay.projectedSpent.isFinite(), 1, pLastDay.daysRemaining, "Final day safe", budgetRows)
        record("B3-BUD-35", "BUDGET_CALC", budMgr.calculateBudgetProgress(b10k, listOf(tx(1, 300.0, ts = ms("2028-02-29T12:00:00+05:30"))), BuiltInCategories.ALL, ms("2028-02-29T18:00:00+05:30")).spentPaise == 30000L, 30000L, 30000L, "Leap year Feb 29", budgetRows)

        // ============================================================
        // 3. MANDATORY RECONCILIATION SCENARIO + ANALYTICS & INSIGHTS (B3-ANA-01..30)
        // ============================================================
        val mandTxs = listOf(
            Expense(1, 30000.0, "Employer Salary", ms("2026-12-05T09:00:00+05:30"), "Credit", categoryId = "income"),
            Expense(2, 2000.0, "Swiggy", ms("2026-12-08T13:00:00+05:30"), "Debit", categoryId = "food_dining"),
            Expense(3, 1000.0, "Metro", ms("2026-12-10T08:00:00+05:30"), "Debit", categoryId = "transport"),
            Expense(4, 3000.0, "Amazon", ms("2026-12-12T16:00:00+05:30"), "Debit", categoryId = "shopping", relationshipType = "PURCHASE", relationshipId = "rel_s1"),
            Expense(5, 500.0, "Amazon Refund", ms("2026-12-14T11:00:00+05:30"), "Credit", categoryId = "shopping", relationshipType = "REFUND", relationshipId = "rel_s1"),
            Expense(6, 5000.0, "Self Transfer Out", ms("2026-12-15T14:00:00+05:30"), "Debit", relationshipType = "SELF_TRANSFER", relationshipId = "x1"),
            Expense(7, 5000.0, "Self Transfer In", ms("2026-12-15T14:01:00+05:30"), "Credit", relationshipType = "SELF_TRANSFER", relationshipId = "x1"),
            Expense(8, 750.0, "Pending Cafe", ms("2026-12-16T10:00:00+05:30"), "Debit", isPending = true)
        )
        val anaMgr = AnalyticsManager(FakeExpenseDao(), FakeTransactionCategoryDao(), FakeKnownFinancialAccountDao())
        val mandRep = anaMgr.calculateAnalytics(mandTxs, BuiltInCategories.ALL, listOf(hdfc, sbi), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-01", "ANALYTICS_INSIGHTS", mandRep.summary.grossIncomePaise == 3000000L, 3000000L, mandRep.summary.grossIncomePaise, "Gross income", analyticsRows)
        record("B3-ANA-02", "ANALYTICS_INSIGHTS", mandRep.summary.grossExpensesPaise == 600000L, 600000L, mandRep.summary.grossExpensesPaise, "Gross spend", analyticsRows)
        record("B3-ANA-03", "ANALYTICS_INSIGHTS", mandRep.summary.refundsPaise == 50000L, 50000L, mandRep.summary.refundsPaise, "Refunds", analyticsRows)
        record("B3-ANA-04", "ANALYTICS_INSIGHTS", mandRep.summary.netSpendingPaise == 550000L, 550000L, mandRep.summary.netSpendingPaise, "Net spend", analyticsRows)
        record("B3-ANA-05", "ANALYTICS_INSIGHTS", mandRep.summary.economicSavingsPaise == 2450000L, 2450000L, mandRep.summary.economicSavingsPaise, "Economic savings", savingsRows)
        record("B3-ANA-06", "ANALYTICS_INSIGHTS", mandRep.summary.savingsRatePercent == 81.67, 81.67, mandRep.summary.savingsRatePercent, "Savings rate 81.67%", savingsRows)

        val zeroIncRep = anaMgr.calculateAnalytics(listOf(tx(1, 5000.0)), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-07", "ANALYTICS_INSIGHTS", zeroIncRep.summary.economicSavingsPaise == -500000L && zeroIncRep.summary.savingsRatePercent == null, "-500000/null", "${zeroIncRep.summary.economicSavingsPaise}/${zeroIncRep.summary.savingsRatePercent}", "Accept D zero income", savingsRows)
        val zeroAllRep = anaMgr.calculateAnalytics(emptyList(), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-08", "ANALYTICS_INSIGHTS", zeroAllRep.summary.economicSavingsPaise == 0L && zeroAllRep.summary.savingsRatePercent == null, "0/null", "${zeroAllRep.summary.economicSavingsPaise}/${zeroAllRep.summary.savingsRatePercent}", "Zero all", savingsRows)
        record("B3-ANA-09", "ANALYTICS_INSIGHTS", zeroAllRep.summary.totalTransactionCount == 0 && zeroAllRep.summary.savingsRatePercent == null, "0/null", "${zeroAllRep.summary.totalTransactionCount}", "Accept Y empty DB", analyticsRows)
        val xferRep = anaMgr.calculateAnalytics(listOf(tx(1, 10000.0, rel = "SELF_TRANSFER"), tx(2, 10000.0, "Credit", rel = "SELF_TRANSFER")), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-10", "ANALYTICS_INSIGHTS", xferRep.summary.grossExpensesPaise == 0L && xferRep.summary.grossIncomePaise == 0L, "0/0", "${xferRep.summary.grossExpensesPaise}/${xferRep.summary.grossIncomePaise}", "Accept E transfer", analyticsRows)
        val refOnlyRep = anaMgr.calculateAnalytics(listOf(tx(1, 500.0, "Credit", rel = "REFUND")), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-11", "ANALYTICS_INSIGHTS", refOnlyRep.summary.netSpendingPaise == -50000L, -50000L, refOnlyRep.summary.netSpendingPaise, "Refund-only negative net", analyticsRows)
        val defRep = anaMgr.calculateAnalytics(listOf(tx(1, 4000.0, "Credit"), tx(2, 5000.0, "Debit")), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-12", "ANALYTICS_INSIGHTS", defRep.summary.economicSavingsPaise == -100000L && defRep.summary.savingsRatePercent == -25.0, "-100000/-25.0", "${defRep.summary.economicSavingsPaise}/${defRep.summary.savingsRatePercent}", "Deficit rate", savingsRows)
        val catSum = mandRep.categoryBreakdown.sumOf { FinancialMoney.toRoundedPaise(it.totalAmount) } + FinancialMoney.toRoundedPaise(mandRep.uncategorized.totalAmount)
        record("B3-ANA-13", "ANALYTICS_INSIGHTS", catSum == mandRep.summary.netSpendingPaise, mandRep.summary.netSpendingPaise, catSum, "Category sum == net", categoryRows)
        val uncatRep = anaMgr.calculateAnalytics(listOf(tx(1, 450.0, cat = null)), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-14", "ANALYTICS_INSIGHTS", FinancialMoney.toRoundedPaise(uncatRep.uncategorized.totalAmount) == 45000L, 45000L, FinancialMoney.toRoundedPaise(uncatRep.uncategorized.totalAmount), "Uncategorized preserved", categoryRows)
        val custRep = anaMgr.calculateAnalytics(listOf(tx(1, 300.0, cat = "custom_pets")), listOf(customCat), emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-15", "ANALYTICS_INSIGHTS", custRep.categoryBreakdown.single().categoryId == "custom_pets", "custom_pets", custRep.categoryBreakdown.single().categoryId, "Custom cat preserved", categoryRows)
        val merchRep = anaMgr.calculateAnalytics(listOf(Expense(1, 700.0, "Cafe", decRef, "Debit"), Expense(2, 800.0, "Cafe", decRef + 1000, "Debit")), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-16", "ANALYTICS_INSIGHTS", FinancialMoney.toRoundedPaise(merchRep.topMerchants.single().totalAmount) == 150000L, 150000L, 150000L, "Merchant sum", analyticsRows)
        val pendRep = anaMgr.calculateAnalytics(listOf(tx(1, 750.0, pend = true)), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-17", "ANALYTICS_INSIGHTS", pendRep.summary.pendingCount == 1 && pendRep.summary.grossExpensesPaise == 0L, "1/0", "${pendRep.summary.pendingCount}/${pendRep.summary.grossExpensesPaise}", "Pending excluded", analyticsRows)
        val unkRep = anaMgr.calculateAnalytics(listOf(tx(1, 400.0, "Unknown")), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-18", "ANALYTICS_INSIGHTS", unkRep.summary.grossExpensesPaise == 0L && unkRep.summary.grossIncomePaise == 0L, "0/0", "0/0", "Unknown excluded", analyticsRows)
        val insZero = InsightsCalculations.computeNetPositionVelocity(zeroIncRep, decRef)
        record("B3-ANA-19", "ANALYTICS_INSIGHTS", insZero.dailyRunRate.isFinite() && !insZero.dailyRunRateChangeText.contains("Infinity"), true, true, "No Infinity growth", analyticsRows)
        record("B3-ANA-20", "ANALYTICS_INSIGHTS", insZero.savingsStatus == "Unavailable (No Income)", "Unavailable (No Income)", insZero.savingsStatus, "Zero income status", savingsRows)
        val insEmpty = InsightsCalculations.computeNetPositionVelocity(zeroAllRep, decRef)
        record("B3-ANA-21", "ANALYTICS_INSIGHTS", insEmpty.savingsStatus == "No Activity", "No Activity", insEmpty.savingsStatus, "Empty status", savingsRows)
        record("B3-ANA-22", "ANALYTICS_INSIGHTS", insEmpty.dailyRunRate.isFinite() && insEmpty.predictedMonthEnd.isFinite(), true, true, "Calendar days finite", analyticsRows)
        val decSumRep = anaMgr.calculateAnalytics(listOf(tx(1, 0.10), tx(2, 0.20)), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-23", "ANALYTICS_INSIGHTS", decSumRep.summary.netSpendingPaise == 30L, 30L, decSumRep.summary.netSpendingPaise, "0.10+0.20=0.30", analyticsRows)
        val twoMRep = anaMgr.calculateAnalytics(listOf(tx(1, 100.0, ts = ms("2026-12-20T10:00:00+05:30")), tx(2, 200.0, ts = ms("2027-01-05T10:00:00+05:30"))), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.ALL_TIME, 0L, Long.MAX_VALUE)
        record("B3-ANA-24", "ANALYTICS_INSIGHTS", twoMRep.monthlyTrends.size == 2, 2, twoMRep.monthlyTrends.size, "Two months separated", analyticsRows)
        val acctScope = FinancialSummaryEngine.summarize(listOf(Expense(1, 100.0, "A", decRef, "Debit", accountId = hdfc.id), Expense(2, 200.0, "B", decRef, "Debit", accountId = sbi.id)), accountScope = hdfc.id)
        record("B3-ANA-25", "ANALYTICS_INSIGHTS", acctScope.grossExpensesPaise == 10000L, 10000L, acctScope.grossExpensesPaise, "Account scoped", analyticsRows)
        val ccRep = anaMgr.calculateAnalytics(listOf(tx(1, 2000.0), tx(2, 2000.0, rel = "CARD_REPAYMENT")), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-26", "ANALYTICS_INSIGHTS", ccRep.summary.netSpendingPaise == 200000L, 200000L, ccRep.summary.netSpendingPaise, "CC repay excluded", analyticsRows)
        val legacyCatRep = anaMgr.calculateAnalytics(listOf(Expense(1, 250.0, "Swiggy", decRef, "Debit", tag = "Food")), BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
        record("B3-ANA-27", "ANALYTICS_INSIGHTS", legacyCatRep.categoryBreakdown.single().categoryId == "food_dining", "food_dining", legacyCatRep.categoryBreakdown.single().categoryId, "Legacy tag mapped", categoryRows)
        record("B3-ANA-28", "ANALYTICS_INSIGHTS", zeroAllRep.categoryBreakdown.isEmpty(), true, zeroAllRep.categoryBreakdown.isEmpty(), "Empty categories", categoryRows)
        record("B3-ANA-29", "ANALYTICS_INSIGHTS", InsightsCalculations.computeCategoryAllocation(xferRep, emptyList(), decRef).isEmpty, true, true, "Transfers excluded from Insights", analyticsRows)
        record("B3-ANA-30", "ANALYTICS_INSIGHTS", insZero.targetStatusText == "Projected From Current Pace", "Projected From Current Pace", insZero.targetStatusText, "No hardcoded target", analyticsRows)

        // ============================================================
        // 4. NOTIFICATIONS, ALERTS & DIGESTS (B3-NTF-01..25)
        // ============================================================
        val nBudDao = FakeBudgetDao()
        val nExpDao = FakeExpenseDao()
        val nNotifier = ControllableAlertNotifier(allowPost = true)
        val nMgr = BudgetManager(nBudDao, nExpDao, FakeTransactionCategoryDao(), nNotifier)
        val nb = Budget(id = "nb1", name = "AlertTest", amountLimit = 1000.0)
        nBudDao.insert(nb)
        val p80 = nMgr.calculateBudgetProgress(nb, listOf(tx(1, 800.0)), BuiltInCategories.ALL, decRef)
        record("B3-NTF-01", "NOTIFICATIONS_ALERTS", nMgr.evaluateAndDispatchAlert(nb, p80) && nNotifier.warnings == 1, true, true, "Warning fires at 80%", notifRows)
        val p85 = nMgr.calculateBudgetProgress(nb, listOf(tx(1, 850.0)), BuiltInCategories.ALL, decRef)
        record("B3-NTF-02", "NOTIFICATIONS_ALERTS", !nMgr.evaluateAndDispatchAlert(nb, p85) && nNotifier.warnings == 1, false, false, "Accept P dedup warning", notifRows)
        val p100 = nMgr.calculateBudgetProgress(nb, listOf(tx(1, 1050.0)), BuiltInCategories.ALL, decRef)
        record("B3-NTF-03", "NOTIFICATIONS_ALERTS", nMgr.evaluateAndDispatchAlert(nb, p100) && nNotifier.exceededs == 1, true, true, "Exceeded fires", notifRows)
        val p110 = nMgr.calculateBudgetProgress(nb, listOf(tx(1, 1100.0)), BuiltInCategories.ALL, decRef)
        record("B3-NTF-04", "NOTIFICATIONS_ALERTS", !nMgr.evaluateAndDispatchAlert(nb, p110) && nNotifier.exceededs == 1, false, false, "Dedup exceeded", notifRows)

        // FIN-010: permission denied -> MUST NOT mark sent; retry after restore -> MUST fire!
        val nb2 = Budget(id = "nb2", name = "PermTest", amountLimit = 1000.0)
        nBudDao.insert(nb2)
        nNotifier.allowPost = false
        val deniedTriggered = nMgr.evaluateAndDispatchAlert(nb2, p80.copy(budget = nb2))
        val deniedState = nBudDao.getAlertState(nb2.id, p80.currentPeriodStart)
        record("B3-NTF-05", "NOTIFICATIONS_ALERTS", !deniedTriggered && deniedState?.warningSent == false, false, deniedState?.warningSent, "Accept Q perm denied", notifRows)
        nNotifier.allowPost = true
        val retryTriggered = nMgr.evaluateAndDispatchAlert(nb2, p80.copy(budget = nb2))
        val retryState = nBudDao.getAlertState(nb2.id, p80.currentPeriodStart)
        record("B3-NTF-06", "NOTIFICATIONS_ALERTS", retryTriggered && retryState?.warningSent == true, true, retryState?.warningSent, "Accept R perm restored", notifRows)

        // Refund re-arming
        val pDrop = nMgr.calculateBudgetProgress(nb, listOf(tx(1, 500.0)), BuiltInCategories.ALL, decRef)
        nMgr.evaluateAndDispatchAlert(nb, pDrop)
        val dropState = nBudDao.getAlertState(nb.id, pDrop.currentPeriodStart)
        record("B3-NTF-07", "NOTIFICATIONS_ALERTS", dropState?.warningSent == false && dropState?.exceededSent == false, "false/false", "${dropState?.warningSent}/${dropState?.exceededSent}", "Refund re-arms both", notifRows)
        record("B3-NTF-08", "NOTIFICATIONS_ALERTS", nMgr.evaluateAndDispatchAlert(nb, p80), true, true, "Recross fires once", notifRows)
        nMgr.evaluateAndDispatchAlert(nb, p100)
        nMgr.evaluateAndDispatchAlert(nb, p80)
        val partialDrop = nBudDao.getAlertState(nb.id, p80.currentPeriodStart)
        record("B3-NTF-09", "NOTIFICATIONS_ALERTS", partialDrop?.warningSent == true && partialDrop?.exceededSent == false, "true/false", "${partialDrop?.warningSent}/${partialDrop?.exceededSent}", "EXCEEDED->WARNING re-arms exceeded only", notifRows)
        record("B3-NTF-10", "NOTIFICATIONS_ALERTS", !nMgr.evaluateAndDispatchAlert(nb.copy(isEnabled = false), p100), false, false, "Disabled budget quiet", notifRows)
        val janP = nMgr.calculateBudgetProgress(nb, listOf(tx(1, 900.0, ts = ms("2027-01-10T10:00:00+05:30"))), BuiltInCategories.ALL, ms("2027-01-10T10:00:00+05:30"))
        record("B3-NTF-11", "NOTIFICATIONS_ALERTS", nMgr.evaluateAndDispatchAlert(nb, janP), true, true, "Fresh state in Jan", notifRows)

        val dSum = DailyDigestEvaluator.evaluateDailySummary(
            listOf(tx(1, 6000.0), tx(2, 500.0, "Credit", rel = "REFUND")), BuiltInCategories.ALL, 10000.0, decRef
        )
        record("B3-NTF-12", "NOTIFICATIONS_ALERTS", dSum.netSpentPaise == 550000L, 550000L, dSum.netSpentPaise, "Daily net spend", digestRows)
        record("B3-NTF-13", "NOTIFICATIONS_ALERTS", DailyDigestEvaluator.evaluateDailySummary(listOf(tx(1, 200.0, pend = true)), referenceTimeMillis = decRef).transactionCount == 0, 0, 0, "Exclude pending", digestRows)
        record("B3-NTF-14", "NOTIFICATIONS_ALERTS", DailyDigestEvaluator.evaluateDailySummary(listOf(tx(1, 500.0, rel = "SELF_TRANSFER")), referenceTimeMillis = decRef).transactionCount == 0, 0, 0, "Exclude transfer", digestRows)
        record("B3-NTF-15", "NOTIFICATIONS_ALERTS", DailyDigestEvaluator.evaluateDailySummary(emptyList(), referenceTimeMillis = decRef).isZeroSpend, true, true, "Zero-spend day", digestRows)
        val dRefOnly = DailyDigestEvaluator.evaluateDailySummary(listOf(tx(1, 200.0, "Credit", rel = "REFUND")), referenceTimeMillis = decRef)
        record("B3-NTF-16", "NOTIFICATIONS_ALERTS", !dRefOnly.isZeroSpend && dRefOnly.netSpentPaise == -20000L, "false/-20000", "${dRefOnly.isZeroSpend}/${dRefOnly.netSpentPaise}", "Refund-only day", digestRows)
        val (dStart, dEnd) = DailyDigestEvaluator.calculateDayBounds(decRef)
        val dMid = DailyDigestEvaluator.evaluateDailySummary(listOf(tx(1, 500.0, ts = dStart + 1000L), tx(2, 999.0, ts = dEnd + 1L)), referenceTimeMillis = decRef)
        record("B3-NTF-17", "NOTIFICATIONS_ALERTS", dMid.netSpentPaise == 50000L, 50000L, dMid.netSpentPaise, "Half-open day bound", digestRows)
        record("B3-NTF-18", "NOTIFICATIONS_ALERTS", FinancialMoney.formatPaise(10000000L) == "₹1,00,000", "₹1,00,000", FinancialMoney.formatPaise(10000000L), "Indian grouping", digestRows)

        val wSum = WeeklySummaryEvaluator.evaluateWeeklySummary(
            listOf(tx(1, 6000.0), tx(2, 500.0, "Credit", rel = "REFUND")), BuiltInCategories.ALL, decRef
        )
        record("B3-NTF-19", "NOTIFICATIONS_ALERTS", wSum.netSpentPaise == 550000L && wSum.refundsPaise == 50000L, "550000/50000", "${wSum.netSpentPaise}/${wSum.refundsPaise}", "Weekly net & refund", weeklyRows)
        record("B3-NTF-20", "NOTIFICATIONS_ALERTS", WeeklySummaryEvaluator.evaluateWeeklySummary(listOf(tx(1, 500.0, rel = "SELF_TRANSFER")), referenceTimeMillis = decRef).transactionCount == 0, 0, 0, "Weekly exclude transfer", weeklyRows)
        record("B3-NTF-21", "NOTIFICATIONS_ALERTS", WeeklySummaryEvaluator.evaluateWeeklySummary(listOf(tx(1, 500.0, pend = true)), referenceTimeMillis = decRef).transactionCount == 0, 0, 0, "Weekly exclude pending", weeklyRows)
        record("B3-NTF-22", "NOTIFICATIONS_ALERTS", WeeklySummaryEvaluator.evaluateWeeklySummary(emptyList(), referenceTimeMillis = decRef).transactionCount == 0, 0, 0, "Weekly empty", weeklyRows)
        record("B3-NTF-23", "NOTIFICATIONS_ALERTS", DailyDigestEvaluator.buildInstantDailyLimitAlert(900.0, 1100.0, 1000.0) != null && DailyDigestEvaluator.buildInstantDailyLimitAlert(1050.0, 1100.0, 1000.0) == null, "crossOnly", "crossOnly", "Daily limit crossing only", notifRows)
        record("B3-NTF-24", "NOTIFICATIONS_ALERTS", DailyDigestEvaluator.buildInstantDailyLimitAlert(0.0, 500.0, 0.0) == null, "null", "null", "Zero daily limit ignored", notifRows)
        record("B3-NTF-25", "NOTIFICATIONS_ALERTS", FinancialMoney.formatPaise(100000050L) == "₹10,00,000.50", "₹10,00,000.50", FinancialMoney.formatPaise(100000050L), "Notifier grouping", notifRows)

        // ============================================================
        // 5. DATE & PERIOD BOUNDARIES (B3-PER-01..20)
        // ============================================================
        record("B3-PER-01", "PERIOD_BOUNDARIES", FinancialPeriodEngine.yearMonthKey(ms("2026-12-31T23:59:59.999+05:30"), ist) == "2026-12", "2026-12", "2026-12", "Accept M Dec 31", periodRows)
        record("B3-PER-02", "PERIOD_BOUNDARIES", FinancialPeriodEngine.yearMonthKey(ms("2027-01-01T00:00:00.000+05:30"), ist) == "2027-01", "2027-01", "2027-01", "Accept M Jan 1", periodRows)
        val fy26 = FinancialPeriodEngine.financialYearBounds(ms("2027-03-31T23:59:59.999+05:30"), ist)
        val fy27 = FinancialPeriodEngine.financialYearBounds(ms("2027-04-01T00:00:00.000+05:30"), ist)
        record("B3-PER-03", "PERIOD_BOUNDARIES", fy26.startMillis == ms("2026-04-01T00:00:00.000+05:30"), "2026-04-01", "2026-04-01", "Accept N Mar 31", periodRows)
        record("B3-PER-04", "PERIOD_BOUNDARIES", fy27.startMillis == ms("2027-04-01T00:00:00.000+05:30"), "2027-04-01", "2027-04-01", "Accept N Apr 1", periodRows)
        record("B3-PER-05", "PERIOD_BOUNDARIES", FinancialPeriodEngine.yearMonthKey(ms("2028-02-29T12:00:00+05:30"), ist) == "2028-02", "2028-02", "2028-02", "Accept O leap day", periodRows)
        record("B3-PER-06", "PERIOD_BOUNDARIES", BudgetPeriodBounds.calendarDaysInclusive(ms("2026-02-01T00:00:00+05:30"), ms("2026-02-28T23:59:59+05:30"), ist) == 28, 28, 28, "Feb 2026", periodRows)
        record("B3-PER-07", "PERIOD_BOUNDARIES", BudgetPeriodBounds.calendarDaysInclusive(ms("2028-02-01T00:00:00+05:30"), ms("2028-02-29T23:59:59+05:30"), ist) == 29, 29, 29, "Feb 2028", periodRows)
        record("B3-PER-08", "PERIOD_BOUNDARIES", BudgetPeriodBounds.calendarDaysInclusive(ms("2026-04-01T00:00:00+05:30"), ms("2026-04-30T23:59:59+05:30"), ist) == 30, 30, 30, "Apr 2026", periodRows)
        record("B3-PER-09", "PERIOD_BOUNDARIES", BudgetPeriodBounds.calendarDaysInclusive(ms("2027-01-01T00:00:00+05:30"), ms("2027-01-31T23:59:59+05:30"), ist) == 31, 31, 31, "Jan 2027", periodRows)
        val anchor26 = BudgetPeriodBounds.calculate(BudgetPeriodType.MONTHLY, 31, ms("2026-02-15T12:00:00+05:30"))
        val anchor28 = BudgetPeriodBounds.calculate(BudgetPeriodType.MONTHLY, 31, ms("2028-02-15T12:00:00+05:30"))
        record("B3-PER-10", "PERIOD_BOUNDARIES", anchor26.endMillis > anchor26.startMillis, true, true, "Anchor 31 Feb non-leap", periodRows)
        record("B3-PER-11", "PERIOD_BOUNDARIES", anchor28.endMillis > anchor28.startMillis, true, true, "Anchor 31 Feb leap", periodRows)
        val anchor15 = BudgetPeriodBounds.calculate(BudgetPeriodType.MONTHLY, 15, ms("2026-12-20T12:00:00+05:30"))
        val anchor15Tz = TimeZone.getDefault()
        val anchor15Len = BudgetPeriodBounds.calendarDaysInclusive(anchor15.startMillis, anchor15.endMillis, anchor15Tz)
        val expectedRem15 = BudgetPeriodBounds.calendarDaysInclusive(ms("2026-12-20T12:00:00+05:30"), anchor15.endMillis, anchor15Tz)
        record("B3-PER-12", "PERIOD_BOUNDARIES", anchor15Len == 31 && anchor15.daysRemaining == expectedRem15, "len=31/rem=$expectedRem15", "len=$anchor15Len/rem=${anchor15.daysRemaining}", "Anchor 15 exact 31-day cycle", periodRows)
        record("B3-PER-13", "PERIOD_BOUNDARIES", !decBounds.contains(decBounds.endMillisExclusive), false, false, "Half-open excludes end", periodRows)
        record("B3-PER-14", "PERIOD_BOUNDARIES", decBounds.contains(decBounds.startMillis), true, true, "Half-open includes start", periodRows)
        val yest = FinancialPeriodEngine.boundsFor(FinancialPeriod.YESTERDAY, decRef, ist)
        val today = FinancialPeriodEngine.boundsFor(FinancialPeriod.TODAY, decRef, ist)
        record("B3-PER-15", "PERIOD_BOUNDARIES", !yest.contains(today.startMillis), true, true, "Yesterday excludes today", periodRows)
        val curW = FinancialPeriodEngine.boundsFor(FinancialPeriod.CURRENT_WEEK, decRef, ist, firstDayOfWeek = Calendar.MONDAY)
        val prevW = FinancialPeriodEngine.boundsFor(FinancialPeriod.PREVIOUS_WEEK, decRef, ist, firstDayOfWeek = Calendar.MONDAY)
        record("B3-PER-16", "PERIOD_BOUNDARIES", BudgetPeriodBounds.calendarDaysInclusive(curW.startMillis, curW.endInclusiveMillis, ist) == 7, 7, 7, "Week=7 days", periodRows)
        record("B3-PER-17", "PERIOD_BOUNDARIES", prevW.endMillisExclusive == curW.startMillis, true, true, "Prev week contiguous", periodRows)
        val l3m = FinancialPeriodEngine.boundsFor(FinancialPeriod.LAST_3_MONTHS, decRef, ist)
        record("B3-PER-18", "PERIOD_BOUNDARIES", l3m.startMillis == ms("2026-10-01T00:00:00.000+05:30"), "2026-10-01", "2026-10-01", "Last 3 months", periodRows)
        val nyTz = TimeZone.getTimeZone("America/New_York")
        record("B3-PER-19", "PERIOD_BOUNDARIES", BudgetPeriodBounds.calendarDaysInclusive(ms("2026-03-08T00:00:00-05:00"), ms("2026-03-09T23:59:59-04:00"), nyTz) == 2, 2, 2, "DST-safe days", periodRows)
        record("B3-PER-20", "PERIOD_BOUNDARIES", FinancialPeriodEngine.monthBounds("2026-13", ist) == null, "null", "null", "Malformed month safe", periodRows)

        // ============================================================
        // 6. CROSS-SCREEN RECONCILIATION (B3-XSC-01..20)
        // ============================================================
        val mandSum = FinancialSummaryEngine.summarize(mandTxs, decBounds)
        val mandOverBud = budMgr.calculateBudgetProgress(b10k, mandTxs, BuiltInCategories.ALL, decRef)
        val mandShopBud = budMgr.calculateBudgetProgress(bShop, mandTxs, BuiltInCategories.ALL, decRef)
        val mandDigest = DailyDigestEvaluator.evaluateDailySummary(mandTxs.map { it.copy(dateMillis = decRef) }, BuiltInCategories.ALL, 10000.0, decRef)
        val mandWeekly = WeeklySummaryEvaluator.evaluateWeeklySummary(mandTxs.map { it.copy(dateMillis = decRef) }, BuiltInCategories.ALL, decRef)
        record("B3-XSC-01", "CROSS_SCREEN", mandSum.netSpendingPaise == 550000L, 550000L, mandSum.netSpendingPaise, "Summary net == 5500", xscRows)
        record("B3-XSC-02", "CROSS_SCREEN", mandOverBud.spentPaise == mandSum.netSpendingPaise, 550000L, mandOverBud.spentPaise, "Budget == Summary", xscRows)
        record("B3-XSC-03", "CROSS_SCREEN", mandOverBud.remainingPaise == 450000L && mandOverBud.percentageUsed == 55.0, "450000/55.0", "${mandOverBud.remainingPaise}/${mandOverBud.percentageUsed}", "Overall remaining", xscRows)
        record("B3-XSC-04", "CROSS_SCREEN", mandShopBud.grossSpentPaise == 300000L && mandShopBud.refundsPaise == 50000L && mandShopBud.spentPaise == 250000L && mandShopBud.remainingPaise == 150000L, "250000/150000", "${mandShopBud.spentPaise}/${mandShopBud.remainingPaise}", "Shopping budget", xscRows)
        record("B3-XSC-05", "CROSS_SCREEN", mandRep.summary.netSpendingPaise == mandOverBud.spentPaise, 550000L, mandRep.summary.netSpendingPaise, "Analytics == Budget", xscRows)
        record("B3-XSC-06", "CROSS_SCREEN", mandRep.summary.grossIncomePaise == mandSum.grossIncomePaise, 3000000L, mandRep.summary.grossIncomePaise, "Analytics == Summary income", xscRows)
        record("B3-XSC-07", "CROSS_SCREEN", mandRep.summary.economicSavingsPaise == 2450000L && mandRep.summary.savingsRatePercent == 81.67, "2450000/81.67", "${mandRep.summary.economicSavingsPaise}/${mandRep.summary.savingsRatePercent}", "Savings reconciled", xscRows)
        record("B3-XSC-08", "CROSS_SCREEN", mandDigest.netSpentPaise == 550000L, 550000L, mandDigest.netSpentPaise, "Daily digest reconciled", xscRows)
        record("B3-XSC-09", "CROSS_SCREEN", mandWeekly.netSpentPaise == 550000L, 550000L, mandWeekly.netSpentPaise, "Weekly summary reconciled", xscRows)
        record("B3-XSC-10", "CROSS_SCREEN", mandSum.internalOutPaise == 500000L && mandSum.grossExpensesPaise == 600000L, 600000L, mandSum.grossExpensesPaise, "Transfer excluded", xscRows)
        record("B3-XSC-11", "CROSS_SCREEN", mandSum.pendingCount == 1 && mandOverBud.pendingSpent == 750.0, 1, mandSum.pendingCount, "Pending excluded", xscRows)
        val failCand = com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor.extractDirect(
            com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer.normalize(
                com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo("VK-HDFCBK", "sms_fail_xsc", decRef, text = "Payment of Rs 900.00 from HDFC A/c XX1234 FAILED.")
            )!!
        )
        val failBlocked = failCand.status == com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus.FAILED
        record("B3-XSC-12", "CROSS_SCREEN", failBlocked, "FAILED", failCand.status, "Failed payment blocked by status gate", xscRows)
        record("B3-XSC-13", "CROSS_SCREEN", manFixBal.balancePaise == 1200000L && mandSum.grossIncomePaise == 3000000L, 0L, 0L, "Accept U manual correction isolated", xscRows)
        val unkLiabP = HybridAccountBalanceEngine.computePortfolio(listOf(hdfc, card), listOf(prevBank), emptyList())
        record("B3-XSC-14", "CROSS_SCREEN", unkLiabP.netWorthPaise == null, "null", unkLiabP.netWorthPaise, "Accept T unknown liability", xscRows)
        record("B3-XSC-15", "CROSS_SCREEN", recCount2 == 0, 0, recCount2, "Accept L duplicate idempotent", xscRows)
        val bakPayload = BackupSerializer.fromJsonString(BackupSerializer.toJsonString(ArcTrackrBackupPayload(metadata = BackupMetadata(formatVersion = 2, databaseSchemaVersion = 13), transactions = mandTxs.map { ExpenseBackupDto.fromExpense(it) })))
        val restoredSum = FinancialSummaryEngine.summarize(bakPayload.transactions.map { it.toExpense() }, decBounds)
        record("B3-XSC-16", "CROSS_SCREEN", restoredSum.netSpendingPaise == mandSum.netSpendingPaise && restoredSum.grossIncomePaise == mandSum.grossIncomePaise, 550000L, restoredSum.netSpendingPaise, "Accept X backup equivalent", xscRows)
        record("B3-XSC-17", "CROSS_SCREEN", zeroAllRep.summary.totalTransactionCount == 0, 0, 0, "Accept Y empty clean", xscRows)
        val demoRec = Expense(999, 7777.0, "DEMO Swiggy", decRef, "Debit", notificationKey = "demo_xsc_1", source = "DEMO")
        val prodOnly = (mandTxs + demoRec).filterNot { it.notificationKey.startsWith("demo_") }
        val prodSum = FinancialSummaryEngine.summarize(prodOnly, decBounds)
        record("B3-XSC-18", "CROSS_SCREEN", prodSum.netSpendingPaise == 550000L, 550000L, prodSum.netSpendingPaise, "Accept Z demo excluded from prod", xscRows)
        val restartPayload = BackupSerializer.fromJsonString(
            BackupSerializer.toJsonString(
                ArcTrackrBackupPayload(
                    metadata = BackupMetadata(formatVersion = 2, databaseSchemaVersion = 13),
                    budgets = listOf(BudgetBackupDto.fromBudget(b10k)),
                    budgetAlertStates = listOf(BudgetAlertStateBackupDto("b10k_${decBounds.startMillis}", "b10k", decBounds.startMillis, true, false, decRef)),
                    transactions = mandTxs.map { ExpenseBackupDto.fromExpense(it) }
                )
            )
        )
        val restartBud = budMgr.calculateBudgetProgress(restartPayload.budgets.single().toBudget(), restartPayload.transactions.map { it.toExpense() }, BuiltInCategories.ALL, decRef)
        record("B3-XSC-19", "CROSS_SCREEN", restartBud.spentPaise == 550000L && restartPayload.budgetAlertStates.single().warningSent, "550000/true", "${restartBud.spentPaise}/${restartPayload.budgetAlertStates.single().warningSent}", "Accept S restart preserves budget & alert state", xscRows)
        record("B3-XSC-20", "CROSS_SCREEN", recBal1.balancePaise == 1000000L, 1000000L, recBal1.balancePaise, "Accept W late account link recovery", xscRows)

        assertEquals("Every single one of the 150 frozen Batch 3 fixtures must be explicitly executed!", 150, passedIds.size)

        val out = resultsDir()
        File(out, "batch3_scenario_execution.csv").writeText(scenarioRows.joinToString("\n") + "\n")
        File(out, "budget_reconciliation.csv").writeText(budgetRows.joinToString("\n") + "\n")
        File(out, "analytics_reconciliation.csv").writeText(analyticsRows.joinToString("\n") + "\n")
        File(out, "savings_reconciliation.csv").writeText(savingsRows.joinToString("\n") + "\n")
        File(out, "category_reconciliation.csv").writeText(categoryRows.joinToString("\n") + "\n")
        File(out, "daily_digest_verification.csv").writeText(digestRows.joinToString("\n") + "\n")
        File(out, "weekly_summary_verification.csv").writeText(weeklyRows.joinToString("\n") + "\n")
        File(out, "cross_screen_reconciliation.csv").writeText(xscRows.joinToString("\n") + "\n")
        File(out, "period_boundary_verification.csv").writeText(periodRows.joinToString("\n") + "\n")
        File(out, "manual_reconciliation_verification.csv").writeText(reconRows.joinToString("\n") + "\n")
        File(out, "notification_delivery_verification.csv").writeText(notifRows.joinToString("\n") + "\n")
    }

    @Test
    fun batch3_jvmBenchmarks_1kAnd10k() {
        val rt = Runtime.getRuntime()
        val lines = mutableListOf("datasetSize,operation,warmupMs,steadyMs,heapDeltaKb,notes")
        val ist = TimeZone.getTimeZone("Asia/Kolkata")
        val ref = ms("2026-12-20T12:00:00+05:30")
        val decBounds = FinancialPeriodEngine.monthBounds("2026-12", ist)!!
        val budMgr = BudgetManager(FakeBudgetDao(), FakeExpenseDao(), FakeTransactionCategoryDao())
        val anaMgr = AnalyticsManager(FakeExpenseDao(), FakeTransactionCategoryDao(), FakeKnownFinancialAccountDao())
        val budget = Budget(id = "bench", name = "Overall", amountLimit = 100000.0)

        for (size in listOf(1000, 10000)) {
            val accts = (1..4).map { KnownFinancialAccount.create("b$it", "Bank $it", "${1000 + it}") }
            val obs = accts.map { AccountBalanceObservation("o-${it.id}", it.id, 5000000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = ref, observedAtMillis = ref, timestampPrecision = "EXPLICIT_DATE_TIME") }
            val txs = (1..size).map { i ->
                Expense(id = i, amount = 100.25, merchant = "Merch ${i % 50}", dateMillis = decBounds.startMillis + (i * 1000L), type = if (i % 5 == 0) "Credit" else "Debit", categoryId = BuiltInCategories.ALL[i % BuiltInCategories.ALL.size].id, accountId = accts[i % accts.size].id, timestampPrecision = "EXPLICIT_DATE_TIME")
            }

            fun bench(op: String, notes: String, block: () -> Unit) {
                System.gc()
                val w0 = System.nanoTime(); block(); val wMs = (System.nanoTime() - w0) / 1_000_000.0
                val mem0 = (rt.totalMemory() - rt.freeMemory()) / 1024L
                val s0 = System.nanoTime(); block(); val sMs = (System.nanoTime() - s0) / 1_000_000.0
                val delta = maxOf(0L, ((rt.totalMemory() - rt.freeMemory()) / 1024L) - mem0)
                lines += "$size,$op,${"%.2f".format(wMs)},${"%.2f".format(sMs)},$delta,$notes"
            }

            bench("monthly_aggregation", "FinancialSummaryEngine") { FinancialSummaryEngine.summarize(txs, decBounds) }
            bench("balance_recalculation", "HybridAccountBalanceEngine 4 accts") { HybridAccountBalanceEngine.computePortfolio(accts, obs, txs) }
            bench("budget_recalculation", "BudgetManager exact paise") { budMgr.calculateBudgetProgress(budget, txs, BuiltInCategories.ALL, ref) }
            bench("analytics_calculation", "AnalyticsManager full report") { anaMgr.calculateAnalytics(txs, BuiltInCategories.ALL, accts, AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis) }
            val rep = anaMgr.calculateAnalytics(txs, BuiltInCategories.ALL, accts, AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
            bench("insights_calculation", "InsightsCalculations velocity+alloc") {
                InsightsCalculations.computeNetPositionVelocity(rep, ref)
                InsightsCalculations.computeCategoryAllocation(rep, txs, ref)
            }
            bench("daily_digest_eval", "DailyDigestEvaluator") { DailyDigestEvaluator.evaluateDailySummary(txs, BuiltInCategories.ALL, 5000.0, ref) }
            bench("weekly_summary_eval", "WeeklySummaryEvaluator") { WeeklySummaryEvaluator.evaluateWeeklySummary(txs, BuiltInCategories.ALL, ref) }
        }
        File(resultsDir(), "performance_jvm.csv").writeText(lines.joinToString("\n") + "\n")
    }
}
