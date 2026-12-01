package com.example.farmapp.finance

import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

class WalletStripStateTest {
    private fun state(hidden:Boolean=false) = WalletCardState(data=SellerWalletSnapshot(
        SellerWalletBalances(BigDecimal("3200"),BigDecimal("12450"),BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO),emptyList(),null,null),hidden=hidden)
    @Test fun compactProfileFormattingKeepsCentsAndGroupsWholeAmounts() {
        assertEquals("KES 12,450",walletCompactMoney(BigDecimal("12450.00")))
        assertEquals("KES 12,450.25",walletCompactMoney(BigDecimal("12450.25")))
        assertEquals("KES 0.07",walletCompactMoney(BigDecimal("0.07")))
        assertEquals("KES 0.00",walletMoney(BigDecimal.ZERO))
    }
    @Test fun populatedAccessibilityIncludesExactBalancePendingAndDestination() {
        val description=walletStripDescription(state())
        assertTrue(description.contains("12,450.00 Kenyan shillings"))
        assertTrue(description.contains("3,200 pending"));assertTrue(description.endsWith("Opens wallet."))
    }
    @Test fun hiddenAccessibilityNeverDisclosesAnyAmount() {
        val description=walletStripDescription(state(true))
        assertFalse(description.contains("12,450"));assertFalse(description.contains("3,200"));assertTrue(description.contains("hidden"))
    }
    @Test fun loadingAndErrorDescriptionsDoNotInventZeroBalances() {
        assertEquals("Loading wallet. Opens wallet.",walletStripDescription(WalletCardState(loading=true)))
        assertTrue(walletStripDescription(WalletCardState(error="Synthetic")).contains("Couldn't load"))
        assertFalse(walletStripDescription(WalletCardState(error="Synthetic")).contains("0.00"))
    }
    @Test fun zeroPendingDoesNotAppearInAccessibility() {
        val original=state();val snapshot=original.data!!
        val updated=original.copy(data=snapshot.copy(balances=snapshot.balances.copy(pending=BigDecimal.ZERO)))
        assertFalse(walletStripDescription(updated).contains("pending"))
    }
}
