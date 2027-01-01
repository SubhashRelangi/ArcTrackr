package com.subhashrelangi.arctrackr.backup

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Production-quality JSON Serializer and Parser for ArcTrackr full backup files (Milestone 15).
 *
 * Guarantees:
 * - Uses streaming [JsonWriter] and [JsonReader] to handle large datasets efficiently.
 * - Deterministic serialization with SHA-256 integrity checksum calculation.
 * - Protects against malformed JSON and enforces strict character encoding (UTF-8).
 */
object BackupSerializer {

    val gson: Gson = GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()

    /**
     * Serializes the [ArcTrackrBackupPayload] into the given [OutputStream].
     * Automatically calculates the checksum and updates the metadata before writing.
     */
    fun writePayload(payload: ArcTrackrBackupPayload, outputStream: OutputStream): BackupMetadata {
        val calculatedChecksum = computePayloadChecksum(payload)
        val finalMetadata = payload.metadata.copy(
            checksum = calculatedChecksum,
            entityCounts = BackupEntityCounts(
                transactions = payload.transactions.size,
                categories = payload.categories.size,
                accounts = payload.accounts.size,
                rules = payload.rules.size,
                aliases = payload.aliases.size,
                budgets = payload.budgets.size,
                budgetAlertStates = payload.budgetAlertStates.size
            )
        )
        val finalPayload = payload.copy(metadata = finalMetadata)

        val writer = OutputStreamWriter(outputStream, StandardCharsets.UTF_8).buffered()
        val jsonWriter = JsonWriter(writer).apply {
            setIndent("  ")
        }

        gson.toJson(finalPayload, ArcTrackrBackupPayload::class.java, jsonWriter)
        jsonWriter.flush()
        writer.flush()

        return finalMetadata
    }

    /**
     * Normalizes nullable fields produced by Gson when older/minimal JSON omits list properties.
     */
    @Suppress("USELESS_ELVIS")
    private fun normalizePayload(payload: ArcTrackrBackupPayload): ArcTrackrBackupPayload {
        val rawMeta = payload.metadata ?: BackupMetadata()
        val meta = rawMeta.copy(
            appVersion = rawMeta.appVersion ?: APP_VERSION_NAME,
            checksum = rawMeta.checksum ?: "",
            entityCounts = rawMeta.entityCounts ?: BackupEntityCounts()
        )
        return payload.copy(
            metadata = meta,
            categories = payload.categories ?: emptyList(),
            accounts = payload.accounts ?: emptyList(),
            rules = payload.rules ?: emptyList(),
            aliases = payload.aliases ?: emptyList(),
            budgets = payload.budgets ?: emptyList(),
            budgetAlertStates = payload.budgetAlertStates ?: emptyList(),
            transactions = payload.transactions ?: emptyList(),
            balanceObservations = payload.balanceObservations ?: emptyList(),
            accountMetadata = payload.accountMetadata ?: emptyList(),
            deletedTombstones = payload.deletedTombstones ?: emptyList(),
            rejectedAccounts = payload.rejectedAccounts ?: emptyList()
        )
    }

    /**
     * Deserializes an [ArcTrackrBackupPayload] from an [InputStream].
     * Throws [IllegalArgumentException] if JSON is malformed or invalid.
     */
    fun readPayload(inputStream: InputStream): ArcTrackrBackupPayload {
        val reader = InputStreamReader(inputStream, StandardCharsets.UTF_8).buffered()
        val jsonReader = JsonReader(reader)

        return try {
            val payload = gson.fromJson<ArcTrackrBackupPayload>(jsonReader, ArcTrackrBackupPayload::class.java)
                ?: throw IllegalArgumentException("Backup file is empty or does not contain a valid JSON object")
            normalizePayload(payload)
        } catch (e: Exception) {
            throw IllegalArgumentException("Malformed backup file: ${e.message}", e)
        }
    }

    /**
     * Serializes payload to JSON string (primarily for testing and small previews).
     */
    fun toJsonString(payload: ArcTrackrBackupPayload): String {
        val calculatedChecksum = computePayloadChecksum(payload)
        val finalMetadata = payload.metadata.copy(
            checksum = calculatedChecksum,
            entityCounts = BackupEntityCounts(
                transactions = payload.transactions.size,
                categories = payload.categories.size,
                accounts = payload.accounts.size,
                rules = payload.rules.size,
                aliases = payload.aliases.size,
                budgets = payload.budgets.size,
                budgetAlertStates = payload.budgetAlertStates.size
            )
        )
        val finalPayload = payload.copy(metadata = finalMetadata)
        return gson.toJson(finalPayload)
    }

    /**
     * Deserializes payload from JSON string.
     */
    fun fromJsonString(json: String): ArcTrackrBackupPayload {
        return try {
            val payload = gson.fromJson(json, ArcTrackrBackupPayload::class.java)
                ?: throw IllegalArgumentException("JSON string resulted in null payload")
            normalizePayload(payload)
        } catch (e: Exception) {
            throw IllegalArgumentException("Malformed JSON string: ${e.message}", e)
        }
    }

    /**
     * Computes a deterministic SHA-256 checksum over the payload entities.
     * - Format v1 preserves legacy v1 checksum formula for backward compatibility.
     * - Format v2 covers ALL accounting-critical fields (FIN-020).
     */
    fun computePayloadChecksum(payload: ArcTrackrBackupPayload): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val sb = StringBuilder()

        sb.append(payload.metadata.formatVersion).append("|")
        sb.append(payload.metadata.databaseSchemaVersion).append("|")

        val isV2 = payload.metadata.formatVersion >= 2

        for (cat in payload.categories.sortedBy { it.id }) {
            sb.append("cat:${cat.id}:${cat.name}:${cat.isSystem}")
            if (isV2) sb.append(":${cat.isArchived}:${cat.iconKey}:${cat.colorKey}")
            sb.append("|")
        }
        for (acc in payload.accounts.sortedBy { it.id }) {
            sb.append("acc:${acc.id}:${acc.accountSuffix}:${acc.instrumentType}")
            if (isV2) sb.append(":${acc.institutionId}:${acc.institutionName}:${acc.confidence}:${acc.source}")
            sb.append("|")
        }
        for (tx in payload.transactions.sortedBy { it.id }) {
            sb.append("tx:${tx.id}:${tx.amount}:${tx.dateMillis}:${tx.merchant}|")
            if (isV2) {
                sb.append(
                    "txm:${tx.type}:${tx.isPending}:${tx.amountMinor}:${tx.categoryId}:${tx.categorySource}:" +
                        "${tx.accountId}:${tx.accountSuffix}:${tx.relationshipType}:${tx.relationshipId}:" +
                        "${tx.tag}:${tx.note}:${tx.source}:${tx.timestampSource}:${tx.timestampPrecision}|"
                )
            }
            tx.evidence?.let { sb.append(gson.toJson(it)).append('|') }
        }
        for (rule in payload.rules.sortedBy { it.id }) {
            sb.append("rule:${rule.id}:${rule.pattern}:${rule.categoryId}")
            if (isV2) sb.append(":${rule.matchType}:${rule.priority}:${rule.isEnabled}")
            sb.append("|")
        }
        for (alias in payload.aliases.sortedBy { it.id }) {
            sb.append("alias:${alias.id}:${alias.alias}:${alias.canonicalMerchant}|")
        }
        for (b in payload.budgets.sortedBy { it.id }) {
            sb.append("b:${b.id}:${b.name}:${b.amountLimit}")
            if (isV2) sb.append(":${b.categoryId}:${b.periodType}:${b.periodAnchor}:${b.warningThreshold}:${b.exceededThreshold}:${b.isEnabled}")
            sb.append("|")
        }
        if (isV2) {
            for (s in payload.budgetAlertStates.sortedBy { it.id }) {
                sb.append("bs:${s.id}:${s.budgetId}:${s.periodStart}:${s.warningSent}:${s.exceededSent}|")
            }
            for (o in payload.balanceObservations.sortedBy { it.id }) {
                sb.append("bo:${o.id}:${o.accountId}:${o.amountMinor}:${o.balanceType}:${o.reliability}:${o.source}:${o.sourceKey}:${o.effectiveAtMillis}:${o.timestampPrecision}:${o.reconciliationState}:${o.discrepancyMinor}|")
            }
            for (m in payload.accountMetadata.sortedBy { it.accountId }) {
                sb.append("am:${m.accountId}:${m.accountSubtype}:${m.isArchived}:${m.isTracked}:${m.creditLimitMinor}:${m.billingCycleDay}:${m.statementDay}:${m.paymentDueDay}|")
            }
            for (t in payload.deletedTombstones.sortedBy { it.sourceKey }) {
                sb.append("dt:${t.sourceType}:${t.sourceKey}:${t.deletedAtMillis}|")
            }
            // Only extend checksum when rejectedAccounts is non-empty so legacy v2 backups remain byte-compatible.
            for (r in payload.rejectedAccounts.orEmpty().sortedBy { it.id }) {
                sb.append("ra:${r.id}:${r.institutionId}:${r.instrumentType}:${r.accountSuffix}:${r.rejectedAtMillis}:${r.reason}|")
            }
        }

        val hashBytes = digest.digest(sb.toString().toByteArray(StandardCharsets.UTF_8))
        return hashBytes.joinToString("") { "%02x".format(it) }
    }
}
