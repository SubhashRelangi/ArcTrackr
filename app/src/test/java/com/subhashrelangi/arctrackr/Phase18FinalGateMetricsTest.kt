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
 * Phase 1.8 Final Verification Gate — Strict Scenario-Level & Individual Financial-Event Evaluator.
 *
 * Reads the frozen 320 corpus, previous 150, and untouched independent 200 datasets via reflection
 * WITHOUT editing any frozen fixture file or any production code.
 * Computes honest, un-inflated scenario-level vs individual event-level metrics and strict policy match.
 */
class Phase18FinalGateMetricsTest {

    private lateinit var originalTz: TimeZone
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private val corpusClock = 1763629200000L // matches Phase18RegressionCorpusTest (2026-11-20 14:30 IST)
    private val indClock = 1798648440000L    // matches Phase187Independent200ValidationTest (2026-12-30 22:04 IST)

    @Before fun setUp() { originalTz = TimeZone.getDefault(); TimeZone.setDefault(ist) }
    @After fun tearDown() { TimeZone.setDefault(originalTz) }

    private fun outDir(): File {
        val root = if (File("MDFiles").exists()) File("MDFiles/phase18_final_gate")
        else File("../MDFiles/phase18_final_gate")
        return root.apply { mkdirs() }
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun field(obj: Any, name: String): Any? =
        obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj)

    private fun csvEsc(s: Any?): String {
        val v = s?.toString().orEmpty()
        return if (v.contains(',') || v.contains('"') || v.contains('\n')) "\"" + v.replace("\"", "\"\"") + "\"" else v
    }

    private fun paiseOf(d: Double?): Long? = d?.let { (it * 100.0).roundToLong() }

    @Test
    fun computeStrictEventAndPolicyMetricsForAllThreeFrozenDatasets() {
        val dir = outDir()

        // ------------------------------------------------------------------
        // 1. Original 320 Corpus (frozen via Phase18RegressionCorpusTest)
        // ------------------------------------------------------------------
        val corpusInst = Phase18RegressionCorpusTest()
        val corpusMethod = Phase18RegressionCorpusTest::class.java.getDeclaredMethod("buildCorpus").apply { isAccessible = true }
        val corpusList = corpusMethod.invoke(corpusInst) as List<Any>
        val corpusCanonical = corpusList.joinToString("\n") {
            "${field(it, "id")}|${field(it, "subset")}|${field(it, "sender")}|${field(it, "body")}|${field(it, "expectedEventCount")}|${field(it, "expectedDisposition")}|${field(it, "expectedAmountPaise")}|${field(it, "expectedDirection")}|${field(it, "expectedStatus")}|${field(it, "expectedMerchant")}|${field(it, "expectedAccountSuffix")}"
        }
        val corpusSha = sha256(corpusCanonical)

        var c320ExpConfScenarios = 0
        var c320MatchedConfScenarios = 0
        var c320ExpConfEvents = 0
        var c320ActConfEvents = 0
        var c320MatchedConfEvents = 0
        var c320ExtraConfEvents = 0
        var c320AmtDenom = 0; var c320AmtOk = 0
        var c320DirDenom = 0; var c320DirOk = 0
        var c320StatDenom = 0; var c320StatOk = 0
        var c320MerchDenom = 0; var c320MerchOk = 0
        var c320AcctDenom = 0; var c320AcctOk = 0
        var c320ExpReviewScn = 0; var c320RevOnExpRev = 0
        var c320ExpRejScn = 0; var c320RevOnExpRej = 0
        var c320StrictScnPass = 0

        val sb320 = StringBuilder("id,subset,audit150,expDisp,expEventCount,actConfCount,actReviewCount,actRejCount,expPaise,actPaise,expDir,actDir,expStatus,actStatus,expMerchant,actMerchant,expAcct,actAcct,amtOk,dirOk,statOk,merchOk,acctOk,reviewPolicyOk,strictCompleteMatch,extraConfEvents,missedConfEvents,rawBody\n")
        for (sc in corpusList) {
            val id = field(sc, "id") as String
            val subset = field(sc, "subset").toString()
            val audit150 = field(sc, "auditBaselineRef") as Boolean
            val sender = field(sc, "sender") as String
            val body = field(sc, "body") as String
            val isSms = field(sc, "isSms") as Boolean
            val expCount = field(sc, "expectedEventCount") as Int
            val expDisp = field(sc, "expectedDisposition").toString()
            val expPaise = field(sc, "expectedAmountPaise") as Long?
            val expDir = field(sc, "expectedDirection") as TransactionDirection?
            val expStat = field(sc, "expectedStatus") as TransactionStatus?
            val expMerch = field(sc, "expectedMerchant") as String?
            val expAcct = field(sc, "expectedAccountSuffix") as String?

            val info = CapturedNotificationInfo(sender, "fg_$id", corpusClock, sender, body, category = if (isSms) "sms" else "msg")
            val items = (TransactionAnalysis.analyze(info, TransactionAnalysis.Mode.DIRECT) as? TransactionAnalysis.Candidates)?.items.orEmpty()
            val conf = items.filter { it.validationState == ValidationState.ACCEPTABLE }
            val rev = items.filter { it.validationState == ValidationState.NEEDS_REVIEW }
            val rej = items.filter { it.validationState == ValidationState.REJECTED }
            val first = conf.firstOrNull()?.candidate ?: rev.firstOrNull()?.candidate

            val isExpConf = expDisp == "CONFIRMED"
            val actConf = conf.size
            c320ActConfEvents += actConf

            if (isExpConf) {
                c320ExpConfScenarios++
                c320ExpConfEvents += expCount
                val matched = minOf(actConf, expCount)
                c320MatchedConfEvents += matched
                if (actConf >= expCount) c320MatchedConfScenarios++
                c320ExtraConfEvents += maxOf(0, actConf - expCount)
            } else {
                c320ExtraConfEvents += actConf
                if (expDisp == "REVIEW") {
                    c320ExpReviewScn++
                    if (actConf == 0 && rev.isNotEmpty()) c320RevOnExpRev++
                } else {
                    c320ExpRejScn++
                    if (actConf == 0 && rev.isNotEmpty()) c320RevOnExpRej++
                }
            }

            val actPaise = paiseOf(first?.amount)
            val actDir = first?.direction
            val actStat = first?.status
            val actMerch = first?.merchant ?: first?.counterparty
            val actAcct = first?.accountSuffix ?: first?.cardSuffix

            val amtOk = expPaise == null || (first != null && actPaise == expPaise)
            val dirOk = expDir == null || (first != null && actDir == expDir)
            val statOk = expStat == null || (first != null && actStat == expStat)
            val merchOk = expMerch == null || (actMerch?.contains(expMerch, ignoreCase = true) == true)
            val acctOk = expAcct == null || (actAcct == expAcct)

            if (isExpConf && expPaise != null) { c320AmtDenom++; if (amtOk) c320AmtOk++ }
            if (isExpConf && expDir != null) { c320DirDenom++; if (dirOk) c320DirOk++ }
            if (isExpConf && expStat != null) { c320StatDenom++; if (statOk) c320StatOk++ }
            if (isExpConf && expMerch != null) { c320MerchDenom++; if (merchOk) c320MerchOk++ }
            if (isExpConf && expAcct != null) { c320AcctDenom++; if (acctOk) c320AcctOk++ }

            val revPolicyOk = when (expDisp) {
                "CONFIRMED" -> actConf == expCount
                "REVIEW" -> actConf == 0 && rev.isNotEmpty()
                else -> actConf == 0 && rev.isEmpty()
            }
            val strictMatch = revPolicyOk && amtOk && dirOk && statOk && merchOk && acctOk
            if (strictMatch) c320StrictScnPass++
            val extra = if (isExpConf) maxOf(0, actConf - expCount) else actConf
            val missed = if (isExpConf) maxOf(0, expCount - actConf) else 0

            sb320.append(listOf(id, subset, audit150, expDisp, if (isExpConf) expCount else 0, actConf, rev.size, rej.size,
                expPaise ?: "", actPaise ?: "", expDir ?: "", actDir ?: "", expStat ?: "", actStat ?: "",
                expMerch ?: "", actMerch ?: "", expAcct ?: "", actAcct ?: "",
                amtOk, dirOk, statOk, merchOk, acctOk, revPolicyOk, strictMatch, extra, missed, body
            ).joinToString(",") { csvEsc(it) }).append("\n")
        }
        File(dir, "final_320_expanded.csv").writeText(sb320.toString())

        // ------------------------------------------------------------------
        // 2. Previous 150 Validation Set (frozen via Phase18FreshValidationSetTest)
        // ------------------------------------------------------------------
        val p150Inst = Phase18FreshValidationSetTest()
        val p150Method = Phase18FreshValidationSetTest::class.java.getDeclaredMethod("buildFresh150").apply { isAccessible = true }
        val p150List = p150Method.invoke(p150Inst) as List<Any>
        val p150Canonical = p150List.joinToString("\n") {
            "${field(it, "id")}|${field(it, "category")}|${field(it, "sender")}|${field(it, "body")}|${field(it, "expConfirmed")}|${field(it, "expPaise")}|${field(it, "expDir")}"
        }
        val p150Sha = sha256(p150Canonical)

        var p150ExpConf = 0; var p150ActConf = 0; var p150Tp = 0; var p150Fp = 0; var p150Strict = 0
        var p150AmtOk = 0; var p150DirOk = 0; var p150AmbTotal = 0; var p150AmbRev = 0
        var p150NegTotal = 0; var p150NegRev = 0
        val sb150 = StringBuilder("id,category,expConfirmed,actConfCount,actReviewCount,expPaise,actPaise,expDir,actDir,strictPolicyMatch,rawBody\n")
        for (tc in p150List) {
            val id = field(tc, "id") as String
            val cat = field(tc, "category") as String
            val sender = field(tc, "sender") as String
            val body = field(tc, "body") as String
            val isSms = field(tc, "isSms") as Boolean
            val expConf = field(tc, "expConfirmed") as Boolean
            val expPaise = field(tc, "expPaise") as Long?
            val expDir = field(tc, "expDir") as TransactionDirection?

            val info = CapturedNotificationInfo(sender, "p150_$id", indClock, sender, body, category = if (isSms) "sms" else "msg")
            val items = (TransactionAnalysis.analyze(info, TransactionAnalysis.Mode.DIRECT) as? TransactionAnalysis.Candidates)?.items.orEmpty()
            val conf = items.filter { it.validationState == ValidationState.ACCEPTABLE }
            val rev = items.filter { it.validationState == ValidationState.NEEDS_REVIEW }
            val first = conf.firstOrNull()?.candidate

            p150ActConf += conf.size
            if (expConf) {
                p150ExpConf++
                if (conf.size == 1) p150Tp++
                p150Fp += maxOf(0, conf.size - 1)
                if (paiseOf(first?.amount) == expPaise) p150AmtOk++
                if (first?.direction == expDir) p150DirOk++
            } else {
                p150Fp += conf.size
                if (cat == "AMBIGUOUS") { p150AmbTotal++; if (conf.isEmpty() && rev.isNotEmpty()) p150AmbRev++ }
                if (cat == "NEGATIVE") { p150NegTotal++; if (conf.isEmpty() && rev.isNotEmpty()) p150NegRev++ }
            }
            val strictOk = if (expConf) {
                conf.size == 1 && paiseOf(first?.amount) == expPaise && first?.direction == expDir
            } else if (cat == "AMBIGUOUS") conf.isEmpty() && rev.isNotEmpty()
            else conf.isEmpty() && rev.isEmpty()
            if (strictOk) p150Strict++

            sb150.append(listOf(id, cat, expConf, conf.size, rev.size, expPaise ?: "", paiseOf(first?.amount) ?: "",
                expDir ?: "", first?.direction ?: "", strictOk, body).joinToString(",") { csvEsc(it) }).append("\n")
        }
        File(dir, "previous_150_expanded.csv").writeText(sb150.toString())

        // ------------------------------------------------------------------
        // 3. Untouched Independent 200 Validation Set (NO tuning!)
        // ------------------------------------------------------------------
        val i200Inst = Phase187Independent200ValidationTest()
        val i200Method = Phase187Independent200ValidationTest::class.java.getDeclaredMethod("buildIndependent200").apply { isAccessible = true }
        val i200List = i200Method.invoke(i200Inst) as List<Any>
        val i200Canonical = i200List.joinToString("\n") {
            "${field(it, "id")}|${field(it, "family")}|${field(it, "subset")}|${field(it, "sender")}|${field(it, "text")}|${field(it, "expConfirmedCount")}|${field(it, "expPrimaryPaise")}|${field(it, "expDir")}|${field(it, "expStatus")}|${field(it, "expMerchant")}|${field(it, "expAcct")}"
        }
        val i200Sha = sha256(i200Canonical)

        var i200ExpScn = 0; var i200MatchedScn = 0
        var i200ExpEvents = 0; var i200ActEvents = 0; var i200TpEvents = 0; var i200FpEvents = 0
        var i200LegacyCountPrimaryMatch = 0; var i200StrictPolicyFieldMatch = 0
        var i200AmtDenom = 0; var i200AmtOk = 0
        var i200DirDenom = 0; var i200DirOk = 0
        var i200StatDenom = 0; var i200StatOk = 0
        var i200MerchDenom = 0; var i200MerchOk = 0
        var i200AcctDenom = 0; var i200AcctOk = 0
        var i200AmbTotal = 0; var i200AmbRev = 0
        var i200NegTotal = 0; var i200NegRev = 0
        var i200AmbNoRevLegacyTrue = 0; var i200NegWithRevLegacyTrue = 0

        val sb200 = StringBuilder("id,family,subset,expConfirmed,actConfirmed,actReview,actRej,expPaise,actPaise,expDir,actDir,expStatus,actStatus,expMerchant,actMerchant,expAcct,actAcct,amtOk,dirOk,statOk,merchOk,acctOk,reviewPolicyOk,legacyConfirmedCountAndPrimaryMatch,strictCompletePolicyAndFieldMatch,failureCategory,rawText\n")
        for (tc in i200List) {
            val id = field(tc, "id") as String
            val family = field(tc, "family") as String
            val subset = field(tc, "subset") as String
            val sender = field(tc, "sender") as String
            val text = field(tc, "text") as String
            val isApp = field(tc, "isApp") as Boolean
            val expCnt = field(tc, "expConfirmedCount") as Int
            val expPaise = field(tc, "expPrimaryPaise") as Long?
            val expDir = field(tc, "expDir") as TransactionDirection?
            val expStat = field(tc, "expStatus") as TransactionStatus?
            val expMerch = field(tc, "expMerchant") as String?
            val expAcct = field(tc, "expAcct") as String?

            val info = CapturedNotificationInfo(sender, "i200_$id", indClock, sender, text, category = if (isApp) "msg" else "sms")
            val items = (TransactionAnalysis.analyze(info, TransactionAnalysis.Mode.DIRECT) as? TransactionAnalysis.Candidates)?.items.orEmpty()
            val conf = items.filter { it.validationState == ValidationState.ACCEPTABLE }
            val rev = items.filter { it.validationState == ValidationState.NEEDS_REVIEW }
            val rej = items.filter { it.validationState == ValidationState.REJECTED }
            val first = conf.firstOrNull()?.candidate

            i200ActEvents += conf.size
            if (expCnt > 0) {
                i200ExpScn++
                i200ExpEvents += expCnt
                if (conf.size >= expCnt) i200MatchedScn++
                i200TpEvents += minOf(conf.size, expCnt)
                i200FpEvents += maxOf(0, conf.size - expCnt)
            } else {
                i200FpEvents += conf.size
                if (subset == "AMBIGUOUS") { i200AmbTotal++; if (conf.isEmpty() && rev.isNotEmpty()) i200AmbRev++ }
                if (subset == "NEGATIVE") { i200NegTotal++; if (conf.isEmpty() && rev.isNotEmpty()) i200NegRev++ }
            }

            val actPaise = paiseOf(first?.amount)
            val actDir = first?.direction
            val actStat = first?.status
            val actMerch = first?.merchant ?: first?.counterparty
            val actAcct = first?.accountSuffix ?: first?.cardSuffix

            val amtOk = expPaise == null || (first != null && actPaise == expPaise)
            val dirOk = expDir == null || (first != null && actDir == expDir)
            val statOk = expStat == null || (first != null && actStat == expStat)
            val merchOk = expMerch == null || (actMerch?.contains(expMerch, ignoreCase = true) == true)
            val acctOk = expAcct == null || (actAcct == expAcct)

            if (expPaise != null) { i200AmtDenom++; if (amtOk) i200AmtOk++ }
            if (expDir != null) { i200DirDenom++; if (dirOk) i200DirOk++ }
            if (expStat != null) { i200StatDenom++; if (statOk) i200StatOk++ }
            if (expMerch != null) { i200MerchDenom++; if (merchOk) i200MerchOk++ }
            if (expAcct != null) { i200AcctDenom++; if (acctOk) i200AcctOk++ }

            val legacyMatch = conf.size == expCnt && amtOk && dirOk && statOk && (expCnt > 0 || conf.isEmpty())
            val revPolicyOk = when (subset) {
                "AMBIGUOUS" -> conf.isEmpty() && rev.isNotEmpty()
                "NEGATIVE" -> conf.isEmpty() && rev.isEmpty()
                else -> conf.size == expCnt
            }
            val strictMatch = legacyMatch && revPolicyOk && merchOk && acctOk
            if (legacyMatch) i200LegacyCountPrimaryMatch++
            if (strictMatch) i200StrictPolicyFieldMatch++
            if (legacyMatch && subset == "AMBIGUOUS" && rev.isEmpty()) i200AmbNoRevLegacyTrue++
            if (legacyMatch && subset == "NEGATIVE" && rev.isNotEmpty()) i200NegWithRevLegacyTrue++

            val failCat = when {
                strictMatch -> ""
                expCnt > 0 && conf.size < expCnt && rev.isNotEmpty() -> "CONSERVATIVE_REVIEW"
                expCnt > 0 && conf.size < expCnt -> "GENUINE_TRANSACTION_LOST"
                subset == "AMBIGUOUS" && rev.isEmpty() -> "AMBIGUOUS_REJECTED_INSTEAD_OF_REVIEW"
                subset == "NEGATIVE" && rev.isNotEmpty() -> "NEGATIVE_SENT_TO_REVIEW"
                !merchOk -> "MERCHANT_MISMATCH"
                !acctOk -> "ACCOUNT_MISMATCH"
                else -> "FIELD_MISMATCH"
            }

            sb200.append(listOf(id, family, subset, expCnt, conf.size, rev.size, rej.size,
                expPaise ?: "", actPaise ?: "", expDir ?: "", actDir ?: "", expStat ?: "", actStat ?: "",
                expMerch ?: "", actMerch ?: "", expAcct ?: "", actAcct ?: "",
                amtOk, dirOk, statOk, merchOk, acctOk, revPolicyOk, legacyMatch, strictMatch, failCat, text
            ).joinToString(",") { csvEsc(it) }).append("\n")
        }
        File(dir, "independent_200_expanded.csv").writeText(sb200.toString())

        val manifest = """
            {
              "corpus320": { "count": ${corpusList.size}, "sha256": "$corpusSha" },
              "previous150": { "count": ${p150List.size}, "sha256": "$p150Sha" },
              "independent200": { "count": ${i200List.size}, "sha256": "$i200Sha" }
            }
        """.trimIndent()
        File(dir, "frozen_fixtures_manifest.json").writeText(manifest + "\n")

        val metrics = """
            {
              "corpus320": {
                "scenarioLevelRecall": "$c320MatchedConfScenarios/$c320ExpConfScenarios (${"%.2f".format(100.0 * c320MatchedConfScenarios / c320ExpConfScenarios)}%)",
                "individualEventRecall": "$c320MatchedConfEvents/$c320ExpConfEvents (${"%.2f".format(100.0 * c320MatchedConfEvents / c320ExpConfEvents)}%)",
                "confirmedEventPrecision": "$c320MatchedConfEvents/$c320ActConfEvents (${"%.2f".format(100.0 * c320MatchedConfEvents / c320ActConfEvents)}%)",
                "extraConfirmedEvents": $c320ExtraConfEvents,
                "exactAmount": "$c320AmtOk/$c320AmtDenom",
                "direction": "$c320DirOk/$c320DirDenom",
                "status": "$c320StatOk/$c320StatDenom",
                "merchant": "$c320MerchOk/$c320MerchDenom",
                "account": "$c320AcctOk/$c320AcctDenom",
                "reviewOnExpectedReview": "$c320RevOnExpRev/$c320ExpReviewScn",
                "spuriousReviewOnExpectedReject": "$c320RevOnExpRej/$c320ExpRejScn",
                "strictCompletePolicyAndFieldMatch": "$c320StrictScnPass/320"
              },
              "previous150": {
                "confirmedEventRecall": "$p150Tp/$p150ExpConf",
                "confirmedEventPrecision": "$p150Tp/$p150ActConf",
                "extraConfirmedEvents": $p150Fp,
                "exactAmount": "$p150AmtOk/$p150ExpConf",
                "direction": "$p150DirOk/$p150ExpConf",
                "reviewOnAmbiguous": "$p150AmbRev/$p150AmbTotal",
                "spuriousReviewOnNegative": "$p150NegRev/$p150NegTotal",
                "strictCompletePolicyAndFieldMatch": "$p150Strict/150"
              },
              "independent200": {
                "sha256": "$i200Sha",
                "scenarioLevelRecall": "$i200MatchedScn/$i200ExpScn (${"%.2f".format(100.0 * i200MatchedScn / i200ExpScn)}%)",
                "individualEventRecall": "$i200TpEvents/$i200ExpEvents (${"%.2f".format(100.0 * i200TpEvents / i200ExpEvents)}%)",
                "confirmedEventPrecision": "$i200TpEvents/$i200ActEvents (${"%.2f".format(100.0 * i200TpEvents / i200ActEvents)}%)",
                "extraConfirmedEvents": $i200FpEvents,
                "exactAmount": "$i200AmtOk/$i200AmtDenom",
                "direction": "$i200DirOk/$i200DirDenom",
                "status": "$i200StatOk/$i200StatDenom",
                "merchant": "$i200MerchOk/$i200MerchDenom",
                "account": "$i200AcctOk/$i200AcctDenom",
                "reviewOnAmbiguous": "$i200AmbRev/$i200AmbTotal",
                "spuriousReviewOnNegative": "$i200NegRev/$i200NegTotal",
                "ambiguousWithoutReviewCountedInLegacyMatch": $i200AmbNoRevLegacyTrue,
                "negativeWithReviewCountedInLegacyMatch": $i200NegWithRevLegacyTrue,
                "legacyConfirmedCountAndPrimaryMatch": "$i200LegacyCountPrimaryMatch/200",
                "strictCompletePolicyAndFieldMatch": "$i200StrictPolicyFieldMatch/200"
              }
            }
        """.trimIndent()
        File(dir, "event_level_metrics.json").writeText(metrics + "\n")
        println(metrics)
    }
}
