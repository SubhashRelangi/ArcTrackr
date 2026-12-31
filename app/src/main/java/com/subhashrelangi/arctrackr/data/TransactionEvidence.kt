package com.subhashrelangi.arctrackr.data

import androidx.annotation.Keep
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampSource
import java.security.MessageDigest

/** One structured observation per source event. Never copy message bodies into this table. */
@Keep
@Entity(
    tableName = "transaction_evidence",
    primaryKeys = ["expenseId", "sourceType", "sourceKey"],
    foreignKeys = [ForeignKey(
        entity = Expense::class, parentColumns = ["id"], childColumns = ["expenseId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [
        Index(value = ["sourceKey"]),
        Index(value = ["referenceId"]),
        Index(value = ["upiTransactionId"]),
        Index(value = ["utr"]),
        Index(value = ["rrn"])
    ]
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
    val parserVersion: Int,
    @ColumnInfo(defaultValue = "UNKNOWN_LEGACY")
    val timestampPrecision: String = TimestampPrecision.UNKNOWN_LEGACY.name
) {
    /** An abbreviated notification update must not erase details from its original event. */
    fun retainingDetailsFrom(previous: TransactionEvidence): TransactionEvidence {
        val prevPrec = TimestampPrecision.fromName(previous.timestampPrecision)
        val currPrec = TimestampPrecision.fromName(timestampPrecision)
        val keepPreviousTime = prevPrec.rank > currPrec.rank ||
            (prevPrec.rank == currPrec.rank && previous.timestampSource == TimestampSource.CONTENT.name)
        return copy(
            receivedAt = previous.receivedAt,
            timestampSource = if (keepPreviousTime) previous.timestampSource else timestampSource,
            transactionAt = if (keepPreviousTime) previous.transactionAt else transactionAt,
            timestampPrecision = if (keepPreviousTime) previous.timestampPrecision else timestampPrecision,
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
    }

    companion object {
        internal fun sanitizeProvider(sender: String, isSms: Boolean): String {
            if (!isSms || sender.count { it.isDigit() } < 10) return sender
            // Preserve privacy (no raw phone number) while keeping distinct numeric senders separate (TSD-015).
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sender.trim().toByteArray(Charsets.UTF_8))
            val tag = digest.take(4).joinToString("") { "%02x".format(it) }
            return "SMS_$tag"
        }

        fun from(candidate: StructuredTransactionCandidate, expenseId: Int = 0): TransactionEvidence {
            val sms = candidate.sourceNotificationKey.startsWith("sms_")
            val origin = if (sms && candidate.transactionTimestampSource == TimestampSource.NOTIFICATION_POST_TIME)
                TimestampSource.SMS_RECEIVE_TIME else candidate.transactionTimestampSource
            val provider = sanitizeProvider(candidate.packageName, sms)
            val precision = candidate.temporalEvidence?.timestampPrecision ?: candidate.timestampPrecision
            return TransactionEvidence(
                expenseId = expenseId,
                sourceType = if (sms) "SMS_HISTORY" else "NOTIFICATION",
                sourceKey = candidate.sourceNotificationKey,
                provider = provider,
                receivedAt = candidate.postTime,
                transactionAt = candidate.transactionTimestamp,
                timestampSource = origin.name,
                status = candidate.status?.name,
                currency = candidate.currency,
                paymentRail = candidate.paymentRail,
                referenceId = candidate.referenceId,
                utr = candidate.utr,
                rrn = candidate.rrn,
                upiTransactionId = candidate.upiTransactionId,
                upiId = candidate.upiId,
                bank = candidate.bank,
                cardSuffix = candidate.cardSuffix,
                parserVersion = 1,
                timestampPrecision = precision.name
            )
        }
    }
}
