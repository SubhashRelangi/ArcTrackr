package com.subhashrelangi.arctrackr.ui.ledger

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.NumberFormat
import java.util.Locale

/**
 * Clean date section header matching reference mockup:
 * Today • 24 Oct                                       -₹1,820
 * Yesterday • 23 Oct                                   +₹46,310
 */
@Composable
fun LedgerDateHeader(
    dateLabel: String,
    txnCount: Int = 0,
    dayNet: Double = 0.0,
    modifier: Modifier = Modifier
) {
    val isPositive = dayNet >= 0
    val displayText = com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatAmount(
        amount = dayNet,
        showPlusSign = true
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left: Clean Date label (e.g., "Today • 24 Oct")
        Text(
            text = dateLabel,
            color = LedgerColors.TextPrimary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.2).sp
        )

        // Right: Day Net (preserves paise whenever non-zero — FIN-031)
        Text(
            text = displayText,
            color = if (isPositive) LedgerColors.Credit else LedgerColors.TextPrimary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
