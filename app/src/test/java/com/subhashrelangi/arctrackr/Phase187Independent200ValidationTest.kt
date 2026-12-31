package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.engine.pipeline.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.TimeZone
import kotlin.math.roundToLong

/**
 * Phase 1.8.7 — NEW Untouched Independent 200-Scenario Evaluation Dataset.
 *
 * FROZEN BEFORE FINAL EVALUATION. Do NOT tune production behavior against this dataset.
 * Contains 200 English synthetic scenarios across 56 distinct wording families (positive,
 * negative, ambiguous, multi-event, adversarial numeric, informational footers, and Indian banks).
 * Outputs machine-readable CSV to MDFiles/phase187_results/independent_200.csv.
 */
class Phase187Independent200ValidationTest {

    private lateinit var originalTz: TimeZone
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private val fixedClock = 1798648440000L // 2026-12-30 22:04 IST

    private data class EvalCase(
        val id: String,
        val family: String,
        val subset: String, // CONFIRMED, NEGATIVE, AMBIGUOUS, MULTI_EVENT
        val sender: String,
        val text: String,
        val isApp: Boolean,
        val expConfirmedCount: Int,
        val expPrimaryPaise: Long? = null,
        val expDir: TransactionDirection? = null,
        val expStatus: TransactionStatus? = null,
        val expMerchant: String? = null,
        val expAcct: String? = null
    )

    @Before fun setUp() { originalTz = TimeZone.getDefault(); TimeZone.setDefault(ist) }
    @After fun tearDown() { TimeZone.setDefault(originalTz) }

    private fun buildIndependent200(): List<EvalCase> {
        val d = TransactionDirection.DEBIT
        val c = TransactionDirection.CREDIT
        val s = TransactionStatus.SUCCESS
        val ref = TransactionStatus.REFUNDED
        val rev = TransactionStatus.REVERSED
        val list = mutableListOf<EvalCase>()

        fun pos(id: String, fam: String, snd: String, body: String, paise: Long, dir: TransactionDirection,
                stat: TransactionStatus? = null, merch: String? = null, acct: String? = null, isApp: Boolean = false) {
            list.add(EvalCase(id, fam, "CONFIRMED", snd, body, isApp, 1, paise, dir, stat, merch, acct))
        }
        fun neg(id: String, fam: String, snd: String, body: String, isApp: Boolean = false) {
            list.add(EvalCase(id, fam, "NEGATIVE", snd, body, isApp, 0))
        }
        fun amb(id: String, fam: String, snd: String, body: String, isApp: Boolean = false) {
            list.add(EvalCase(id, fam, "AMBIGUOUS", snd, body, isApp, 0))
        }
        fun multi(id: String, fam: String, snd: String, body: String, cnt: Int, firstPaise: Long, firstDir: TransactionDirection, isApp: Boolean = false) {
            list.add(EvalCase(id, fam, "MULTI_EVENT", snd, body, isApp, cnt, firstPaise, firstDir))
        }

        // 1–30: Varied bank debits (30 distinct wording families!)
        pos("I001", "F01_hdfc_alert_debit", "VK-HDFCBK", "Alert: Rs 649.00 deducted from A/c **4120 on 12-12-26 for BigBasket. Avl Bal Rs 12,350.00.", 64900, d, null, "BigBasket", "4120")
        pos("I002", "F02_sbi_pos_purchase", "AD-SBISMS", "Dear Customer, INR 1,299.50 spent at Reliance Smart via Debit Card XX7811 on 14Dec26. Bal: INR 8,900.25", 129950, d, null, "Reliance Smart", "7811")
        pos("I003", "F03_icici_neft_out", "AX-ICICIB", "ICICI Bank Acct XX3309 debited for Rs.15,000.00 on 18-Dec-26; HomeRent credited. NEFT Ref N35226100991.", 1500000, d, null, null, "3309")
        pos("I004", "F04_axis_card_footer_due", "JD-AXISBK", "Thank you for using Axis Bank Card XX6642 for INR 2,140.00 at Decathlon. Avl Lmt INR 77,860.00. Due date is 05 Jan.", 214000, d, null, "Decathlon", "6642")
        pos("I005", "F05_kotak_upi_vpa_debit", "VM-KOTAKB", "Sent Rs.285.00 from Kotak Bank AC X9401 to chaiwala@okhdfcbank on 19-12-26. UPI Ref 635390112233.", 28500, d, null, null, "9401")
        pos("I006", "F06_pnb_standing_debit", "AD-PNBSMS", "Your PNB A/c XXXXXX5510 is debited with Rs.999.00 on 02-12-26 towards Gym Club. Clear Bal Rs.14,201.00.", 99900, d, null, "Gym Club", "5510")
        pos("I007", "F07_bob_atm_cash", "AD-BOBSMS", "Cash withdrawal of Rs.4,000.00 made on A/c XX2218 at Gandhi Nagar ATM. Avl bal Rs.9,800.00. Never share PIN.", 400000, d, null, null, "2218")
        pos("I008", "F08_canara_imps_debit", "AD-CANBNK", "Rs.3,250.00 debited from A/c XX8831 on 11-12-26 via IMPS. Info: Ramesh. Ref 634512345678.", 325000, d, null, null, "8831")
        pos("I009", "F09_union_sms_debit", "AD-UBIN", "A/c *6012 Debited for Rs:740.00 on 10-12-2026 by UPI to FreshBakes. Avl Bal Rs:6,120.50", 74000, d, null, "FreshBakes", "6012")
        pos("I010", "F10_ippb_no_curr_bal", "AD-IPBMSG", "A/C X2959 Debit Rs.175.00 for UPI to MetroRail on 16-12-26 Ref 635011229900 Avl Bal 1425.75 -IPPB", 17500, d, null, "MetroRail", "2959")
        pos("I011", "F11_boi_auto_debit", "AD-BOISMS", "BOI A/c XX1445 debited Rs 599.00 on 05-12-26 for Broadband Bill. Statement generated for Nov.", 59900, d, null, "Broadband Bill", "1445")
        pos("I012", "F12_idbi_pos_card", "AD-IDBIBK", "INR 860.00 charged on IDBI Card XX3019 at BookHaven on 13-12-26. Never share OTP or CVV.", 86000, d, null, "BookHaven", "3019")
        pos("I013", "F13_fed_online_pay", "AD-FEDBNK", "Federal Bank: Rs.1,450.00 paid to MedPlus from A/c XX7712 on 15-12-26. Bal Rs.21,300.00.", 145000, d, null, "MedPlus", "7712")
        pos("I014", "F14_indian_bank_debit", "AD-INDIANB", "Your A/c XX5190 is debited Rs.420.00 on 17-12-26. Payment due on card 05 Jan ignored.", 42000, d, null, null, "5190")
        pos("I015", "F15_airtel_pb_debit", "AD-AIRTELPB", "Rs.199.00 debited from Airtel Payments Bank A/c XX8420 to CloudStorage. Closing Bal Rs.650.00.", 19900, d, null, "CloudStorage", "8420")
        pos("I016", "F16_paytm_pb_debit", "AD-PAYTMB", "Paytm Payments Bank A/c XX4311 debited Rs.95.00 to TeaStall. UPI Ref 635100998877.", 9500, d, null, "TeaStall", "4311")
        pos("I017", "F17_apgb_debit", "AD-APGB", "APGB A/c X9020 debited Rs.530.00 on 20-12-26 to KiranaStore. Avl.Bal 4200.00.", 53000, d, null, "KiranaStore", "9020")
        pos("I018", "F18_indusind_spend", "AD-INDUSB", "IndusInd Card XX1928 spent INR 4,800.00 at Indigo Airlines. Avl credit limit INR 95,200.00.", 480000, d, null, "Indigo Airlines", "1928")
        pos("I019", "F19_idfc_txn_footer", "AD-IDFCFB", "INR 310.00 debited from A/c XX6114 at CafeCoffee. Eligible for instant personal loan up to Rs.5 lakh.", 31000, d, null, "CafeCoffee", "6114")
        pos("I020", "F20_yes_bank_debit", "AD-YESBNK", "YES BANK A/c XX2580 debited for INR 1,875.00 towards Electricity. Pay before 28 Dec for rewards.", 187500, d, null, "Electricity", "2580")
        pos("I021", "F21_rbl_card_min_due", "AD-RBLBNK", "Rs.2,300.00 spent on RBL Card XX9910 at Lifestyle. Minimum amount due Rs.500.00 on 08 Jan.", 230000, d, null, "Lifestyle", "9910")
        pos("I022", "F22_hsbc_debit_inr", "AD-HSBCIN", "INR 6,499.00 charged to card ending 7033 at UrbanLadder on 21-12-26. Ref HSBC998811.", 649900, d, null, "UrbanLadder", "7033")
        pos("I023", "F23_fee_standalone", "VK-HDFCBK", "Annual fee of Rs.590.00 debited from A/c XX4821 on 01-12-26. Avl Bal Rs.15,410.00.", 59000, d, null, null, "4821")
        pos("I024", "F24_emi_paid_completed", "AX-ICICIB", "EMI of Rs.4,500.00 debited from A/c XX1092 on 05-12-26. Next EMI date 05 Jan.", 450000, d, null, null, "1092")
        pos("I025", "F25_suffix_rupees", "VK-HDFCBK", "Paid 850.50 rupees to PharmacyOne from A/c XX4821 on 22-12-26.", 85050, d, null, "PharmacyOne", "4821")
        pos("I026", "F26_slash_dash_inr", "JD-AXISBK", "Spent 1,250/- INR on Card XX5566 at BookMyShow. Avl Bal 40,000.00.", 125000, d, null, "BookMyShow", "5566")
        pos("I027", "F27_lakh_property", "AD-SBISMS", "A/c XX7788 debited Rs.1.5 lakh towards PropertyToken on 09-12-26. Ref NEFT77881122.", 15000000, d, null, "PropertyToken", "7788")
        pos("I028", "F28_before_bal_debit", "VK-HDFCBK", "Avl Bal Rs.11,200.00. Your A/c XX4821 is debited Rs.320.00 at Subway on 23-12-26.", 32000, d, null, "Subway", "4821")
        pos("I029", "F29_with_gst_footer", "AX-ICICIB", "Rs.1,000.00 debited from A/c XX1092 at HotelPlaza including Rs.180.00 GST. Never share OTP.", 100000, d, null, "HotelPlaza", "1092")
        pos("I030", "F30_card_slash_footer", "JD-AXISBK", "Payment of Rs.780.00 made on Card XX5566 at ShellFuel. Total amount due Rs.12,400.00.", 78000, d, null, "ShellFuel", "5566")

        // 31–55: Varied credits, salary, refunds, cashback (25 scenarios, distinct templates)
        pos("I031", "F31_salary_neft", "VK-HDFCBK", "Salary of Rs.85,000.00 credited to A/c XX4821 on 01-12-26 by TechCorp Pvt Ltd. Avl Bal Rs.98,400.00.", 8500000, c, null, null, "4821")
        pos("I032", "F32_dividend_credit", "AX-ICICIB", "INR 1,240.00 deposited into A/c XX1092 towards Dividend on 04-12-26.", 124000, c, null, null, "1092")
        pos("I033", "F33_interest_credit", "AD-SBISMS", "A/c XX7788 credited with Rs.412.00 towards Quarterly Interest on 25-12-26.", 41200, c, null, null, "7788")
        pos("I034", "F34_refund_amazon", "VK-HDFCBK", "Refund of Rs.1,499.00 credited to A/c XX4821 from Amazon India on 15-12-26. Ref RFD991122.", 149900, c, ref, null, "4821")
        pos("I035", "F35_refund_prior_failed", "AX-ICICIB", "Rs.675.00 refunded to A/c XX1092 (earlier attempt failed). Avl Bal Rs.22,000.00.", 67500, c, ref, null, "1092")
        pos("I036", "F36_cashback_credited", "net.one97.paytm", "Cashback of ₹45 credited to Paytm Wallet for electricity bill.", 4500, c, null, null, null, true)
        pos("I037", "F37_imps_incoming", "JD-AXISBK", "Rs.5,000.00 received in A/c XX5566 from Vikram via IMPS Ref 635512340011.", 500000, c, null, null, "5566")
        pos("I038", "F38_upi_credit_sender", "AD-KOTAKB", "A/c XX9401 credited by Rs.350.00; sender debited from anita@oksbi. UPI Ref 635500991122.", 35000, c, null, null, "9401")
        pos("I039", "F39_atm_deposit", "AD-PNBSMS", "Cash deposit of Rs.10,000.00 credited to A/c XX5510 at Branch 0421. Clear Bal Rs.25,000.00.", 1000000, c, null, null, "5510")
        pos("I040", "F40_transfer_into_ac", "VK-HDFCBK", "Rs.2,500.00 transferred to A/c XX4821 from **1111 on 19-12-26.", 250000, c, null, null, "4821")
        pos("I041", "F41_cr_abb_bank", "AD-UBIN", "A/c XX6012 Cr Rs.900.00 on 20-12-26 by NEFT Ref 11223344. Bal Rs.7,020.00.", 90000, c, null, null, "6012")
        pos("I042", "F42_wallet_refund", "com.phonepe.app", "Refund of ₹320 received from Swiggy into PhonePe Wallet.", 32000, c, ref, null, null, true)
        pos("I043", "F43_rent_reimb", "AD-CANBNK", "INR 12,000.00 credited to A/c XX8831 on 08-12-26. Never share OTP with anyone.", 1200000, c, null, null, "8831")
        pos("I044", "F44_freelance_pay", "AD-FEDBNK", "Payment of Rs.18,500.00 received from GlobalDesign into A/c XX7712 via NEFT.", 1850000, c, null, null, "7712")
        pos("I045", "F45_sub_refund", "VK-HDFCBK", "Rs.299.00 has been refunded to your Card XX4821 by StreamFlix.", 29900, c, ref, null, "4821")
        pos("I046", "F46_reversal_credited", "AD-SBISMS", "Rs.450.00 reversal credited back to your A/c XX7788 on 17-12-26.", 45000, c, rev, null, "7788")
        pos("I047", "F47_p2p_sent_you", "com.google.android.apps.nbu.paisa.user", "Kiran sent you ₹750 via Google Pay.", 75000, c, null, null, null, true)
        pos("I048", "F48_gpay_paid_merchant", "com.google.android.apps.nbu.paisa.user", "You paid ₹410 to Blinkit. UPI Ref 635600112233.", 41000, d, null, "Blinkit", null, true)
        pos("I049", "F49_phonepe_paid", "com.phonepe.app", "Paid ₹220.00 to Zomato via PhonePe.", 22000, d, null, "Zomato", null, true)
        pos("I050", "F50_paytm_sent", "net.one97.paytm", "Paid ₹160 to Uber India from Paytm.", 16000, d, null, "Uber India", null, true)
        pos("I051", "F51_amazon_pay_deb", "in.amazon.mShop.android.shopping", "Paid ₹899.00 to Amazon Pharmacy using Amazon Pay Balance.", 89900, d, null, "Amazon Pharmacy", null, true)
        pos("I052", "F52_bhim_paid", "in.org.npci.upiapp", "Paid Rs.540.00 to Zepto via BHIM UPI. Ref 635700112233.", 54000, d, null, "Zepto", null, true)
        pos("I053", "F53_mobikwik_paid", "com.mobikwik_new", "Paid Rs.149.00 to Jio Prepaid from MobiKwik Wallet.", 14900, d, null, "Jio Prepaid", null, true)
        pos("I054", "F54_cred_card_pay", "com.dreamplug.androidapp", "You paid ₹12,000.00 towards HDFC Credit Card bill via CRED.", 1200000, d, null, null, null, true)
        pos("I055", "F55_refund_with_promo", "VK-HDFCBK", "Rs.800.00 credited to A/c XX4821 on 26-12-26. Pre-approved loan offer available.", 80000, c, null, null, "4821")

        // 56–90: Additional varied positive templates (different structures, amounts, merchants, accounts)
        val extraPos = listOf(
            Triple("VK-HDFCBK", "Your A/c XX4821 debited INR 245.00 towards CafeMorn on 02-12-26. Ref 633600010001", 24500L to d),
            Triple("AX-ICICIB", "Spent Rs.3,120.00 at HomeDepot on Card XX1092. Avl Lmt Rs.62,000.00.", 312000L to d),
            Triple("AD-SBISMS", "A/c XX7788 debited Rs.50.00 to LocalBus on 03-12-26. Avl Bal 1950.00", 5000L to d),
            Triple("JD-AXISBK", "Rs.1,680.00 charged on Card XX5566 for AirIndia Express. Pay before 12 Jan.", 168000L to d),
            Triple("AD-KOTAKB", "Debited INR 920.00 from Kotak A/c XX9401 at Spencer Retail. Ref 633700020002", 92000L to d),
            Triple("AD-PNBSMS", "INR 2,000.00 withdrawn from PNB ATM via Card XX5510 on 04-12-26.", 200000L to d),
            Triple("AD-BOBSMS", "Paid Rs.430.00 to CityGas from A/c XX2218. Bal Rs.8,200.00. Statement available.", 43000L to d),
            Triple("AD-CANBNK", "Rs.1,100.00 debited from A/c XX8831 to WaterBoard. Do not share OTP.", 110000L to d),
            Triple("AD-IPBMSG", "A/C X2959 Debit Rs.65.00 for UPI to Bakery on 05-12-26 Ref 633800030003 Avl Bal 1360.75 -IPPB", 6500L to d),
            Triple("AD-UBIN", "Union Bank A/c XX6012 debited Rs.2,400.00 on 06-12-26 to TuitionFees.", 240000L to d),
            Triple("VK-HDFCBK", "Rs.4,200.00 credited to A/c XX4821 from ClientAlpha on 07-12-26. Avl Bal Rs.19,000.00.", 420000L to c),
            Triple("AX-ICICIB", "Payment of Rs.950.00 received from Deepak into A/c XX1092 via UPI.", 95000L to c),
            Triple("AD-SBISMS", "INR 620.00 refunded to A/c XX7788 by Myntra on 08-12-26.", 62000L to c),
            Triple("JD-AXISBK", "Rs.1,350.00 deposited in A/c XX5566 on 09-12-26. Clear Bal Rs.18,500.00.", 135000L to c),
            Triple("AD-IDBIBK", "IDBI A/c XX3019 credited INR 750.00 towards Reimbursement on 10-12-26.", 75000L to c),
            Triple("AD-FEDBNK", "Rs.1,890.00 paid at Croma from A/c XX7712. Avl Bal Rs.19,410.00. Total due Rs.5,000.", 189000L to d),
            Triple("AD-AIRTELPB", "Paid Rs.349.00 to BroadbandCo from Airtel PB A/c XX8420. Bal Rs.301.00.", 34900L to d),
            Triple("AD-PAYTMB", "Rs.110.00 debited from Paytm PB A/c XX4311 to ParkingFee.", 11000L to d),
            Triple("AD-APGB", "A/c X9020 debited Rs.820.00 to DairyFarm on 11-12-26. Rem Bal 3380.00. Due date is 10 Jan.", 82000L to d),
            Triple("AD-INDUSB", "Rs.5,600.00 spent on Card XX1928 at AppleStore. Min due Rs.280.00.", 560000L to d),
            Triple("VK-HDFCBK", "Paid Rs.1,499.00 at Apollo Diagnostics on Card XX4821. Cashback will be credited in 5 days.", 149900L to d),
            Triple("AX-ICICIB", "Rs.275.00 debited from A/c XX1092 at MetroCard. Never share your CVV.", 27500L to d),
            Triple("AD-SBISMS", "A/c XX7788 credited Rs.2,200.00 from InsuranceClaim on 12-12-26.", 220000L to c),
            Triple("JD-AXISBK", "Card XX5566 used for INR 720.00 at Dominos Pizza. Avl Lmt INR 77,140.00.", 72000L to d),
            Triple("AD-KOTAKB", "Kotak A/c XX9401 debited Rs.399.00 for MusicApp. Outstanding balance Rs.1,200.00.", 39900L to d),
            Triple("AD-BOISMS", "Rs.1,050.00 debited from BOI A/c XX1445 to BookStore on 13-12-26.", 105000L to d),
            Triple("AD-INDIANB", "Indian Bank A/c XX5190 credited Rs.3,000.00 via IMPS Ref 634700991122.", 300000L to c),
            Triple("AD-RBLBNK", "INR 1,599.00 spent at RelianceTrends on RBL Card XX9910. Statement generated.", 159900L to d),
            Triple("AD-HSBCIN", "INR 990.00 debited from A/c XX7033 towards CloudHost on 14-12-26.", 99000L to d),
            Triple("VK-HDFCBK", "A/c XX4821 debited Rs.60.00 + Rs.10.80 GST for SMS Charges on 15-12-26.", 6000L to d),
            Triple("AX-ICICIB", "Rs.2,750.00 transferred from A/c XX1092 to Landlord@okicici via UPI Ref 634900112233.", 275000L to d),
            Triple("AD-SBISMS", "A/c XX7788 debited INR 480.00 at FuelPoint. Avl Bal INR 12,100.00. Next EMI date 01 Feb.", 48000L to d),
            Triple("JD-AXISBK", "Refund of Rs.520.00 processed to Axis A/c XX5566 by Flipkart.", 52000L to c),
            Triple("AD-PNBSMS", "PNB A/c XX5510 debited Rs.1,120.00 towards WaterUtility on 16-12-26.", 112000L to d),
            Triple("AD-CANBNK", "Rs.880.00 credited to Canara A/c XX8831 by CashbackPromo on 17-12-26.", 88000L to c)
        )
        extraPos.forEachIndexed { idx, (snd, body, pair) ->
            pos("I%03d".format(56 + idx), "F56_extra_${idx + 1}", snd, body, pair.first, pair.second)
        }

        // 91–155: 65 diverse NEGATIVE scenarios (OTP, future, reminders, promos, failed, requests, telecom, numeric junk)
        val negatives = listOf(
            "VK-HDFCBK" to "829104 is your OTP for transaction of Rs.4,999.00 at Amazon. Do not share OTP.",
            "AX-ICICIB" to "Your one-time password is 551290 to authorize INR 1,200.00 payment.",
            "AD-SBISMS" to "Rs.2,500.00 will be debited from A/c XX7788 on 05-01-27 towards SIP Mandate.",
            "JD-AXISBK" to "Auto-debit of INR 999.00 is scheduled for tomorrow on Card XX5566.",
            "VK-HDFCBK" to "Refund of Rs.1,200.00 has been initiated and will be credited within 5-7 business days.",
            "AX-ICICIB" to "Your refund of INR 650.00 is expected within 3 working days.",
            "AD-SBISMS" to "Statement generated for A/c XX7788. Total amount due Rs.14,200.00. Minimum due Rs.710.00.",
            "JD-AXISBK" to "Credit card bill reminder: Rs.8,450.00 due date is 05 Jan. Pay before due date.",
            "VK-HDFCBK" to "Available balance in A/c XX4821 is Rs.25,400.50 as of 30-12-26.",
            "AX-ICICIB" to "Available credit limit on Card XX1092 is Rs.1,20,000.00.",
            "AD-PNBSMS" to "Minimum amount due on your PNB Card XX5510 is Rs.1,000.00. Pay by 10 Jan.",
            "AD-BOBSMS" to "Standing instruction registered for Rs.500.00 monthly on A/c XX2218.",
            "AD-CANBNK" to "E-mandate created successfully for Rs.199.00 towards StreamPlus.",
            "VK-HDFCBK" to "Get flat Rs.500 cashback on orders paid with HDFC Credit Card above Rs.2,500.",
            "AX-ICICIB" to "Pay Rs.1,000 and get Rs.100 voucher using code WIN100.",
            "AD-SBISMS" to "You are eligible for a pre-approved personal loan of up to Rs.10 lakh at 10.5%.",
            "JD-AXISBK" to "Refer friends and earn up to Rs.2,000 reward points this season!",
            "AD-KOTAKB" to "Start a daily SIP of Rs.100 and build wealth in 2027.",
            "VK-HDFCBK" to "Rahul has requested Rs.600.00 via UPI. Approve in app to pay.",
            "AX-ICICIB" to "Payment request received for INR 1,500.00 from merchant@upi.",
            "AD-SBISMS" to "UPI collect request of Rs.450.00 pending your approval.",
            "VK-HDFCBK" to "Your UPI payment of Rs.750.00 to Swiggy has failed. No money was debited.",
            "AX-ICICIB" to "Transaction of INR 2,200.00 on Card XX1092 declined due to insufficient funds.",
            "AD-SBISMS" to "Payment of Rs.320.00 was unsuccessful and cancelled by user.",
            "JD-AXISBK" to "Rs.999.00 transaction could not be completed at MerchantX.",
            "AD-HDFCBK-P" to "Special Offer! Rs.500.00 debited? No! Claim Rs.500 voucher now!",
            "VD-ViCARE" to "Payment of Rs.599 received for your Vi Postpaid number 9123456789. Thank you!",
            "JM-JIOINF" to "Recharge of Rs.299 successful for Jio Number 9876543210. Validity 28 days.",
            "AD-AIRINF" to "Your Airtel plan Rs.359 expires on 02 Jan. Recharge now to stay connected.",
            "VK-HDFCBK" to "New login detected on HDFC NetBanking from Chrome on Windows.",
            "AX-ICICIB" to "Your debit card PIN was changed successfully on 20-12-26.",
            "AD-SBISMS" to "KYC update reminder for A/c XX7788. Visit branch or update online.",
            "VK-HDFCBK" to "Order #998877 has been dispatched and will arrive by Tuesday.",
            "AX-ICICIB" to "Your shipment from MegaMart has been delivered successfully.",
            "JD-AXISBK" to "Flight AI-402 web-checkin is open. Boarding pass available.",
            "AD-KOTAKB" to "Your cab ride ended. Hope you enjoyed the trip!",
            "VK-HDFCBK" to "Amount -Rs.400.00 adjustment posted on A/c XX4821.",
            "AX-ICICIB" to "Rs.2,3,45.00 debited from A/c XX1092 to Store.",
            "AD-SBISMS" to "Rs.199.999 charged to A/c XX7788 at Forex.",
            "VK-HDFCBK" to "Your daily transaction limit is Rs.1,00,000.00.",
            "AX-ICICIB" to "Card XX1092 total due is Rs.18,500.00, due on 15 Jan 2027.",
            "AD-SBISMS" to "Monthly e-statement for Nov 2026 is now available for download.",
            "JD-AXISBK" to "Pay before 05 Jan to avoid late fee of Rs.750.00.",
            "AD-PNBSMS" to "Next EMI date is 05 Jan 2027 for Loan A/c XX4411 of Rs.8,200.00.",
            "VK-HDFCBK" to "Click to pay your electricity bill of Rs.1,850.00 with zero convenience fee.",
            "AX-ICICIB" to "Tap to pay Rs.599.00 and renew your subscription today.",
            "AD-SBISMS" to "If you pay Rs.5,000 using SBI Card, get 10% instant discount.",
            "JD-AXISBK" to "Win cash prize of Rs.50,000 in our festive lucky draw!",
            "AD-KOTAKB" to "Use code SAVE200 to get Rs.200 off on orders above Rs.1,000.",
            "VK-HDFCBK" to "Security alert: Never share OTP, PIN, or CVV with anyone calling from bank.",
            "AX-ICICIB" to "Account summary as on 30-12-26: Closing balance INR 44,500.00.",
            "AD-SBISMS" to "UPI PIN reset request initiated. OTP is 334455.",
            "JD-AXISBK" to "Reward points expiring: 1,250 points worth Rs.312 expire on 31 Dec.",
            "AD-PNBSMS" to "Loan eligibility check: you qualify for Rs.5,00,000 instant credit.",
            "VK-HDFCBK" to "Bill of Rs.2,400.00 is generated for your postpaid connection.",
            "AX-ICICIB" to "Upcoming mandate debit of Rs.799.00 scheduled on 02 Jan.",
            "AD-SBISMS" to "Payment link for Rs.1,000.00 has expired. Request a new link.",
            "JD-AXISBK" to "Dear customer, your cheque book request #445566 has been received.",
            "VK-HDFCBK" to "5% discount on orders paid with HDFC Debit Card at Partner Stores.",
            "AX-ICICIB" to "Zero processing fee on Balance Transfer offers! Call now.",
            "AD-SBISMS" to "Invest in digital gold starting at just Rs.10 today.",
            "JD-AXISBK" to "Your cart is waiting! Complete checkout for free delivery above Rs.499.",
            "AD-KOTAKB" to "Rs.0.00 balance alert on A/c XX9401.",
            "VK-HDFCBK" to "Thank you for visiting our branch today. Rate your experience.",
            "AX-ICICIB" to "Maintenance alert: UPI services unavailable from 01:00 to 03:00 on 02 Jan."
        )
        negatives.forEachIndexed { idx, (snd, body) ->
            neg("I%03d".format(91 + idx), "F_NEG_${idx + 1}", snd, body)
        }

        // 156–180: 25 AMBIGUOUS / CONTRADICTORY scenarios (MUST produce ZERO confirmed transactions!)
        val ambiguous = listOf(
            "VK-HDFCBK" to "A/c XX4821 debited Rs.500 and credited Rs.500",
            "AX-ICICIB" to "Your A/c XX1092 debited Rs.750 & credited Rs.750",
            "AD-SBISMS" to "A/c XX7788 credited Rs.1,000 and debited Rs.1,000",
            "JD-AXISBK" to "Rs.450.00 adjustment on A/c XX5566",
            "VK-HDFCBK" to "Rs.600.00 reversal initiated on A/c XX4821",
            "AX-ICICIB" to "Payment of Rs.800.00 is pending confirmation from bank",
            "AD-SBISMS" to "INR 1,200.00 transaction under process at merchant",
            "JD-AXISBK" to "Payment failed but Rs.550.00 debited from A/c XX5566",
            "VK-HDFCBK" to "Rs.300.00 transaction update on A/c XX4821",
            "AX-ICICIB" to "INR 420.00 entry posted to A/c XX1092",
            "AD-SBISMS" to "A/c XX7788 INR 275.50 UPI/CR/635800112233/MEERA",
            "JD-AXISBK" to "A/c XX5566 INR 310.00 UPI/DR/635800112234/ARUN",
            "VK-HDFCBK" to "Rs.1,500.00 payment awaiting settlement",
            "AX-ICICIB" to "Rs.900.00 reversed? Check statement for final status",
            "AD-SBISMS" to "Possible duplicate debit of Rs.250.00 on A/c XX7788",
            "JD-AXISBK" to "Disputed transaction Rs.1,100.00 under investigation",
            "VK-HDFCBK" to "Rs.500.00 hold placed on Card XX4821",
            "AX-ICICIB" to "Pre-authorization of Rs.2,000.00 on Card XX1092",
            "AD-SBISMS" to "Rs.700.00 temporary block on A/c XX7788",
            "JD-AXISBK" to "Transaction Rs.400.00 status unknown at merchant",
            "VK-HDFCBK" to "Reversal request of Rs.350.00 received for A/c XX4821",
            "AX-ICICIB" to "Rs.600.00 chargeback initiated on Card XX1092",
            "AD-SBISMS" to "Pending UPI payment of Rs.180.00",
            "JD-AXISBK" to "Rs.1,000.00 processing on A/c XX5566",
            "VK-HDFCBK" to "A/c XX4821 Rs.250.00 adjustment — verify debit or credit"
        )
        ambiguous.forEachIndexed { idx, (snd, body) ->
            amb("I%03d".format(156 + idx), "F_AMB_${idx + 1}", snd, body)
        }

        // 181–200: 20 MULTI_EVENT & complex scenarios
        multi("I181", "FM01_two_lines_upi", "com.phonepe.app", "Paid ₹250 to Cafe1\nPaid ₹350 to Store2", 2, 25000, d, true)
        multi("I182", "FM02_two_sentences_diff_ac", "VK-HDFCBK", "A/c X1111 debited Rs.400.00. A/c X2222 credited Rs.400.00.", 2, 40000, d)
        multi("I183", "FM03_two_debits_and", "com.google.android.apps.nbu.paisa.user", "Paid ₹120 to Tea and paid ₹280 to Lunch", 2, 12000, d, true)
        multi("I184", "FM04_debit_plus_refund_lines", "AX-ICICIB", "Rs.500.00 debited from A/c XX1092 to ShopA\nRs.500.00 refunded to A/c XX1092 from ShopB", 2, 50000, d)
        multi("I185", "FM05_numbered_list", "com.phonepe.app", "1. Paid ₹300 to Cab\n2. Paid ₹450 to Dinner", 2, 30000, d, true)
        multi("I186", "FM06_bullet_list", "net.one97.paytm", "• Paid ₹90 to Milk\n• Paid ₹140 to Bread", 2, 9000, d, true)
        multi("I187", "FM07_summary_plus_two", "com.google.android.apps.nbu.paisa.user", "You spent ₹900 today\nPaid ₹400 to Book\nPaid ₹500 to Food", 2, 40000, d, true)
        multi("I188", "FM08_otp_footer_multiline", "com.google.android.apps.nbu.paisa.user", "Paid ₹650 to Grocery\nNever share OTP", 1, 65000, d, true)
        multi("I189", "FM09_shared_verb_and", "com.phonepe.app", "Paid ₹200 and ₹350 to Ravi", 2, 20000, d, true)
        multi("I190", "FM10_two_same_amt_refs", "VK-HDFCBK", "Rs.100.00 debited from A/c XX4821 Ref 111111111111. Rs.100.00 debited from A/c XX4821 Ref 222222222222.", 2, 10000, d)
        multi("I191", "FM11_debit_and_cashback_sec", "VK-HDFCBK", "Rs.800.00 debited from A/c XX4821 at Mart. Earned Rs.40.00 cashback.", 1, 80000, d)
        multi("I192", "FM12_debit_and_future_cb", "VK-HDFCBK", "Rs.600.00 debited from A/c XX4821. Cashback will be credited in 3 days.", 1, 60000, d)
        multi("I193", "FM13_debit_and_promo", "AX-ICICIB", "INR 1,100.00 spent on Card XX1092 at Spa. Avl Lmt INR 50,000.00. Loan offer available.", 1, 110000, d)
        multi("I194", "FM14_debit_and_due", "JD-AXISBK", "Paid Rs.950.00 via UPI from A/c XX5566 to Store9. Rem Bal 3200.50. Due date is 05 Jan.", 1, 95000, d)
        multi("I195", "FM15_three_tx_lines", "com.phonepe.app", "Paid ₹50 to Bus\nPaid ₹80 to Tea\nPaid ₹120 to Fruit", 3, 5000, d, true)
        multi("I196", "FM16_credit_and_debit", "AD-SBISMS", "A/c XX7788 credited Rs.2,000.00 from Bonus. A/c XX7788 debited Rs.500.00 to Store.", 2, 200000, c)
        multi("I197", "FM17_debit_and_fee_inline", "VK-HDFCBK", "Paid Rs.1,000.00 including Rs.20.00 fee from A/c XX4821.", 1, 100000, d)
        multi("I198", "FM18_debit_and_tax_plus", "AX-ICICIB", "Paid Rs.500.00 + Rs.90.00 GST to Hotel from A/c XX1092.", 1, 50000, d)
        multi("I199", "FM19_debit_prior_failed", "VK-HDFCBK", "Earlier attempt failed. Rs.450.00 now debited from A/c XX4821 to Swiggy.", 1, 45000, d)
        multi("I200", "FM20_debit_and_otp_line", "VK-HDFCBK", "Rs.750.00 debited from A/c XX4821 at Pharmacy. Do not share OTP or CVV.", 1, 75000, d)

        check(list.size == 200) { "Expected exactly 200 scenarios, got ${list.size}" }
        return list
    }

    @Test
    fun evaluateFrozenIndependent200Scenarios() {
        val cases = buildIndependent200()
        val canonicalText = cases.joinToString("\n") { "${it.id}|${it.family}|${it.subset}|${it.sender}|${it.text}|${it.expConfirmedCount}|${it.expPrimaryPaise}|${it.expDir}|${it.expStatus}|${it.expMerchant}|${it.expAcct}" }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(canonicalText.toByteArray()).joinToString("") { "%02x".format(it) }

        var genuineExpected = 0
        var confirmedPredicted = 0
        var tp = 0
        var fpAcrossAll = 0
        var missedGenuine = 0
        var exactAmt = 0
        var exactDir = 0
        var statusDenom = 0
        var statusOk = 0
        var merchDenom = 0
        var merchOk = 0
        var acctDenom = 0
        var acctOk = 0
        var exactFullMatch = 0
        var reviewRoutedOnAmb = 0
        var ambTotal = 0

        val outDir = File("MDFiles/phase187_results").takeIf { it.exists() || it.mkdirs() } ?: File("../MDFiles/phase187_results").apply { mkdirs() }
        val csv = File(outDir, "independent_200.csv")
        val sb = StringBuilder("id,family,subset,expConfirmed,actConfirmed,actReview,expPaise,actPaise,expDir,actDir,expStatus,actStatus,exactMatch,extraFalseConfirmed\n")

        for (tc in cases) {
            val info = CapturedNotificationInfo(tc.sender, "ind_${tc.id}", fixedClock, tc.sender, tc.text, category = if (tc.isApp) "msg" else "sms")
            val items = (TransactionAnalysis.analyze(info, TransactionAnalysis.Mode.DIRECT) as? TransactionAnalysis.Candidates)?.items.orEmpty()
            val conf = items.filter { it.validationState == ValidationState.ACCEPTABLE }
            val rev = items.filter { it.validationState == ValidationState.NEEDS_REVIEW }
            val first = conf.firstOrNull()?.candidate

            if (tc.subset == "AMBIGUOUS") {
                ambTotal++
                if (conf.isEmpty() && rev.isNotEmpty()) reviewRoutedOnAmb++
            }

            genuineExpected += tc.expConfirmedCount
            confirmedPredicted += conf.size

            val extraFp = maxOf(0, conf.size - tc.expConfirmedCount)
            fpAcrossAll += extraFp

            val matchedCount = minOf(conf.size, tc.expConfirmedCount)
            tp += matchedCount
            missedGenuine += maxOf(0, tc.expConfirmedCount - conf.size)

            if (tc.expPrimaryPaise != null) {
                if (first?.amount?.let { (it * 100.0).roundToLong() } == tc.expPrimaryPaise) exactAmt++
            }
            if (tc.expDir != null) {
                if (first?.direction == tc.expDir) exactDir++
            }
            if (tc.expStatus != null) {
                statusDenom++
                if (first?.status == tc.expStatus) statusOk++
            }
            if (tc.expMerchant != null) {
                merchDenom++
                if (first?.merchant?.contains(tc.expMerchant, ignoreCase = true) == true) merchOk++
            }
            if (tc.expAcct != null) {
                acctDenom++
                val gotAcct = first?.accountSuffix ?: first?.cardSuffix
                if (gotAcct == tc.expAcct) acctOk++
            }

            val fullMatch = conf.size == tc.expConfirmedCount &&
                (tc.expPrimaryPaise == null || first?.amount?.let { (it * 100.0).roundToLong() } == tc.expPrimaryPaise) &&
                (tc.expDir == null || first?.direction == tc.expDir) &&
                (tc.expStatus == null || first?.status == tc.expStatus) &&
                (tc.expConfirmedCount > 0 || conf.isEmpty())
            if (fullMatch) exactFullMatch++

            val actPaise = first?.amount?.let { (it * 100.0).roundToLong().toString() }.orEmpty()
            sb.append("${tc.id},${tc.family},${tc.subset},${tc.expConfirmedCount},${conf.size},${rev.size},${tc.expPrimaryPaise ?: ""},$actPaise,${tc.expDir ?: ""},${first?.direction ?: ""},${tc.expStatus ?: ""},${first?.status ?: ""},$fullMatch,$extraFp\n")
        }

        csv.writeText(sb.toString())
        val labeledPrimaryDenom = cases.count { it.expPrimaryPaise != null }
        val recall = if (genuineExpected > 0) 100.0 * tp / genuineExpected else 0.0
        val prec = if (confirmedPredicted > 0) 100.0 * tp / confirmedPredicted else 0.0
        val summary = """
            IND200 sha256=$sha256
            total=200 genuineExpected=$genuineExpected confirmedPredicted=$confirmedPredicted tp=$tp fpAll=$fpAcrossAll missed=$missedGenuine
            recall=${"%.2f".format(recall)}% precision=${"%.2f".format(prec)}%
            exactAmount=$exactAmt/$labeledPrimaryDenom direction=$exactDir/$labeledPrimaryDenom status=$statusOk/$statusDenom
            merchant=$merchOk/$merchDenom account=$acctOk/$acctDenom
            reviewRoutedOnAmbiguous=$reviewRoutedOnAmb/$ambTotal exactFullMatch=$exactFullMatch/200
        """.trimIndent()
        File(outDir, "independent_200_summary.txt").writeText(summary + "\n")
        println(summary)
    }
}
