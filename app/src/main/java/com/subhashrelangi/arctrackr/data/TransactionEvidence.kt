package com.subhashrelangi.arctrackr.data

import androidx.annotation.Keep
import androidx.room.Entity
import androidx.room.ForeignKey
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampSource

/** One structured observation per source event. Never copy message bodies into this table. */
@Keep
@Entity(
    tableName = "transaction_evidence",
    primaryKeys = ["expenseId", "sourceType", "sourceKey"],
    foreignKeys = [ForeignKey(
        entity = Expense::class, parentColumns = ["id"], childColumns = ["expenseId"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class TransactionEvidence(
    val expenseId: Int,
    val sourceType: String,
    val sourceKey: String,
    val provider: String,
    val receivedAt: Long,
    val transactionAt: Long,
    val timestampSource: String,
    val status: String?,
    val currency: String?,
    val paymentRail: String?,
    val referenceId: String?,
    val utr: String?,
    val rrn: String?,
    val upiTransactionId: String?,
    val upiId: String?,
    val bank: String?,
    val cardSuffix: String?,
    val parserVersion: Int
) {
    /** An abbreviated notification update must not erase details from its original event. */
    fun retainingDetailsFrom(previous: TransactionEvidence) = copy(
        receivedAt = previous.receivedAt,
        timestampSource = if (previous.timestampSource == TimestampSource.CONTENT.name)
            previous.timestampSource else timestampSource,
        transactionAt = if (previous.timestampSource == TimestampSource.CONTENT.name)
            previous.transactionAt else transactionAt,
        referenceId = referenceId ?: previous.referenceId,
        utr = utr ?: previous.utr,
        rrn = rrn ?: previous.rrn,
        upiTransactionId = upiTransactionId ?: previous.upiTransactionId,
        upiId = upiId ?: previous.upiId,
        bank = bank ?: previous.bank,
        cardSuffix = cardSuffix ?: previous.cardSuffix,
        paymentRail = paymentRail ?: previous.paymentRail,
        currency = currency ?: previous.currency,
        status = status ?: previous.status
    )

    companion object {
        fun from(candidate: StructuredTransactionCandidate, expenseId: Int = 0): TransactionEvidence {
            val sms = candidate.sourceNotificationKey.startsWith("sms_")
            val origin = if (sms && candidate.transactionTimestampSource == TimestampSource.NOTIFICATION_POST_TIME)
                TimestampSource.SMS_RECEIVE_TIME else candidate.transactionTimestampSource
            val provider = if (sms && candidate.packageName.count { it.isDigit() } >= 10)
                "SMS" else candidate.packageName
            return TransactionEvidence(
                expenseId, if (sms) "SMS_HISTORY" else "NOTIFICATION", candidate.sourceNotificationKey,
                provider, candidate.postTime, candidate.transactionTimestamp,
                origin.name, candidate.status?.name, candidate.currency, candidate.paymentRail,
                candidate.referenceId, candidate.utr, candidate.rrn, candidate.upiTransactionId,
                candidate.upiId, candidate.bank, candidate.cardSuffix, parserVersion = 1
            )
        }
    }
}
