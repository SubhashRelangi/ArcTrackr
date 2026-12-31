package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionAnalysis
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.8.6 — Fresh Independent 150-Scenario English Validation Set (FROZEN before evaluation!).
 * Completely disjoint from the 320-scenario Phase 1.8.1 corpus — never tuned against.
 */
class Phase18FreshValidationSetTest {

    private lateinit var originalTz: TimeZone
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private val fixedClock: Long by lazy {
        Calendar.getInstance(ist).apply {
            set(2026, Calendar.DECEMBER, 15, 11, 15, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    data class FreshCase(
        val id: String,
        val category: String,
        val sender: String,
        val body: String,
        val isSms: Boolean,
        val expConfirmed: Boolean,
        val expPaise: Long? = null,
        val expDir: TransactionDirection? = null
    )

    @Before fun setUp() { originalTz = TimeZone.getDefault(); TimeZone.setDefault(ist) }
    @After fun tearDown() { TimeZone.setDefault(originalTz) }

    private fun buildFresh150(): List<FreshCase> = buildList {
        val banks = listOf("VK-HDFCBK", "AX-ICICIB", "AD-SBISMS", "JD-AXISBK", "AD-IPBMSG", "AD-PNBSMS", "AD-CANBNK", "AD-BOBSMS", "AD-KOTAKB", "AD-FEDBNK")
        val upiApps = listOf("com.google.android.apps.nbu.paisa.user", "com.phonepe.app", "net.one97.paytm", "in.amazon.mShop.android.shopping", "in.org.npci.upiapp")
        val debit = TransactionDirection.DEBIT
        val credit = TransactionDirection.CREDIT

        // 1-40: Fresh confirmed bank debits with varied Indian phrasings
        val debitTemplates = listOf(
            "Dear Member, Rs.%d.00 has been debited from A/c XX%04d towards Store%d on 15-Dec-26. Avl Bal %d.50",
            "INR %d.00 spent on Card XX%04d at Vendor%d. Avl Lmt %d.00. Never share OTP.",
            "Your A/c XX%04d is debited for Rs %d.00 on 15-12-26 for Merchant%d. Closing Bal %d.00",
            "Paid Rs.%d.00 via UPI from A/c XX%04d to Shop%d. Rem Bal %d.25. Due date is 05 Jan."
        )
        for (i in 1..40) {
            val amt = 120 + i * 17
            val acc = 1100 + i
            val bal = 5000 + i * 10
            val body = when ((i - 1) % 4) {
                0 -> debitTemplates[0].format(amt, acc, i, bal)
                1 -> debitTemplates[1].format(amt, acc, i, bal)
                2 -> debitTemplates[2].format(acc, amt, i, bal)
                else -> debitTemplates[3].format(amt, acc, i, bal)
            }
            add(FreshCase("FV%03d".format(i), "DEBIT", banks[i % banks.size], body, true, true, amt * 100L, debit))
        }

        // 41-65: Fresh confirmed credits
        for (i in 41..65) {
            val amt = 500 + i * 25
            val acc = 2200 + i
            val body = when (i % 3) {
                0 -> "A/c XX$acc credited with Rs.$amt.00 by Client$i on 15-12-26. Avl Bal ${amt + 1000}.00"
                1 -> "INR $amt.00 deposited into A/c XX$acc at Branch$i. Do not share OTP."
                else -> "Rs.$amt.00 received from Peer$i into A/c XX$acc via IMPS."
            }
            add(FreshCase("FV%03d".format(i), "CREDIT", banks[i % banks.size], body, true, true, amt * 100L, credit))
        }

        // 66-85: Fresh confirmed UPI app notifications
        for (i in 66..85) {
            val amt = 45 + i * 9
            val body = if (i % 2 == 0) "Paid ₹$amt to Mart$i" else "Received ₹$amt from Friend$i"
            add(FreshCase("FV%03d".format(i), "UPI_NOTIF", upiApps[i % upiApps.size], body, false, true, amt * 100L, if (i % 2 == 0) debit else credit))
        }

        // 86-125: Fresh NEGATIVE cases (must produce ZERO confirmed transactions!)
        val negatives = listOf(
            "Your A/c XX4821 will be debited Rs.950 tomorrow for SIP.",
            "Rs.400 will be refunded to your card within 5 business days.",
            "Collect request received for Rs.1,500 from seller@ybl.",
            "Payment request of Rs.800 received from demo@okaxis.",
            "738291 is your OTP for Rs.3,200 online purchase. Do not share.",
            "One Time Password 112233 for Rs.650 transaction.",
            "Debit transaction of Rs.700 failed at terminal.",
            "Card purchase of Rs.1,999 declined due to limit exceeded.",
            "Scheduled auto-debit of Rs.349 on 20 Dec 2026.",
            "E-mandate has been registered for Rs.499 monthly.",
            "Minimum due Rs.1,200, total due Rs.18,500 on Card XX4821.",
            "Outstanding bill Rs.6,400 due by 22 Dec.",
            "Flat Rs.250 off when paid with ICICI card. Use code WIN250.",
            "Pre-approved loan of Rs.3,00,000 ready. Apply now!",
            "New login detected on device Android 15.",
            "Monthly statement for Nov 2026 is ready for download.",
            "Available balance in A/c XX4821 is Rs.22,100.00",
            "Order #889900 has been shipped via courier.",
            "Pay Rs.1,000 and receive Rs.150 voucher.",
            "Refund of Rs.450 initiated; expected within 7 days."
        )
        for (i in 86..125) {
            val tmpl = negatives[(i - 86) % negatives.size]
            val body = if (i >= 106) "$tmpl (Ref ${600000000000L + i})" else tmpl
            add(FreshCase("FV%03d".format(i), "NEGATIVE", banks[i % banks.size], body, true, false))
        }

        // 126-140: Fresh ambiguous / contradictory cases (must NOT confirm!)
        val ambiguous = listOf(
            "A/c XX4821 debited Rs.450 and credited Rs.450",
            "Rs.600 reversal initiated on A/c XX4821",
            "Payment failed but Rs.420 debited from A/c XX4821",
            "Rs.750 payment is pending bank confirmation",
            "Rs.300 transaction status unknown on A/c XX4821"
        )
        for (i in 126..140) {
            add(FreshCase("FV%03d".format(i), "AMBIGUOUS", banks[i % banks.size], ambiguous[(i - 126) % ambiguous.size], true, false))
        }

        // 141-150: Fresh inline fee/tax/lakh/decimal variations
        val special = listOf(
            FreshCase("FV141", "NUMERIC", "VK-HDFCBK", "Paid Rs.800 including Rs.20 fee to Vendor141", true, true, 80000, debit),
            FreshCase("FV142", "NUMERIC", "VK-HDFCBK", "Paid Rs.1000 + Rs.180 GST to Vendor142", true, true, 100000, debit),
            FreshCase("FV143", "NUMERIC", "VK-HDFCBK", "Rs 2.5 lakh debited from A/c XX4821 for lease", true, true, 25000000, debit),
            FreshCase("FV144", "NUMERIC", "VK-HDFCBK", "750/- INR credited to A/c XX4821", true, true, 75000, credit),
            FreshCase("FV145", "NUMERIC", "AD-IPBMSG", "Avl Bal 500.00 A/C X2959 Debit Rs.220.00 to Store145", true, true, 22000, debit),
            FreshCase("FV146", "NUMERIC", "VK-HDFCBK", "0.25 rupees credited to A/c XX4821", true, true, 25, credit),
            FreshCase("FV147", "NUMERIC", "VK-HDFCBK", "Rs.123.456 debited from A/c XX4821", true, false),
            FreshCase("FV148", "NUMERIC", "VK-HDFCBK", "Amount -Rs.250.00 posted on A/c XX4821", true, false),
            FreshCase("FV149", "NUMERIC", "VK-HDFCBK", "Rs.450.00 debited from A/c XX4821. Eligible for personal loan.", true, true, 45000, debit),
            FreshCase("FV150", "NUMERIC", "VK-HDFCBK", "Rs.550.00 debited successfully. Cashback will be credited in 3 days.", true, true, 55000, debit)
        )
        addAll(special)
    }

    @Test
    fun evaluateFreshFrozen150ScenarioSet() {
        val cases = buildFresh150()
        assertTrue(cases.size == 150)
        var tp = 0; var fn = 0; var fp = 0; var tn = 0; var amtOk = 0; var amtDenom = 0; var dirOk = 0; var dirDenom = 0
        val csv = StringBuilder("id,category,expConfirmed,expPaise,expDir,actConfirmed,actPaise,actDir,match\n")

        for (c in cases) {
            val res = TransactionAnalysis.analyze(
                CapturedNotificationInfo(c.sender, if (c.isSms) "sms_${c.id}" else "notif_${c.id}", fixedClock, c.sender, c.body, category = if (c.isSms) "sms" else "payment"),
                TransactionAnalysis.Mode.DIRECT
            )
            val confirmed = (res as? TransactionAnalysis.Candidates)?.items
                ?.filter { it.validationState == ValidationState.ACCEPTABLE }.orEmpty()
            val actConf = confirmed.isNotEmpty()
            val first = confirmed.firstOrNull()?.candidate
            if (c.expConfirmed) {
                if (actConf) tp++ else fn++
                if (c.expPaise != null) { amtDenom++; if (first?.amount?.toPaiseOrNull() == c.expPaise) amtOk++ }
                if (c.expDir != null) { dirDenom++; if (first?.direction == c.expDir) dirOk++ }
            } else {
                if (actConf) fp++ else tn++
            }
            val match = (actConf == c.expConfirmed) &&
                (!c.expConfirmed || c.expPaise == null || first?.amount?.toPaiseOrNull() == c.expPaise) &&
                (!c.expConfirmed || c.expDir == null || first?.direction == c.expDir)
            csv.append("${c.id},${c.category},${c.expConfirmed},${c.expPaise ?: ""},${c.expDir ?: ""},$actConf,${first?.amount?.toPaiseOrNull() ?: ""},${first?.direction ?: ""},$match\n")
        }

        File("build/phase18_fresh150_results.csv").apply { parentFile?.mkdirs(); writeText(csv.toString()) }
        val summary = "FRESH150 tp=$tp fn=$fn fp=$fp tn=$tn recall=${"%.2f".format(100.0 * tp / (tp + fn))}% precision=${"%.2f".format(if (tp + fp > 0) 100.0 * tp / (tp + fp) else 0.0)}% amt=$amtOk/$amtDenom dir=$dirOk/$dirDenom"
        File("build/phase18_fresh150_summary.txt").writeText(summary + "\n")
        println(summary)
        // Strict safety invariant: zero false confirmed entries on the frozen fresh negative/ambiguous set!
        assertTrue("Expected zero false positives on fresh frozen validation set, got fp=$fp", fp == 0)
    }
}
