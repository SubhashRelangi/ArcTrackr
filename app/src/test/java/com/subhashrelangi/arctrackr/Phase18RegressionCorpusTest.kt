package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.SecondaryAmountType
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionAnalysis
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionValidator
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.8.1 — Reusable English-first Synthetic Transaction Regression Corpus (320 scenarios).
 *
 * Covers:
 * - All 150 scenarios from Section 14 of MDFiles/ARCMIND_PHASE_18_EXTRACTION_FORENSIC_AUDIT.md
 * - 130 independently designed expanded scenarios (all Indian banking categories)
 * - 40 held-out wording variations
 *
 * Fixed clock, explicit Asia/Kolkata timezone, exact paise comparisons.
 */
class Phase18RegressionCorpusTest {

    enum class Subset { ORDINARY, NEGATIVE, AMBIGUOUS, ADVERSARIAL_NUMERIC, MULTI_EVENT, HELD_OUT }
    enum class Disposition { CONFIRMED, REVIEW, REJECTED }

    data class CorpusScenario(
        val id: String,
        val subset: Subset,
        val sender: String,
        val body: String,
        val isSms: Boolean = true,
        val expectedEventCount: Int,
        val expectedDisposition: Disposition,
        val expectedAmountPaise: Long? = null,
        val expectedSecondaryPaise: Map<SecondaryAmountType, Long> = emptyMap(),
        val expectedDirection: TransactionDirection? = null,
        val expectedStatus: TransactionStatus? = null,
        val expectedMerchant: String? = null,
        val expectedAccountSuffix: String? = null,
        val expectedReasonHint: String? = null,
        val auditBaselineRef: Boolean = false
    )

    private lateinit var originalTz: TimeZone
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private val fixedReceiptMillis: Long by lazy {
        Calendar.getInstance(ist).apply {
            set(2026, Calendar.NOVEMBER, 20, 14, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Before
    fun setUp() {
        originalTz = TimeZone.getDefault()
        TimeZone.setDefault(ist)
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(originalTz)
    }

    private fun sms(
        id: String,
        subset: Subset,
        sender: String,
        body: String,
        count: Int,
        disp: Disposition,
        paise: Long? = null,
        dir: TransactionDirection? = null,
        status: TransactionStatus? = null,
        merchant: String? = null,
        acct: String? = null,
        sec: Map<SecondaryAmountType, Long> = emptyMap(),
        reason: String? = null,
        audit: Boolean = false
    ) = CorpusScenario(id, subset, sender, body, true, count, disp, paise, sec, dir, status, merchant, acct, reason, audit)

    private fun notif(
        id: String,
        subset: Subset,
        pkg: String,
        body: String,
        count: Int,
        disp: Disposition,
        paise: Long? = null,
        dir: TransactionDirection? = null,
        status: TransactionStatus? = null,
        merchant: String? = null,
        acct: String? = null,
        sec: Map<SecondaryAmountType, Long> = emptyMap(),
        reason: String? = null,
        audit: Boolean = false
    ) = CorpusScenario(id, subset, pkg, body, false, count, disp, paise, sec, dir, status, merchant, acct, reason, audit)

    private fun buildCorpus(): List<CorpusScenario> = buildList {
        val gpay = "com.google.android.apps.nbu.paisa.user"
        val phonepe = "com.phonepe.app"
        val paytm = "net.one97.paytm"
        val amz = "in.amazon.mShop.android.shopping"
        val bhim = "in.org.npci.upiapp"
        val bal = SecondaryAmountType.BALANCE
        val lim = SecondaryAmountType.LIMIT
        val fee = SecondaryAmountType.FEE
        val cb = SecondaryAmountType.CASHBACK
        val tax = SecondaryAmountType.TAX_OR_GST
        val debit = TransactionDirection.DEBIT
        val credit = TransactionDirection.CREDIT
        val conf = Disposition.CONFIRMED
        val rev = Disposition.REVIEW
        val rej = Disposition.REJECTED

        // ============================================================
        // PART 1: Original 150 Audit Scenarios (Section 14)
        // ============================================================
        // A. Debit (D01-D25)
        add(sms("D01", Subset.ORDINARY, "VK-HDFCBK", "Rs.500.00 debited from A/c XX4821 to Swiggy on 20-11-26 Ref 624571790001", 1, conf, 50000, debit, null, "Swiggy", "4821", audit = true))
        add(sms("D02", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 for UPI to Grocery on 20-11-26 Ref 624571790004 Avl Bal 241.62 -IPPB", 1, conf, 30000, debit, null, "Grocery", "2959", mapOf(bal to 24162), audit = true))
        add(sms("D03", Subset.ORDINARY, "AX-ICICIB", "Acct XX1092 debited with Rs 1,250.50 on 20-Nov-26; Amazon. UPI:624571790002", 1, conf, 125050, debit, null, "Amazon", "1092", audit = true))
        add(sms("D04", Subset.ORDINARY, "VK-SBIUPI", "Dear UPI user A/C X7788 debited by 250.0 on date 20Nov26 trf to ZOMATO Refno 624571790003", 1, conf, 25000, debit, null, "ZOMATO", "7788", audit = true))
        add(sms("D05", Subset.ORDINARY, "JD-AXISBK", "INR 2,000.00 spent on Axis Bank Card no. XX5566 at Croma on 20-11-26", 1, conf, 200000, debit, null, "Croma", "5566", audit = true))
        add(sms("D06", Subset.ORDINARY, "AD-SBISMS", "A/c X1234 debited Rs.500.00 to Ravi on 20-11-26", 1, conf, 50000, debit, null, "Ravi", "1234", audit = true))
        add(sms("D07", Subset.ORDINARY, "AD-UNIONB", "A/c XX4321 debited Rs.750.00 at Store on 20-11-26", 1, conf, 75000, debit, null, "Store", "4321", audit = true))
        add(sms("D08", Subset.ORDINARY, "AD-IDBIBK", "A/c XX9876 debited Rs.1000.00 to Petrol on 20-11-26", 1, conf, 100000, debit, null, "Petrol", "9876", audit = true))
        add(notif("D09", Subset.ORDINARY, gpay, "Paid ₹150 to ChaiPoint", 1, conf, 15000, debit, null, "ChaiPoint", audit = true))
        add(notif("D10", Subset.ORDINARY, phonepe, "Paid ₹ 850 to Zomato", 1, conf, 85000, debit, null, "Zomato", audit = true))
        add(notif("D11", Subset.ORDINARY, paytm, "Paid Rs500 to Blinkit", 1, conf, 50000, debit, null, "Blinkit", audit = true))
        add(notif("D12", Subset.ORDINARY, amz, "Paid ₹499 to Netflix", 1, conf, 49900, debit, null, "Netflix", audit = true))
        add(sms("D13", Subset.ORDINARY, "VK-HDFCBK", "Rs 500.00 debited from A/c XX4821. Never share OTP with anyone.", 1, conf, 50000, debit, acct = "4821", audit = true))
        add(sms("D14", Subset.ORDINARY, "VK-HDFCBK", "Rs 500.00 debited from A/c XX4821 to Uber. Eligible for pre-approved personal loan.", 1, conf, 50000, debit, null, "Uber", "4821", audit = true))
        add(sms("D15", Subset.ORDINARY, "VK-HDFCBK", "Security alert: Rs 500.00 debited from A/c XX4821 to UnknownPos.", 1, conf, 50000, debit, null, "UnknownPos", "4821", audit = true))
        add(sms("D16", Subset.ORDINARY, "VK-HDFCBK", "Rs 500 spent on your card. Available credit limit Rs 20,000. Payment due date is 15 Jan.", 1, conf, 50000, debit, sec = mapOf(lim to 2000000), audit = true))
        add(sms("D17", Subset.ORDINARY, "AD-KOTAKB", "Rs.300 charged on Card XX1234 for 30 days Netflix plan", 1, conf, 30000, debit, null, "Netflix", "1234", audit = true))
        add(sms("D18", Subset.ORDINARY, "AD-HDFCBK", "Rs 1,200 deducted from A/c XX4821 for electricity", 1, conf, 120000, debit, acct = "4821", audit = true))
        add(sms("D19", Subset.ORDINARY, "AD-HDFCBK", "Rs 500.00 debited from A/c XX4821. Get 5% off on orders paid with HDFC Card.", 1, conf, 50000, debit, acct = "4821", audit = true))
        add(sms("D20", Subset.ORDINARY, "AD-IPBMSG", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 27-10-26 Ref 624571790099", 1, conf, 2000, debit, null, "APSRTC", "2959", audit = true))
        add(sms("D21", Subset.ORDINARY, "VK-ICICIB", "500.00 DR A/c XX1092 UPI/DR/624571790011/SWIGGY", 1, conf, 50000, debit, null, "SWIGGY", "1092", audit = true))
        add(sms("D22", Subset.ORDINARY, "VK-HDFCBK", "Paid Rs 299 for your Jio mobile via UPI Ref 624571790012", 1, conf, 29900, debit, audit = true))
        add(sms("D23", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs 10 lakh debited from A/c XX4821 for property", 1, conf, 100000000, debit, acct = "4821", audit = true))
        add(sms("D24", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs.500.123 debited from A/c XX4821 to Forex", 0, rev, null, debit, acct = "4821", reason = "AMOUNT_AMBIGUOUS", audit = true))
        add(sms("D25", Subset.ORDINARY, "+919876543210", "Rs 500 debited from A/c XX1234. Avl Bal Rs 2000", 1, conf, 50000, debit, acct = "1234", sec = mapOf(bal to 200000), audit = true))

        // B. Credit (C01-C20)
        add(sms("C01", Subset.ORDINARY, "VK-HDFCBK", "Rs.50,000.00 credited to A/c XX4821 by Salary on 01-12-26 Ref 624571790020", 1, conf, 5000000, credit, acct = "4821", audit = true))
        add(sms("C02", Subset.ORDINARY, "AD-SBISMS", "Your A/c X7788 is credited with INR 1,500.00 on 20-11-26", 1, conf, 150000, credit, acct = "7788", audit = true))
        add(sms("C03", Subset.ORDINARY, "AX-ICICIB", "Acct XX1092 credited with Rs.250.00 interest on 30-11-26", 1, conf, 25000, credit, acct = "1092", audit = true))
        add(notif("C04", Subset.ORDINARY, gpay, "Received ₹500 from Ravi", 1, conf, 50000, credit, null, "Ravi", audit = true))
        add(notif("C05", Subset.ORDINARY, phonepe, "You received ₹1,200 from Priya", 1, conf, 120000, credit, null, "Priya", audit = true))
        add(notif("C06", Subset.ORDINARY, paytm, "Cashback of ₹50 credited to Paytm Wallet", 1, conf, 5000, credit, audit = true))
        add(sms("C07", Subset.ORDINARY, "AD-PAYTMB", "Rs.500 credited. Avl balance Rs.2000", 1, conf, 50000, credit, sec = mapOf(bal to 200000), audit = true))
        add(sms("C08", Subset.ORDINARY, "AD-HDFCBK", "INR 1,000.00 deposited to A/c XX4821 on 20-11-26", 1, conf, 100000, credit, acct = "4821", audit = true))
        add(sms("C09", Subset.ORDINARY, "AD-APGB", "A/C X9020 Cr Rs.450.00 on 20-11-26", 1, conf, 45000, credit, acct = "9020", audit = true))
        add(sms("C10", Subset.ORDINARY, "VK-HDFCBK", "Rs.500.00 credited to A/c XX4821 from Ravi@okaxis", 1, conf, 50000, credit, acct = "4821", audit = true))
        add(sms("C11", Subset.ORDINARY, "VK-HDFCBK", "500 rupees credited to A/c XX4821", 1, conf, 50000, credit, acct = "4821", audit = true))
        add(sms("C12", Subset.ORDINARY, "VK-HDFCBK", "Rs.1,50,000.00 credited to A/c XX4821", 1, conf, 15000000, credit, acct = "4821", audit = true))
        add(sms("C13", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs.0.50 credited to A/c XX4821", 1, conf, 50, credit, acct = "4821", audit = true))
        add(sms("C14", Subset.ORDINARY, "VK-HDFCBK", "Rs 500/- credited to A/c XX4821", 1, conf, 50000, credit, acct = "4821", audit = true))
        add(sms("C15", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "500/- INR credited to A/c XX4821", 1, conf, 50000, credit, acct = "4821", audit = true))
        add(sms("C16", Subset.ORDINARY, "VK-HDFCBK", "Rs 500 credited. Avl Bal Rs 2500. Never share OTP.", 1, conf, 50000, credit, sec = mapOf(bal to 250000), audit = true))
        add(sms("C17", Subset.ORDINARY, "VK-HDFCBK", "Rs 500 credited from John. If not you, security alert.", 1, conf, 50000, credit, null, "John", audit = true))
        add(sms("C18", Subset.ORDINARY, "VK-HDFCBK", "UPI/CR/624571790021/PRIYA Rs.350", 1, conf, 35000, credit, audit = true))
        add(sms("C19", Subset.ORDINARY, "AD-BOISMS", "A/c XX3344 credited Rs.800.00 on 20-11-26", 1, conf, 80000, credit, acct = "3344", audit = true))
        add(sms("C20", Subset.ORDINARY, "AD-INDBNK", "A/c XX1122 credited Rs.600.00 on 20-11-26", 1, conf, 60000, credit, acct = "1122", audit = true))

        // C. Balance & Multiple-Amount (B01-B20)
        add(sms("B01", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 Ref 624571790004 Avl Bal Rs.241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B02", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 Ref 624571790004 Avl Bal INR 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B03", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 Ref 624571790004 Available Balance ₹241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B04", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 Avl Bal 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B05", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 Avl.Bal:241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B06", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 Bal: 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B07", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 A/c Bal 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B08", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 Closing balance 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B09", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "A/C X2959 Debit Rs.300.00 Available limit 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(lim to 24162), audit = true))
        add(sms("B10", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00 Remaining balance 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B11", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "Avl Bal Rs.241.62 A/C X2959 Debit Rs.300.00", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B12", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00\nAvl Bal 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B13", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.300.00. Avl Bal 241.62", 1, conf, 30000, debit, acct = "2959", sec = mapOf(bal to 24162), audit = true))
        add(sms("B14", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Paid Rs.500 including Rs.10 fee", 1, conf, 50000, debit, sec = mapOf(fee to 1000), audit = true))
        add(sms("B15", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Paid Rs.500 + Rs.90 GST to Store", 1, conf, 50000, debit, null, "Store", sec = mapOf(tax to 9000), audit = true))
        add(sms("B16", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Paid Rs.500, got Rs.50 cashback", 1, conf, 50000, debit, sec = mapOf(cb to 5000), audit = true))
        add(sms("B17", Subset.MULTI_EVENT, "VK-HDFCBK", "Paid Rs.500 to X and received Rs.50 cashback", 1, conf, 50000, debit, audit = true))
        add(sms("B18", Subset.NEGATIVE, "VK-HDFCBK", "Your HDFC card minimum due Rs.500, total due Rs.12000", 0, rej, reason = "INFORMATIONAL", audit = true))
        add(sms("B19", Subset.MULTI_EVENT, "VK-HDFCBK", "Paid Rs.500 and Rs.200 to Ravi", 2, conf, 50000, debit, audit = true))
        add(sms("B20", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Debited 20-11-26 from A/c XX1234", 0, rej, reason = "AMOUNT_MISSING", audit = true))

        // D. Refund, Reversal & Cashback (R01-R15)
        add(sms("R01", Subset.ORDINARY, "VK-HDFCBK", "Refund of Rs.1250 credited to A/c XX4821 from Amazon Ref 624571790250", 1, conf, 125000, credit, TransactionStatus.REFUNDED, acct = "4821", audit = true))
        add(sms("R02", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 refund processed to Card XX1234", 1, conf, 50000, credit, TransactionStatus.REFUNDED, acct = "1234", audit = true))
        add(sms("R03", Subset.NEGATIVE, "VK-HDFCBK", "Amount Rs.500 will be refunded to A/c XX4821 within 5 days", 0, rej, reason = "FUTURE_TRANSACTION", audit = true))
        add(sms("R04", Subset.NEGATIVE, "VK-HDFCBK", "Your refund of Rs.500 is expected within 7 business days", 0, rej, reason = "FUTURE_TRANSACTION", audit = true))
        add(sms("R05", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 reversed and credited back to your A/c XX4821 Ref 624571790300", 1, conf, 50000, credit, TransactionStatus.REVERSED, acct = "4821", audit = true))
        add(sms("R06", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.500 txn reversed for Ref 624571790301", 0, rej, reason = "DIRECTION_UNKNOWN", audit = true))
        add(sms("R07", Subset.ORDINARY, "VK-HDFCBK", "If you had a failed txn, Rs.500 has been refunded to A/c XX4821", 1, conf, 50000, credit, TransactionStatus.REFUNDED, acct = "4821", audit = true))
        add(sms("R08", Subset.ORDINARY, "VK-HDFCBK", "Your requested refund of Rs.500 is credited to A/c XX4821", 1, conf, 50000, credit, TransactionStatus.REFUNDED, acct = "4821", audit = true))
        add(sms("R09", Subset.ORDINARY, "VK-HDFCBK", "Rs.50 cashback credited to your A/c XX4821", 1, conf, 5000, credit, acct = "4821", audit = true))
        add(sms("R10", Subset.MULTI_EVENT, "VK-HDFCBK", "Paid Rs.500 to Swiggy. Rs.50 cashback credited.", 2, conf, 50000, debit, audit = true))
        add(sms("R11", Subset.ORDINARY, "VK-HDFCBK", "Partial refund of Rs.250.75 from Croma credited to A/c XX4821 Ref 624571790302", 1, conf, 25075, credit, TransactionStatus.REFUNDED, acct = "4821", audit = true))
        add(sms("R12", Subset.ORDINARY, "VK-HDFCBK", "Chargeback of Rs.1000 credited to Card XX1234", 1, conf, 100000, credit, acct = "1234", audit = true))
        add(sms("R13", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.500 reversed on A/c XX4821", 0, rej, reason = "DIRECTION_UNKNOWN", audit = true))
        add(sms("R14", Subset.ORDINARY, "VK-HDFCBK", "Refund of Rs.500 received from Flipkart", 1, conf, 50000, credit, TransactionStatus.REFUNDED, audit = true))
        add(sms("R15", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs.500 refunded to A/c XX4821. Avl Bal 1500", 1, conf, 50000, credit, TransactionStatus.REFUNDED, acct = "4821", sec = mapOf(bal to 150000), audit = true))

        // E. Transfer & Self-Transfer (T01-T15)
        add(sms("T01", Subset.ORDINARY, "VK-HDFCBK", "Rs.2000 debited from A/c XX1111 Ref 999888777", 1, conf, 200000, debit, acct = "1111", audit = true))
        add(sms("T02", Subset.ORDINARY, "VK-HDFCBK", "Rs.5000 paid towards HDFC Credit Card XX1234 from A/c XX4821", 1, conf, 500000, debit, acct = "4821", audit = true))
        add(sms("T03", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.2000 transferred from A/c XX1111 to A/c XX2222", 1, conf, 200000, debit, acct = "1111", audit = true))
        add(sms("T04", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 sent to ravi@okaxis via UPI Ref 624571790400", 1, conf, 50000, debit, audit = true))
        add(sms("T05", Subset.ORDINARY, "VK-HDFCBK", "Rs.1000 withdrawn at ATM from A/c XX4821", 1, conf, 100000, debit, acct = "4821", audit = true))
        add(sms("T06", Subset.ORDINARY, "VK-HDFCBK", "NEFT transfer of Rs.10000 debited from A/c XX4821 Ref 624571790401", 1, conf, 1000000, debit, acct = "4821", audit = true))
        add(sms("T07", Subset.ORDINARY, "VK-HDFCBK", "IMPS Rs.5000 credited to A/c XX4821 from ACME", 1, conf, 500000, credit, acct = "4821", audit = true))
        add(sms("T08", Subset.ORDINARY, "VK-HDFCBK", "RTGS Rs.200000 debited from A/c XX4821", 1, conf, 20000000, debit, acct = "4821", audit = true))
        add(sms("T09", Subset.ORDINARY, "VK-HDFCBK", "Rs.3000 sent from A/c XX1111. UPI Ref 999888778", 1, conf, 300000, debit, acct = "1111", audit = true))
        add(sms("T10", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited thru UPI Ref 624571790402", 1, conf, 50000, debit, audit = true))
        add(sms("T11", Subset.ORDINARY, "VK-HDFCBK", "Rs.1000 transferred to A/c XX4821 from **9999", 1, conf, 100000, credit, acct = "4821", audit = true))
        add(sms("T12", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited from A/c XX4821. Contact support@amazon.in", 1, conf, 50000, debit, acct = "4821", audit = true))
        add(notif("T13", Subset.ORDINARY, phonepe, "Rs.500 paid to PhonePe Wallet", 1, conf, 50000, debit, audit = true))
        add(sms("T14", Subset.ORDINARY, "VK-HDFCBK", "Rs.1500 EMI debited from A/c XX4821 Ref 624571790403", 1, conf, 150000, debit, acct = "4821", audit = true))
        add(sms("T15", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited from A/c XX4821 to Self on 20-11-26", 1, conf, 50000, debit, acct = "4821", audit = true))

        // F. Failed, Pending, Declined & Future (F01-F15)
        add(sms("F01", Subset.NEGATIVE, "VK-HDFCBK", "Payment of Rs.500 from A/c XX4821 failed", 0, rej, reason = "FAILED_TRANSACTION", audit = true))
        add(sms("F02", Subset.NEGATIVE, "VK-HDFCBK", "Transaction of Rs.500 declined due to insufficient balance", 0, rej, reason = "FAILED_TRANSACTION", audit = true))
        add(sms("F03", Subset.AMBIGUOUS, "VK-HDFCBK", "Payment failed but Rs.500 debited from A/c XX4821", 1, rev, 50000, debit, TransactionStatus.FAILED, acct = "4821", audit = true))
        add(sms("F04", Subset.ORDINARY, "VK-HDFCBK", "Earlier attempt failed. Rs.500 now debited from A/c XX4821 Ref 624571790500", 1, conf, 50000, debit, acct = "4821", audit = true))
        add(sms("F05", Subset.AMBIGUOUS, "VK-HDFCBK", "Payment of Rs.500 is pending at merchant", 1, rev, 50000, null, TransactionStatus.PENDING, audit = true))
        add(sms("F06", Subset.AMBIGUOUS, "VK-HDFCBK", "Payment of Rs.500 is processing", 1, rev, 50000, null, TransactionStatus.PENDING, audit = true))
        add(sms("F07", Subset.NEGATIVE, "VK-HDFCBK", "Your account X1234 will be debited Rs.500 tomorrow", 0, rej, reason = "FUTURE_TRANSACTION", audit = true))
        add(sms("F08", Subset.NEGATIVE, "VK-HDFCBK", "Payment request of Rs.500 received from Ravi", 0, rej, reason = "PAYMENT_REQUEST", audit = true))
        add(sms("F09", Subset.NEGATIVE, "VK-HDFCBK", "UPI mandate successfully created for Rs.499", 0, rej, reason = "INFORMATIONAL", audit = true))
        add(sms("F10", Subset.NEGATIVE, "VK-HDFCBK", "Auto-debit of Rs.499 scheduled for tomorrow on A/c XX4821", 0, rej, reason = "FUTURE_TRANSACTION", audit = true))
        add(sms("F11", Subset.NEGATIVE, "VK-HDFCBK", "Payment of Rs.500 cancelled", 0, rej, reason = "FAILED_TRANSACTION", audit = true))
        add(sms("F12", Subset.NEGATIVE, "VK-HDFCBK", "Payment link for Rs.500 expired", 0, rej, reason = "INFORMATIONAL", audit = true))
        add(sms("F13", Subset.NEGATIVE, "VK-HDFCBK", "Rs.500 not debited from A/c XX4821", 0, rej, reason = "FAILED_TRANSACTION", audit = true))
        add(sms("F14", Subset.NEGATIVE, "VK-HDFCBK", "No amount was debited from A/c XX4821 for Rs.500", 0, rej, reason = "FAILED_TRANSACTION", audit = true))
        add(sms("F15", Subset.AMBIGUOUS, "VK-HDFCBK", "Your account was debited Rs.500 and subsequently credited Rs.500", 0, rej, reason = "CONFLICTING_DIRECTION", audit = true))

        // G. Merchant Edge Cases (M01-M10)
        add(sms("M01", Subset.ORDINARY, "VK-HDFCBK", "Rs.350 debited from A/c XX4821 to UPI/RAZORPAY*SWIGGY", 1, conf, 35000, debit, acct = "4821", audit = true))
        add(sms("M02", Subset.ORDINARY, "VK-HDFCBK", "Rs.250 debited from A/c XX4821 to POS PHONEPE ZOMATO", 1, conf, 25000, debit, acct = "4821", audit = true))
        add(sms("M03", Subset.ORDINARY, "VK-HDFCBK", "Rs.450 debited from A/c XX4821 to CASHFREE*ZOMATO", 1, conf, 45000, debit, acct = "4821", audit = true))
        add(sms("M04", Subset.ORDINARY, "VK-HDFCBK", "Rs.600 debited from A/c XX4821 to PAYU*BIGBASKET", 1, conf, 60000, debit, acct = "4821", audit = true))
        add(sms("M05", Subset.ORDINARY, "VK-HDFCBK", "Rs.1200 debited from A/c XX4821 to BILLDESK*BESCOM", 1, conf, 120000, debit, acct = "4821", audit = true))
        add(sms("M06", Subset.ORDINARY, "VK-HDFCBK", "Rs.400 debited from A/c XX4821 to CCAVENUE*BOOKMYSHOW", 1, conf, 40000, debit, acct = "4821", audit = true))
        add(notif("M07", Subset.ORDINARY, gpay, "Paid ₹300 to Google Pay Swiggy", 1, conf, 30000, debit, audit = true))
        add(notif("M08", Subset.ORDINARY, phonepe, "Paid Rs.300 to Hotel On The Way", 1, conf, 30000, debit, audit = true))
        add(notif("M09", Subset.ORDINARY, gpay, "Paid Rs.500 to Reliance 2026", 1, conf, 50000, debit, audit = true))
        add(notif("M10", Subset.ORDINARY, gpay, "Paid Rs.500 to Accountancy Ltd", 1, conf, 50000, debit, audit = true))

        // H. Account Identification Edge Cases (A01-A10)
        add(sms("A01", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited from A/c XX9020 on 20-11-26", 1, conf, 50000, debit, acct = "9020", audit = true))
        add(sms("A02", Subset.ORDINARY, "AD-APGB", "Rs.500 debited from A/c XX9020 on 20-11-26", 1, conf, 50000, debit, acct = "9020", audit = true))
        add(sms("A03", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited from **1234", 1, conf, 50000, debit, acct = "1234", audit = true))
        add(sms("A04", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited. Ref XX1234", 1, conf, 50000, debit, audit = true))
        add(sms("A05", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited. Mobile ******8713", 1, conf, 50000, debit, audit = true))
        add(sms("A06", Subset.ORDINARY, "VK-HDFCBK", "A/c 123456789012 debited Rs.500", 1, conf, 50000, debit, acct = "9012", audit = true))
        add(sms("A07", Subset.ORDINARY, "VK-HDFCBK", "A/c XX1234 debited Rs.500 via debit card", 1, conf, 50000, debit, acct = "1234", audit = true))
        add(sms("A08", Subset.NEGATIVE, "AD-WIFI-S", "Special WiFi offer Rs.500 per month", 0, rej, reason = "PROMOTIONAL", audit = true))
        add(sms("A09", Subset.NEGATIVE, "AD-VIDEO-S", "Streaming plan Rs.299 for 30 days", 0, rej, reason = "PROMOTIONAL", audit = true))
        add(notif("A10", Subset.ORDINARY, bhim, "Paid ₹250 to ChaiShop via BHIM", 1, conf, 25000, debit, audit = true))

        // I. Informational & Promotional (I01-I10)
        add(sms("I01", Subset.NEGATIVE, "VK-HDFCBK", "482910 is your OTP for Rs.500 transaction. Do not share.", 0, rej, reason = "OTP_ONLY", audit = true))
        add(sms("I02", Subset.NEGATIVE, "VK-HDFCBK", "Pre-approved personal loan of Rs.5,00,000. Apply now.", 0, rej, reason = "PROMOTIONAL", audit = true))
        add(sms("I03", Subset.NEGATIVE, "AD-SWIGGY", "Flat Rs.100 off on orders above Rs.499. Use code SAVE100.", 0, rej, reason = "PROMOTIONAL", audit = true))
        add(sms("I04", Subset.NEGATIVE, "VK-HDFCBK", "Your statement for Card XX1234 is generated. Total due Rs.12,000.", 0, rej, reason = "INFORMATIONAL", audit = true))
        add(sms("I05", Subset.NEGATIVE, "VK-HDFCBK", "Available balance in A/c XX4821 is Rs.15,432.10", 0, rej, reason = "INFORMATIONAL", audit = true))
        add(sms("I06", Subset.NEGATIVE, "VK-HDFCBK", "New login detected on your banking app.", 0, rej, reason = "INFORMATIONAL", audit = true))
        add(sms("I07", Subset.NEGATIVE, "AD-PAYTM", "Pay Rs.500 and get Rs.50 cashback.", 0, rej, reason = "PROMOTIONAL", audit = true))
        add(sms("I08", Subset.NEGATIVE, "AD-PHONEPE", "Rahul has requested Rs.500 from you on UPI.", 0, rej, reason = "PAYMENT_REQUEST", audit = true))
        add(sms("I09", Subset.NEGATIVE, "VK-HDFCBK", "Autopay of Rs.499 scheduled for 15 Jan.", 0, rej, reason = "FUTURE_TRANSACTION", audit = true))
        add(sms("I10", Subset.NEGATIVE, "AD-AMAZON", "Your order has been dispatched.", 0, rej, reason = "NON_FINANCIAL", audit = true))

        // J. Multi-Event (E01-E10)
        add(sms("E01", Subset.MULTI_EVENT, gpay, "1. Paid Rs.500 to Amazon\n2. Paid Rs.250 to Flipkart", 2, conf, 50000, debit, audit = true))
        add(sms("E02", Subset.MULTI_EVENT, "VK-HDFCBK", "A/c X1111 debited Rs.500. A/c X2222 credited Rs.500.", 2, conf, 50000, debit, audit = true))
        add(notif("E03", Subset.MULTI_EVENT, gpay, "10:30 Paid ₹500 to Amazon.\n10:32 Paid ₹250 to Flipkart.", 2, conf, 50000, debit, audit = true))
        add(notif("E04", Subset.MULTI_EVENT, gpay, "Paid Rs.500 to Swiggy. You spent ₹1000 today.", 1, conf, 50000, debit, audit = true))
        add(notif("E05", Subset.MULTI_EVENT, gpay, "Paid Rs.500 to Swiggy\nNever share OTP", 1, conf, 50000, debit, audit = true))
        add(sms("E06", Subset.ORDINARY, "VK-HDFCBK", "Paid Rs.500 to Swiggy -Team", 1, conf, 50000, debit, audit = true))
        add(sms("E07", Subset.MULTI_EVENT, "VK-HDFCBK", "Debited Rs.500 from A/c X1111. Rs.500 reversed and credited back to A/c X1111.", 2, conf, 50000, debit, audit = true))
        add(sms("E08", Subset.MULTI_EVENT, "VK-HDFCBK", "Paid Rs.500 to Amazon, Paid Rs.200 to Uber", 2, conf, 50000, debit, audit = true))
        add(sms("E09", Subset.MULTI_EVENT, "VK-HDFCBK", "Paid Rs.500 to Store. Fee Rs.10.", 1, conf, 50000, debit, sec = mapOf(fee to 1000), audit = true))
        add(notif("E10", Subset.MULTI_EVENT, gpay, "Paid Rs.500 to Amazon\nPaid Rs.200 to Uber", 2, conf, 50000, debit, audit = true))

        // ============================================================
        // PART 2: 130 Expanded Independently Designed Scenarios (X001-X130)
        // ============================================================
        // Inline balance / limit / fee / tax / discount variants (X001-X025)
        add(sms("X001", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.450.00 for UPI to Pharmacy on 21-11-26 Ref 624571791001 Avl Bal 1250.75 -IPPB", 1, conf, 45000, debit, null, "Pharmacy", "2959", mapOf(bal to 125075)))
        add(sms("X002", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs.1200 debited from A/c XX4821 on 21-11-26 Closing Bal 5400.20", 1, conf, 120000, debit, acct = "4821", sec = mapOf(bal to 540020)))
        add(sms("X003", Subset.ADVERSARIAL_NUMERIC, "VK-SBIUPI", "A/c X7788 debited Rs 890 on 21-11-26 Ledger Bal 12345.00", 1, conf, 89000, debit, acct = "7788", sec = mapOf(bal to 1234500)))
        add(sms("X004", Subset.ADVERSARIAL_NUMERIC, "AX-ICICIB", "Card XX1092 spent Rs 2,500 Avl Lmt 47,500.00", 1, conf, 250000, debit, acct = "1092", sec = mapOf(lim to 4750000)))
        add(sms("X005", Subset.ADVERSARIAL_NUMERIC, "JD-AXISBK", "Bal Rs.9,000.00 before update. A/c XX5566 debited Rs.1,000.00 to Metro", 1, conf, 100000, debit, acct = "5566", sec = mapOf(bal to 900000)))
        add(sms("X006", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Debit Rs.100.00 to Dairy Avl Bal 400.50 Closing Bal Rs.400.50", 1, conf, 10000, debit, acct = "2959", sec = mapOf(bal to 40050)))
        add(sms("X007", Subset.ADVERSARIAL_NUMERIC, "AD-IPPB", "A/C X2959 Credit Rs.5000.00 by NEFT Opening Bal 200.00 Closing Bal 5200.00", 1, conf, 500000, credit, acct = "2959"))
        add(sms("X008", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs.1000 spent on Card XX4821 Convenience Fee Rs.15.00 GST Rs.2.70", 1, conf, 100000, debit, acct = "4821", sec = mapOf(fee to 1500, tax to 270)))
        add(sms("X009", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Paid Rs.750 to BigBasket Processing Fee 10.00", 1, conf, 75000, debit, sec = mapOf(fee to 1000)))
        add(sms("X010", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs.1.5 lakh debited from A/c XX4821 via RTGS", 1, conf, 15000000, debit, acct = "4821"))
        add(sms("X011", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "INR 2.25 crore credited to A/c XX4821 by Settlement", 1, conf, 2250000000L, credit, acct = "4821"))
        add(sms("X012", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "150000.00 rupees debited from A/c XX4821", 1, conf, 15000000, debit, acct = "4821"))
        add(sms("X013", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "0.50 rupees credited to A/c XX4821 for verification", 1, conf, 50, credit, acct = "4821"))
        add(sms("X014", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "₹1,50,000.00 debited from A/c XX4821 to Builder", 1, conf, 15000000, debit, acct = "4821"))
        add(sms("X015", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Amount -Rs.500.00 posted on A/c XX4821", 0, rev, reason = "AMOUNT_AMBIGUOUS"))
        add(sms("X016", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs.1,2,34.00 debited from A/c XX4821", 0, rev, reason = "AMOUNT_AMBIGUOUS"))
        add(sms("X017", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Rs.500.999 credited to A/c XX4821", 0, rev, reason = "AMOUNT_AMBIGUOUS"))
        add(sms("X018", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Paid +91 9876543210 from A/c XX4821", 0, rej, reason = "AMOUNT_MISSING"))
        add(sms("X019", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Refunded 2026 summary to A/c XX4821", 0, rej, reason = "AMOUNT_MISSING"))
        add(sms("X020", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Received 10:30 alert on A/c XX4821", 0, rej, reason = "AMOUNT_MISSING"))
        add(sms("X021", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Paid 123456 OTP reference on A/c XX4821", 0, rej, reason = "OTP_ONLY"))
        add(sms("X022", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Debited order 98765 from A/c XX4821", 0, rej, reason = "AMOUNT_MISSING"))
        add(sms("X023", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Debited invoice 4567 from A/c XX4821", 0, rej, reason = "AMOUNT_MISSING"))
        add(sms("X024", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Sent 998811223344 via UPI from A/c XX4821", 0, rej, reason = "AMOUNT_MISSING"))
        add(sms("X025", Subset.ADVERSARIAL_NUMERIC, "VK-HDFCBK", "Credited Rs 500 discount Rs 50 off on A/c XX4821", 1, conf, 50000, credit, acct = "4821"))

        // Confirmed + future/informational footers (X026-X055)
        add(sms("X026", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited successfully. Cashback will be credited within 5 days.", 1, conf, 50000, debit))
        add(sms("X027", Subset.ORDINARY, "VK-HDFCBK", "Rs.1200 spent on Card XX4821. Never share OTP, PIN or CVV with anyone.", 1, conf, 120000, debit, acct = "4821"))
        add(sms("X028", Subset.ORDINARY, "AX-ICICIB", "Acct XX1092 debited Rs.450.00. To dispute call helpline. Do not share OTP.", 1, conf, 45000, debit, acct = "1092"))
        add(sms("X029", Subset.ORDINARY, "VK-HDFCBK", "Rs.2500 spent on Card XX4821. Available credit limit Rs.45,000. Min due Rs.125.", 1, conf, 250000, debit, acct = "4821", sec = mapOf(lim to 4500000)))
        add(sms("X030", Subset.ORDINARY, "VK-HDFCBK", "Rs.799 debited from A/c XX4821 for Prime. Next auto-debit scheduled on 20 Dec.", 1, conf, 79900, debit, acct = "4821"))
        add(sms("X031", Subset.ORDINARY, "JD-AXISBK", "Rs.1500 debited from A/c XX5566. Pre-approved home loan offer inside app!", 1, conf, 150000, debit, acct = "5566"))
        add(sms("X032", Subset.ORDINARY, "VK-HDFCBK", "Rs.999 debited from A/c XX4821. Eligible for credit limit increase.", 1, conf, 99900, debit, acct = "4821"))
        add(sms("X033", Subset.ORDINARY, "VK-HDFCBK", "Rs.350 debited from A/c XX4821 to Zomato. Security warning: report unauthorized txn.", 1, conf, 35000, debit, acct = "4821"))
        add(sms("X034", Subset.ORDINARY, "VK-HDFCBK", "Rs.600 paid to Flipkart via A/c XX4821. SMS BAL to 567676 for balance enquiry.", 1, conf, 60000, debit, acct = "4821"))
        add(sms("X035", Subset.ORDINARY, "VK-HDFCBK", "Rs.400 debited from A/c XX4821. Flat 10% cashback on orders paid via UPI.", 1, conf, 40000, debit, acct = "4821"))
        add(sms("X036", Subset.ORDINARY, "VK-HDFCBK", "Rs.1800 credited to A/c XX4821 from Employer. Never share OTP with anyone.", 1, conf, 180000, credit, acct = "4821"))
        add(sms("X037", Subset.ORDINARY, "VK-HDFCBK", "Rs.2500 ATM withdrawal from A/c XX4821 at Main Road ATM. Avl Bal 10000.00", 1, conf, 250000, debit, acct = "4821", sec = mapOf(bal to 1000000)))
        add(sms("X038", Subset.ORDINARY, "AD-CANBNK", "Rs.900 debited from Canara Bank A/c XX9753 on 20-11-26 Avl Bal 3100.00", 1, conf, 90000, debit, acct = "9753", sec = mapOf(bal to 310000)))
        add(sms("X039", Subset.ORDINARY, "AD-BOBSMS", "INR 1,100.00 debited from A/c XX4411 at RelMart on 20-11-26 Bal: 8900.50", 1, conf, 110000, debit, acct = "4411", sec = mapOf(bal to 890050)))
        add(sms("X040", Subset.ORDINARY, "AD-PNBSMS", "A/c XX6677 debited Rs.650.00 on 20-11-26 Avl Bal 4350.00", 1, conf, 65000, debit, acct = "6677", sec = mapOf(bal to 435000)))
        add(sms("X041", Subset.ORDINARY, "AD-FEDBNK", "Rs.425.00 debited from A/c XX2233 at Cafe on 20-11-26", 1, conf, 42500, debit, acct = "2233"))
        add(sms("X042", Subset.ORDINARY, "AD-KOTAKB", "Rs.500.00 debited from A/c XX8899 via UPI Ref 624571792001", 1, conf, 50000, debit, acct = "8899"))
        add(sms("X043", Subset.ORDINARY, "VK-SBIUPI", "UPI/DR/624571792002/SWIGGY/Rs.340.00 debited A/c X7788", 1, conf, 34000, debit, acct = "7788"))
        add(sms("X044", Subset.ORDINARY, "VK-SBIUPI", "UPI/CR/624571792003/RAVI/Rs.500.00 credited A/c X7788", 1, conf, 50000, credit, acct = "7788"))
        add(sms("X045", Subset.ORDINARY, "AX-ICICIB", "Rs.2200 charged on ICICI Card XX1092 at Shell", 1, conf, 220000, debit, acct = "1092"))
        add(sms("X046", Subset.ORDINARY, "VK-HDFCBK", "Rs.199 charged on A/c XX4821 for 28 days recharge", 1, conf, 19900, debit, acct = "4821"))
        add(sms("X047", Subset.ORDINARY, "VK-HDFCBK", "Rs.399 paid for Airtel broadband bill from A/c XX4821", 1, conf, 39900, debit, acct = "4821"))
        add(sms("X048", Subset.ORDINARY, "VK-HDFCBK", "Rs.1499 deducted from A/c XX4821 for Cloud Plan", 1, conf, 149900, debit, acct = "4821"))
        add(sms("X049", Subset.ORDINARY, "VK-HDFCBK", "Rs.50000 salary credited to A/c XX4821. Contact support for queries.", 1, conf, 5000000, credit, acct = "4821"))
        add(sms("X050", Subset.ORDINARY, "VK-HDFCBK", "Rs.750 deposited at CDM into A/c XX4821 on 20-11-26", 1, conf, 75000, credit, acct = "4821"))
        add(sms("X051", Subset.ORDINARY, "VK-HDFCBK", "Rs.2500.00 withdrawn via Card XX4821 at ATM", 1, conf, 250000, debit, acct = "4821"))
        add(sms("X052", Subset.ORDINARY, "VK-HDFCBK", "Rs.3500.00 paid towards loan EMI from A/c XX4821", 1, conf, 350000, debit, acct = "4821"))
        add(sms("X053", Subset.ORDINARY, "VK-HDFCBK", "Rs.1200.00 spent on Card XX4821. Payment due date is 05 Dec.", 1, conf, 120000, debit, acct = "4821"))
        add(sms("X054", Subset.ORDINARY, "VK-HDFCBK", "Rs.800.00 debited from A/c XX4821. Earn bonus points on card use!", 1, conf, 80000, debit, acct = "4821"))
        add(sms("X055", Subset.ORDINARY, "VK-HDFCBK", "Rs.450.00 debited from A/c XX4821. Use mobile app to track spends.", 1, conf, 45000, debit, acct = "4821"))

        // Negative: future, scheduled, mandate, promo, OTP, bill due (X056-X090)
        add(sms("X056", Subset.NEGATIVE, "VK-HDFCBK", "Your account will be debited Rs.1500 tomorrow.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X057", Subset.NEGATIVE, "VK-HDFCBK", "Rs.500 will be refunded within five days.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X058", Subset.NEGATIVE, "VK-HDFCBK", "Payment request received for Rs.500.", 0, rej, reason = "PAYMENT_REQUEST"))
        add(sms("X059", Subset.NEGATIVE, "VK-HDFCBK", "An amount of Rs.250 is scheduled for payment.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X060", Subset.NEGATIVE, "VK-HDFCBK", "Your EMI will be deducted on 5 January for Rs.4500.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X061", Subset.NEGATIVE, "AD-PAYTM", "Pay Rs.500 and receive Rs.50 cashback.", 0, rej, reason = "PROMOTIONAL"))
        add(sms("X062", Subset.NEGATIVE, "VK-HDFCBK", "Your UPI mandate has been registered for Rs.999.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X063", Subset.NEGATIVE, "VK-HDFCBK", "Rs.2000 will be credited to your A/c XX4821 in 3 days.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X064", Subset.NEGATIVE, "VK-HDFCBK", "Standing instruction of Rs.1200 will execute tomorrow.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X065", Subset.NEGATIVE, "VK-HDFCBK", "Reminder: Credit card bill of Rs.14,500 due on 25 Nov.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X066", Subset.NEGATIVE, "VK-HDFCBK", "Minimum amount due Rs.725 on Card XX4821. Pay before 25 Nov.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X067", Subset.NEGATIVE, "VK-HDFCBK", "Outstanding bill Rs.8,200 for A/c XX4821.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X068", Subset.NEGATIVE, "VK-HDFCBK", "Total due Rs.12,340 on HDFC Card XX4821.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X069", Subset.NEGATIVE, "VK-HDFCBK", "918273 is your OTP for Rs.1,500 card txn. Valid for 5 mins.", 0, rej, reason = "OTP_ONLY"))
        add(sms("X070", Subset.NEGATIVE, "VK-HDFCBK", "One Time Password 445566 to authorize Rs.999 payment.", 0, rej, reason = "OTP_ONLY"))
        add(sms("X071", Subset.NEGATIVE, "AD-PHONEPE", "Collect request from Amit for Rs.750 expires in 10 mins.", 0, rej, reason = "PAYMENT_REQUEST"))
        add(sms("X072", Subset.NEGATIVE, "AD-GPAY", "Priya requested ₹1,200 on Google Pay.", 0, rej, reason = "PAYMENT_REQUEST"))
        add(sms("X073", Subset.NEGATIVE, "VK-HDFCBK", "Spend Rs.5000 more to unlock Rs.500 voucher!", 0, rej, reason = "PROMOTIONAL"))
        add(sms("X074", Subset.NEGATIVE, "VK-HDFCBK", "Get instant credit limit of Rs.1,00,000. Apply today.", 0, rej, reason = "PROMOTIONAL"))
        add(sms("X075", Subset.NEGATIVE, "VK-HDFCBK", "KYC update pending for A/c XX4821. Visit branch.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X076", Subset.NEGATIVE, "VK-HDFCBK", "Alert: Password changed for netbanking.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X077", Subset.NEGATIVE, "VK-HDFCBK", "Your monthly bank e-statement for Oct 2026 is ready.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X078", Subset.NEGATIVE, "VK-HDFCBK", "Subscription renewal reminder: Rs.199 due in 3 days.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X079", Subset.NEGATIVE, "VK-HDFCBK", "Fraud alert: Never click unknown links promising Rs.5000 reward.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X080", Subset.NEGATIVE, "VK-HDFCBK", "Transaction of Rs.800 could not be completed due to server timeout.", 0, rej, reason = "FAILED_TRANSACTION"))
        add(sms("X081", Subset.NEGATIVE, "VK-HDFCBK", "Your UPI payment of Rs.450 was unsuccessful.", 0, rej, reason = "FAILED_TRANSACTION"))
        add(sms("X082", Subset.NEGATIVE, "VK-HDFCBK", "Debit card txn of Rs.999 declined due to invalid PIN.", 0, rej, reason = "FAILED_TRANSACTION"))
        add(sms("X083", Subset.NEGATIVE, "VK-HDFCBK", "Auto-pay mandate of Rs.499 cancelled as requested.", 0, rej, reason = "FAILED_TRANSACTION"))
        add(sms("X084", Subset.NEGATIVE, "VK-HDFCBK", "Refund of Rs.600 initiated by merchant. May take 5-7 days.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X085", Subset.NEGATIVE, "VK-HDFCBK", "Rs.0.00 debited for card verification.", 0, rej, reason = "INVALID_AMOUNT"))
        add(sms("X086", Subset.NEGATIVE, "VK-HDFCBK", "Cheque bounce warning for Rs.5000 due tomorrow.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X087", Subset.NEGATIVE, "AD-AIRTEL", "Your Airtel pack of Rs.299 expires in 2 days. Recharge now.", 0, rej, reason = "PROMOTIONAL"))
        add(sms("X088", Subset.NEGATIVE, "AD-SWIGGY", "Order #123456 confirmed. Rider on the way.", 0, rej, reason = "NON_FINANCIAL"))
        add(sms("X089", Subset.NEGATIVE, "VK-HDFCBK", "Credit score updated to 780. Check free report.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X090", Subset.NEGATIVE, "VK-HDFCBK", "Dear customer, Rs.5000 cashback awaited once you spend Rs.50000.", 0, rej, reason = "PROMOTIONAL"))

        // Ambiguous & contradictory (X091-X110)
        add(sms("X091", Subset.AMBIGUOUS, "VK-HDFCBK", "Transaction failed but Rs.750 was debited from A/c XX4821.", 1, rev, 75000, debit, TransactionStatus.FAILED, acct = "4821"))
        add(sms("X092", Subset.AMBIGUOUS, "VK-HDFCBK", "Payment declined however Rs.300 debited from A/c XX4821.", 1, rev, 30000, debit, TransactionStatus.DECLINED, acct = "4821"))
        add(sms("X093", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.450 payment is under processing on A/c XX4821.", 1, rev, 45000, null, TransactionStatus.PENDING, acct = "4821"))
        add(sms("X094", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.1200 payment pending confirmation from bank.", 1, rev, 120000, null, TransactionStatus.PENDING))
        add(sms("X095", Subset.AMBIGUOUS, "VK-HDFCBK", "Alert: Rs.600 on A/c XX4821 Ref 624571793001", 0, rej, reason = "DIRECTION_UNKNOWN"))
        add(sms("X096", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.500 reversal initiated on A/c XX4821", 0, rej, reason = "DIRECTION_UNKNOWN"))
        add(sms("X097", Subset.AMBIGUOUS, "VK-HDFCBK", "A/c XX4821 debited Rs.300 and credited Rs.300", 0, rej, reason = "CONFLICTING_DIRECTION"))
        add(sms("X098", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.900 payment failed. Retry succeeded for Rs.900 debited from A/c XX4821.", 1, rev, 90000, debit, TransactionStatus.FAILED, acct = "4821"))
        add(sms("X099", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.500 txn status unknown on A/c XX4821", 0, rej, reason = "DIRECTION_UNKNOWN"))
        add(sms("X100", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.250 adjustment entry on A/c XX4821", 0, rej, reason = "DIRECTION_UNKNOWN"))
        add(sms("X101", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 refunded and credited to A/c XX4821 despite earlier error.", 1, conf, 50000, credit, TransactionStatus.REFUNDED, acct = "4821"))
        add(sms("X102", Subset.ORDINARY, "VK-HDFCBK", "Rs.400.00 debited from A/c XX4821. Note: previous Rs.400 attempt failed.", 1, conf, 40000, debit, acct = "4821"))
        add(sms("X103", Subset.ORDINARY, "VK-HDFCBK", "Rs.1000.00 refund credited to A/c XX4821. Original purchase Rs.2500.00.", 1, conf, 100000, credit, TransactionStatus.REFUNDED, acct = "4821"))
        add(sms("X104", Subset.ORDINARY, "VK-HDFCBK", "Rs.200 cashback received for Rs.2000 purchase on Card XX4821.", 1, conf, 20000, credit, acct = "4821"))
        add(sms("X105", Subset.ORDINARY, "VK-HDFCBK", "Rs.1200 debited from A/c XX4821. Rs.100 cashback will be credited next week.", 1, conf, 120000, debit, acct = "4821"))
        add(sms("X106", Subset.ORDINARY, "VK-HDFCBK", "Rs.500 debited from A/c XX4821 on 20-11-26. Ref: 624571793010", 1, conf, 50000, debit, acct = "4821"))
        add(sms("X107", Subset.NEGATIVE, "VK-HDFCBK", "Your request for Rs.5000 loan was approved.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X108", Subset.NEGATIVE, "VK-HDFCBK", "Rs.1500 bonus points added to rewards wallet.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("X109", Subset.NEGATIVE, "VK-HDFCBK", "Standing instruction alert: Rs.2000 debit due on 1 Dec.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("X110", Subset.AMBIGUOUS, "VK-HDFCBK", "Rs.750 disputed on Card XX4821.", 0, rej, reason = "DIRECTION_UNKNOWN"))

        // Multi-event expanded (X111-X130)
        add(sms("X111", Subset.MULTI_EVENT, "VK-HDFCBK", "• Paid Rs.120 to Tea\n• Paid Rs.380 to Lunch", 2, conf, 12000, debit))
        add(sms("X112", Subset.MULTI_EVENT, "VK-HDFCBK", "1) Rs.400 debited to Uber\n2) Rs.600 debited to Ola", 2, conf, 40000, debit))
        add(notif("X113", Subset.MULTI_EVENT, phonepe, "Paid ₹250 to Cafe\nPaid ₹450 to Grocery\nTotal spent ₹700 today", 2, conf, 25000, debit))
        add(notif("X114", Subset.MULTI_EVENT, gpay, "Paid ₹100 to Store\nPaid ₹200 to Bakery\nAvl Bal Rs.5000", 2, conf, 10000, debit))
        add(sms("X115", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.500 debited from A/c X1111; Rs.200 credited to A/c X2222", 2, conf, 50000, debit))
        add(sms("X116", Subset.MULTI_EVENT, "VK-HDFCBK", "A/c X1111 debited Rs.1000.00. A/c X2222 debited Rs.500.00.", 2, conf, 100000, debit))
        add(sms("X117", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.800 spent on Card XX4821 and Rs.300 spent on Card XX1092", 2, conf, 80000, debit))
        add(sms("X118", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.500 debited from A/c XX4821\nRs.500 will be debited tomorrow", 1, conf, 50000, debit))
        add(sms("X119", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.500 debited from A/c XX4821\n482910 is your OTP for Rs.500", 1, conf, 50000, debit))
        add(sms("X120", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.500 debited from A/c XX4821\nPayment failed for Rs.200", 1, conf, 50000, debit))
        add(sms("X121", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.500 debited from A/c XX4821\nRs.100 refunded to A/c XX4821", 2, conf, 50000, debit))
        add(sms("X122", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.300 paid to Swiggy\nRs.30 fee charged on A/c XX4821", 2, conf, 30000, debit))
        add(sms("X123", Subset.MULTI_EVENT, "VK-HDFCBK", "Paid Rs.500 to Amazon and Paid Rs.250 to Myntra", 2, conf, 50000, debit))
        add(sms("X124", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.1000 withdrawn from A/c XX4821. Avl Bal 14000.00. Never share OTP.", 1, conf, 100000, debit, acct = "4821", sec = mapOf(bal to 1400000)))
        add(sms("X125", Subset.MULTI_EVENT, "VK-HDFCBK", "A/c XX4821 credited Rs.5000.00 by Salary. Avl Bal 25000.00. Credit limit 100000.00", 1, conf, 500000, credit, acct = "4821", sec = mapOf(bal to 2500000, lim to 10000000)))
        add(sms("X126", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.450 paid to Bistro\nRs.50 cashback credited to A/c XX4821", 2, conf, 45000, debit))
        add(sms("X127", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.1500 debited from A/c XX4821 on 20-11-26. Rs.1500 credited to A/c XX1092 on 20-11-26.", 2, conf, 150000, debit))
        add(sms("X128", Subset.MULTI_EVENT, "VK-HDFCBK", "1. Rs.250.00 credited to A/c XX4821\n2. Rs.750.00 debited from A/c XX4821", 2, conf, 25000, credit))
        add(sms("X129", Subset.MULTI_EVENT, "VK-HDFCBK", "Rs.999 debited from A/c XX4821 for Netflix. You saved Rs.200.", 1, conf, 99900, debit, acct = "4821"))
        add(sms("X130", Subset.MULTI_EVENT, "VK-HDFCBK", "Paid Rs.100 to Bus and Rs.100 to Metro on 20-11-26", 2, conf, 10000, debit))

        // ============================================================
        // PART 3: 40 Held-Out Wording Variations (H01-H40)
        // ============================================================
        add(sms("H01", Subset.HELD_OUT, "AD-IPPB", "Amt Rs.412.50 Dr from A/c X2959 via UPI to FreshMart dt 21-11-26 Avl.Bal 890.25 -IPPB", 1, conf, 41250, debit, acct = "2959", sec = mapOf(bal to 89025)))
        add(sms("H02", Subset.HELD_OUT, "VK-HDFCBK", "Your savings A/c XX4821 was charged INR 680.00 at Apollo. Closing Bal 4120.00", 1, conf, 68000, debit, acct = "4821", sec = mapOf(bal to 412000)))
        add(sms("H03", Subset.HELD_OUT, "AX-ICICIB", "Bal: 21500.00. Dear Customer, Rs.1,340.00 debited from XX1092 at DMart.", 1, conf, 134000, debit, acct = "1092", sec = mapOf(bal to 2150000)))
        add(sms("H04", Subset.HELD_OUT, "VK-SBIUPI", "Txn of Rs 275.00 debited frm A/c X7788 Rem bal 3000.00", 1, conf, 27500, debit, acct = "7788", sec = mapOf(bal to 300000)))
        add(sms("H05", Subset.HELD_OUT, "JD-AXISBK", "Spent Rs.3,499/- on Card XX5566 at Lifestyle. Avl Limit 96,501.00. Due date is 10 Dec.", 1, conf, 349900, debit, acct = "5566", sec = mapOf(lim to 9650100)))
        add(sms("H06", Subset.HELD_OUT, "VK-HDFCBK", "Alert: Rs 999 deducted from A/c XX4821 for 30 days pass. Do not share OTP.", 1, conf, 99900, debit, acct = "4821"))
        add(sms("H07", Subset.HELD_OUT, "VK-HDFCBK", "Rs 5.2 lakh credited to A/c XX4821 via NEFT", 1, conf, 52000000, credit, acct = "4821"))
        add(sms("H08", Subset.HELD_OUT, "VK-HDFCBK", "1250/- INR debited from A/c XX4821", 1, conf, 125000, debit, acct = "4821"))
        add(sms("H09", Subset.HELD_OUT, "VK-HDFCBK", "Rs.12000.00 salary credited to A/c XX4821. Cashback promo coming soon!", 1, conf, 1200000, credit, acct = "4821"))
        add(sms("H10", Subset.HELD_OUT, "VK-HDFCBK", "Rs.450 debited from A/c XX4821. Apply now for instant loan up to Rs.2 lakh.", 1, conf, 45000, debit, acct = "4821"))
        add(sms("H11", Subset.HELD_OUT, "VK-HDFCBK", "Your A/c XX4821 will be charged Rs.899 on 1 Dec.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("H12", Subset.HELD_OUT, "VK-HDFCBK", "Rs.1,200 will be reversed to Card XX4821 within 3-5 working days.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("H13", Subset.HELD_OUT, "VK-HDFCBK", "A refund of Rs.750 will be credited to your account shortly.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("H14", Subset.HELD_OUT, "VK-HDFCBK", "Collect request received for Rs.999 from unknown@upi.", 0, rej, reason = "PAYMENT_REQUEST"))
        add(sms("H15", Subset.HELD_OUT, "VK-HDFCBK", "Your OTP is 654321 for Rs.2,400 purchase at Amazon. Never share it.", 0, rej, reason = "OTP_ONLY"))
        add(sms("H16", Subset.HELD_OUT, "VK-HDFCBK", "Mandate registered for Rs.199 monthly auto-debit.", 0, rej, reason = "INFORMATIONAL"))
        add(sms("H17", Subset.HELD_OUT, "VK-HDFCBK", "Upcoming EMI of Rs.6,500 scheduled on 03 Dec.", 0, rej, reason = "FUTURE_TRANSACTION"))
        add(sms("H18", Subset.HELD_OUT, "VK-HDFCBK", "Get Rs.100 off when paid with Axis Card. Offer ends Sunday.", 0, rej, reason = "PROMOTIONAL"))
        add(sms("H19", Subset.HELD_OUT, "VK-HDFCBK", "Card XX4821 min due 1500.00 total due 30000.00 pay by 12 Dec", 0, rej, reason = "INFORMATIONAL"))
        add(sms("H20", Subset.HELD_OUT, "VK-HDFCBK", "Rs.600 debit failed at POS. No money was deducted.", 0, rej, reason = "FAILED_TRANSACTION"))
        add(sms("H21", Subset.HELD_OUT, "VK-HDFCBK", "POS debit declined for Rs.1,800 on Card XX4821.", 0, rej, reason = "FAILED_TRANSACTION"))
        add(sms("H22", Subset.HELD_OUT, "VK-HDFCBK", "Rs.2500.00 withdrawn from ATM. Bal 12500.00", 1, conf, 250000, debit, sec = mapOf(bal to 1250000)))
        add(sms("H23", Subset.HELD_OUT, "VK-HDFCBK", "Rs.899 paid to Hotstar inclusive of Rs.137 GST", 1, conf, 89900, debit, sec = mapOf(tax to 13700)))
        add(sms("H24", Subset.HELD_OUT, "VK-HDFCBK", "Rs.1500 paid to BookMyShow with Rs.50 convenience fee", 1, conf, 150000, debit, sec = mapOf(fee to 5000)))
        add(sms("H25", Subset.HELD_OUT, "VK-HDFCBK", "Rs.1000 paid to Nykaa, earned Rs.100 cashback", 1, conf, 100000, debit, sec = mapOf(cb to 10000)))
        add(sms("H26", Subset.HELD_OUT, "VK-HDFCBK", "Rs.2,500 debited from A/c XX4821. Cashback of Rs.250 will be credited later.", 1, conf, 250000, debit, acct = "4821"))
        add(sms("H27", Subset.HELD_OUT, "VK-HDFCBK", "UPI/DR/777888999000/BLINKIT Rs.280.00 A/c XX4821", 1, conf, 28000, debit, acct = "4821"))
        add(sms("H28", Subset.HELD_OUT, "VK-HDFCBK", "UPI/CR/777888999001/AMIT Rs.420.00 A/c XX4821", 1, conf, 42000, credit, acct = "4821"))
        add(sms("H29", Subset.HELD_OUT, "VK-HDFCBK", "Rs.350.00 refunded to A/c XX4821 (previous attempt failed).", 1, conf, 35000, credit, TransactionStatus.REFUNDED, acct = "4821"))
        add(sms("H30", Subset.HELD_OUT, "VK-HDFCBK", "Rs.900.00 credited back to your A/c XX4821 as reversal.", 1, conf, 90000, credit, TransactionStatus.REVERSED, acct = "4821"))
        add(sms("H31", Subset.HELD_OUT, "VK-HDFCBK", "Rs.500.00 payment failed but amount debited from A/c XX4821.", 1, rev, 50000, debit, TransactionStatus.FAILED, acct = "4821"))
        add(sms("H32", Subset.HELD_OUT, "VK-HDFCBK", "Rs.1200.00 deducted from A/c XX4821. Current balance 8800.00.", 1, conf, 120000, debit, acct = "4821", sec = mapOf(bal to 880000)))
        add(sms("H33", Subset.HELD_OUT, "VK-HDFCBK", "INR 500.00 deposited into A/c XX4821 Remaining bal 5500.00", 1, conf, 50000, credit, acct = "4821", sec = mapOf(bal to 550000)))
        add(notif("H34", Subset.HELD_OUT, phonepe, "Paid ₹180 to TeaStall\nPaid ₹320 to Bakery", 2, conf, 18000, debit))
        add(notif("H35", Subset.HELD_OUT, gpay, "Paid ₹600 to Zomato.\nYou spent ₹1,800 this week.", 1, conf, 60000, debit))
        add(sms("H36", Subset.HELD_OUT, "VK-HDFCBK", "Rs.499.00 charged on Card XX4821. Security alert: if not you call 1800.", 1, conf, 49900, debit, acct = "4821"))
        add(sms("H37", Subset.HELD_OUT, "VK-HDFCBK", "A/c XX4821 debited Rs.700.00. Eligible for pre-approved card upgrade.", 1, conf, 70000, debit, acct = "4821"))
        add(sms("H38", Subset.HELD_OUT, "VK-HDFCBK", "Rs.120.50 debited from A/c XX4821. Rs.50 will be refunded if order cancelled.", 1, conf, 12050, debit, acct = "4821"))
        add(sms("H39", Subset.HELD_OUT, "VK-HDFCBK", "Rs.350.00 transferred from A/c XX4821. Avl bal 1200.50.", 1, conf, 35000, debit, acct = "4821", sec = mapOf(bal to 120050)))
        add(sms("H40", Subset.HELD_OUT, "VK-HDFCBK", "0.75 rupees debited from A/c XX4821 for test.", 1, conf, 75, debit, acct = "4821"))
    }

    @Test
    fun runFull320ScenarioCorpusAndRecordMetrics() {
        val corpus = buildCorpus()
        assertTrue("Corpus must contain >= 300 scenarios, got ${corpus.size}", corpus.size >= 300)

        var expectedPositiveScenarios = 0
        var detectedGenuine = 0
        var missedGenuine = 0
        var falseConfirmed = 0
        var confirmedTotal = 0
        var confirmedTruePositive = 0
        var exactAmountOk = 0
        var exactAmountDenom = 0
        var wrongAmount = 0
        var dirOk = 0
        var dirDenom = 0
        var statusOk = 0
        var statusDenom = 0
        var reviewRouted = 0
        var incorrectlyRejected = 0
        var incorrectlyDuplicated = 0

        val subsetStats = Subset.entries.associateWith { mutableMapOf<String, Int>() }
        val csv = StringBuilder("id,subset,audit150,expCount,expDisp,expPaise,actCount,actDisp,actPaise,actDir,actStatus,pass\n")

        for (s in corpus) {
            val captured = CapturedNotificationInfo(
                packageName = s.sender,
                notificationKey = if (s.isSms) "sms_${s.id}" else "notif_${s.id}",
                postTime = fixedReceiptMillis,
                title = s.sender,
                text = s.body,
                category = if (s.isSms) "sms" else "payment"
            )
            val analysis = TransactionAnalysis.analyze(captured, TransactionAnalysis.Mode.DIRECT)
            val validated = when (analysis) {
                is TransactionAnalysis.Candidates -> analysis.items
                is TransactionAnalysis.Ignored -> emptyList()
            }
            val confirmed = validated.filter { it.validationState == ValidationState.ACCEPTABLE }
            val review = validated.filter { it.validationState == ValidationState.NEEDS_REVIEW }
            val active = confirmed + review
            val actDisp = when {
                confirmed.isNotEmpty() -> Disposition.CONFIRMED
                review.isNotEmpty() -> Disposition.REVIEW
                else -> Disposition.REJECTED
            }
            val first = active.firstOrNull()?.candidate

            if (review.isNotEmpty() && confirmed.isEmpty()) reviewRouted++

            val expIsPositive = s.expectedEventCount > 0 && s.expectedDisposition == Disposition.CONFIRMED
            val expIsNegative = s.expectedEventCount == 0 && s.expectedDisposition == Disposition.REJECTED

            if (expIsPositive) {
                expectedPositiveScenarios++
                if (confirmed.isNotEmpty()) detectedGenuine++ else missedGenuine++
                if (actDisp == Disposition.REJECTED) incorrectlyRejected++
                if (active.size > s.expectedEventCount) incorrectlyDuplicated++
            }
            if (confirmed.isNotEmpty()) {
                confirmedTotal++
                if (expIsPositive) confirmedTruePositive++
                if (expIsNegative || s.expectedDisposition == Disposition.REVIEW) falseConfirmed++
            }
            if (s.expectedAmountPaise != null && expIsPositive) {
                exactAmountDenom++
                val actPaise = first?.amount?.toPaiseOrNull()
                if (actPaise == s.expectedAmountPaise) exactAmountOk++ else wrongAmount++
            }
            if (s.expectedDirection != null && expIsPositive) {
                dirDenom++
                if (first?.direction == s.expectedDirection) dirOk++
            }
            if (s.expectedStatus != null && expIsPositive) {
                statusDenom++
                if (first?.status == s.expectedStatus) statusOk++
            }

            val dispMatch = actDisp == s.expectedDisposition
            val countMatch = if (s.expectedDisposition == Disposition.REJECTED) active.isEmpty() else active.size == s.expectedEventCount
            val amtMatch = s.expectedAmountPaise == null || first?.amount?.toPaiseOrNull() == s.expectedAmountPaise
            val dirMatch = s.expectedDirection == null || first?.direction == s.expectedDirection
            val stMatch = s.expectedStatus == null || first?.status == s.expectedStatus
            val pass = dispMatch && countMatch && amtMatch && dirMatch && stMatch

            val st = subsetStats.getValue(s.subset)
            st["total"] = (st["total"] ?: 0) + 1
            st["pass"] = (st["pass"] ?: 0) + (if (pass) 1 else 0)
            if (expIsPositive && confirmed.isEmpty()) st["missed"] = (st["missed"] ?: 0) + 1
            if ((expIsNegative || s.expectedDisposition == Disposition.REVIEW) && confirmed.isNotEmpty()) {
                st["falseConf"] = (st["falseConf"] ?: 0) + 1
            }

            csv.append("${s.id},${s.subset},${s.auditBaselineRef},${s.expectedEventCount},${s.expectedDisposition},${s.expectedAmountPaise ?: ""},${active.size},$actDisp,${first?.amount?.toPaiseOrNull() ?: ""},${first?.direction ?: ""},${first?.status ?: ""},$pass\n")
        }

        val outFile = File("build/phase18_corpus_results.csv")
        outFile.parentFile?.mkdirs()
        outFile.writeText(csv.toString())

        val recall = if (expectedPositiveScenarios > 0) 100.0 * detectedGenuine / expectedPositiveScenarios else 0.0
        val precision = if (confirmedTotal > 0) 100.0 * confirmedTruePositive / confirmedTotal else 0.0
        val amtAcc = if (exactAmountDenom > 0) 100.0 * exactAmountOk / exactAmountDenom else 0.0
        val dirAcc = if (dirDenom > 0) 100.0 * dirOk / dirDenom else 0.0
        val stAcc = if (statusDenom > 0) 100.0 * statusOk / statusDenom else 0.0
        val revRate = 100.0 * reviewRouted / corpus.size

        val summary = buildString {
            appendLine("PHASE18_CORPUS_METRICS total=${corpus.size} audit150=${corpus.count { it.auditBaselineRef }}")
            appendLine("  recall=$detectedGenuine/$expectedPositiveScenarios (${"%.2f".format(recall)}%)")
            appendLine("  precision=$confirmedTruePositive/$confirmedTotal (${"%.2f".format(precision)}%)")
            appendLine("  exactAmount=$exactAmountOk/$exactAmountDenom (${"%.2f".format(amtAcc)}%) wrongAmount=$wrongAmount")
            appendLine("  direction=$dirOk/$dirDenom (${"%.2f".format(dirAcc)}%)")
            appendLine("  status=$statusOk/$statusDenom (${"%.2f".format(stAcc)}%)")
            appendLine("  falseConfirmed=$falseConfirmed missedGenuine=$missedGenuine")
            appendLine("  reviewRouted=$reviewRouted/${corpus.size} (${"%.2f".format(revRate)}%)")
            appendLine("  incorrectlyRejected=$incorrectlyRejected incorrectlyDuplicated=$incorrectlyDuplicated")
            for (sub in Subset.entries) {
                val st = subsetStats.getValue(sub)
                appendLine("  subset[$sub]: pass=${st["pass"] ?: 0}/${st["total"] ?: 0} missed=${st["missed"] ?: 0} falseConf=${st["falseConf"] ?: 0}")
            }
        }
        File("build/phase18_corpus_summary.txt").writeText(summary)
        println(summary)
    }
}
