package com.subhashrelangi.arctrackr.ui

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.isPaymentReturn

internal val Expense.returnLabel: String?
    get() = when {
        !isPaymentReturn -> null
        relationshipType == TransactionRelationshipType.REVERSAL -> "Reversal"
        else -> "Refund"
    }
