package com.subhashrelangi.arctrackr.engine.ingestion

import com.google.gson.Gson
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionAnalysis
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Single writer. Only timing, retry count and a random id appear in filenames. */
internal class NotificationInbox(
    private val directory: File,
    private val key: () -> SecretKey,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val gson = Gson()

    companion object {
        const val TTL = 24 * 60 * 60_000L
        private const val MAX_BYTES = 128 * 1024
        private const val MAX_ENTRIES = 128
        private const val MAX_ATTEMPTS = 8

        fun eligible(event: CapturedNotificationInfo): Boolean {
            if (event.isGroupSummary) return false
            val analysis = TransactionAnalysis.analyze(event, TransactionAnalysis.Mode.DIRECT)
            return analysis is TransactionAnalysis.Candidates && analysis.items.any {
                val amount = it.candidate.amount
                !it.isRejected && amount != null && amount.isFinite() && amount > 0 &&
                    it.candidate.status != com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus.FAILED &&
                    it.candidate.status != com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus.DECLINED
            }
        }
    }

    // Returning false asks the caller to use the existing live path without writing plaintext.
    fun enqueue(event: CapturedNotificationInfo): Boolean {
        val bytes = gson.toJson(event).toByteArray()
        if (bytes.size > MAX_BYTES) return false
        directory.mkdirs()
        if (entries().size >= MAX_ENTRIES) return false
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val id = UUID.randomUUID()
        val stamp = now()
        val temp = File(directory, "$id.tmp")
        try {
            FileOutputStream(temp).use {
                it.write(cipher.iv)
                it.write(cipher.doFinal(bytes))
                it.fd.sync()
            }
            return temp.renameTo(File(directory, "${stamp}_0_${stamp}_$id.enc"))
        } finally {
            temp.delete()
        }
    }

    private fun entries() = directory.listFiles().orEmpty().filter { it.extension == "enc" }

    /** Revocation must work even when Android Keystore is unavailable. */
    fun discardAll(): Boolean {
        directory.listFiles()?.forEach { it.delete() }
        return entries().isNotEmpty()
    }

    private fun read(file: File): CapturedNotificationInfo {
        require(file.length() in 29L..(MAX_BYTES + 28L))
        val data = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        return gson.fromJson(cipher.doFinal(data, 12, data.size - 12).decodeToString(), CapturedNotificationInfo::class.java)
    }

    /** Acknowledge only after every candidate finishes. Replay uses the original key and post time. */
    suspend fun drain(
        allowed: (String) -> Boolean,
        persist: suspend (CapturedNotificationInfo) -> List<ExpensePersistenceResult>
    ): Boolean {
        directory.listFiles()?.filter { it.extension == "tmp" }?.forEach { it.delete() }
        for (file in entries().sortedBy { it.name }) {
            val fields = file.nameWithoutExtension.split('_')
            val created = fields.getOrNull(0)?.toLongOrNull()
            val attempt = fields.getOrNull(1)?.toIntOrNull()
            val due = fields.getOrNull(2)?.toLongOrNull()
            val currentNow = now()
            // EXT-006: Tolerate minor backward clock skew without silently destroying queued events;
            // log privacy-safe reason codes for every unrecoverable deletion.
            if (fields.size != 4 || created == null || attempt == null || attempt !in 0 until MAX_ATTEMPTS || due == null) {
                DiagnosticEventManager.logReasonCode(DiagnosticCategory.PERSISTENCE_FAILED, DiagnosticReasonCode.EXTRACTION_FAILED)
                file.delete()
                continue
            }
            val age = currentNow - created
            if (age < 0L) {
                if (-age > TTL) {
                    DiagnosticEventManager.logReasonCode(DiagnosticCategory.NOTIFICATION_IGNORED, DiagnosticReasonCode.INSUFFICIENT_EVIDENCE)
                    file.delete()
                }
                continue
            }
            if (age >= TTL) {
                DiagnosticEventManager.logReasonCode(DiagnosticCategory.NOTIFICATION_IGNORED, DiagnosticReasonCode.INSUFFICIENT_EVIDENCE)
                file.delete()
                continue
            }
            try {
                val event = read(file)
                if (!allowed(event.packageName)) {
                    DiagnosticEventManager.logReasonCode(DiagnosticCategory.NOTIFICATION_IGNORED, DiagnosticReasonCode.ACCOUNT_EXCLUDED, event.packageName)
                    file.delete()
                    continue
                }
                if (currentNow < due) continue
                val results = persist(event)
                currentCoroutineContext().ensureActive()
                if (results.none { it is ExpensePersistenceResult.Error }) {
                    file.delete()
                    continue
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: javax.crypto.AEADBadTagException) {
                DiagnosticEventManager.logReasonCode(DiagnosticCategory.PERSISTENCE_FAILED, DiagnosticReasonCode.EXTRACTION_FAILED)
                file.delete()
                continue
            } catch (_: Exception) {
                // Storage or Keystore may be temporarily unavailable.
            }
            if (attempt + 1 >= MAX_ATTEMPTS) {
                DiagnosticEventManager.logReasonCode(DiagnosticCategory.PERSISTENCE_FAILED, DiagnosticReasonCode.EXTRACTION_FAILED)
                file.delete()
            } else {
                val retryAt = currentNow + (60_000L shl attempt)
                file.renameTo(File(directory, "${created}_${attempt + 1}_${retryAt}_${fields.last()}.enc"))
            }
        }
        return entries().isNotEmpty()
    }
}
