package com.subhashrelangi.arctrackr.ui

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.isPaymentReturn

internal val Expense.movementLabel: String?
    get() = when {
        relationshipType == TransactionRelationshipType.CARD_REPAYMENT -> "Card repayment"
        relationshipType == TransactionRelationshipType.SELF_TRANSFER -> "Self transfer"
        !isPaymentReturn -> null
        relationshipType == TransactionRelationshipType.REVERSAL -> "Reversal"
        else -> "Refund"
    }
