package com.example.farmapp.finance

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

class WalletCardControllerTest {
    private class Memory(var hidden: Boolean=false) : WalletVisibilityStore {
        var fail=false;var writes=0
        override fun read()=hidden
        override fun write(hidden: Boolean) { check(!fail);this.hidden=hidden;writes++ }
    }
    private fun snapshot(available: String="12450.00",pending: String="3200",transactions: List<SellerWalletTransaction>?=emptyList()) = SellerWalletSnapshot(
        SellerWalletBalances(BigDecimal(pending),BigDecimal(available),BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal("15650.00")),transactions,null,null)
    @Test fun loadsRealSourceSnapshotWithoutDerivingOrOverridingBalances()=runBlocking {
        val value=snapshot();var calls=0
        val controller=WalletCardController({calls++;value},Memory()) {true}
        controller.refresh();assertEquals(value,controller.state.value.data);assertEquals(1,calls);assertNull(controller.state.value.error)
    }
    @Test fun failedSourceIsNotReplacedByMockOrZeroAndRetryReloads()=runBlocking {
        var fail=true
        val controller=WalletCardController({check(!fail);snapshot()},Memory()) {true}
        controller.refresh();assertNull(controller.state.value.data);assertEquals("Couldn't load your wallet",controller.state.value.error)
        fail=false;controller.refresh();assertEquals(BigDecimal("12450.00"),controller.state.value.data!!.balances.available)
    }
    @Test fun duplicateRefreshIsSingleFlightAndPublishesLoadingState()=runBlocking {
        val gate=CompletableDeferred<SellerWalletSnapshot>();var calls=0
        val controller=WalletCardController({calls++;gate.await()},Memory()) {true}
        val job=launch(start=CoroutineStart.UNDISPATCHED) {controller.refresh()}
        assertTrue(controller.state.value.loading);controller.refresh();assertEquals(1,calls)
        gate.complete(snapshot());job.join();assertFalse(controller.state.value.loading)
    }
    @Test fun hiddenPreferenceSurvivesControllerRecreationWithoutNetworkOrMoneyWrites() {
        val prefs=Memory();var requests=0
        val controller=WalletCardController({requests++;snapshot()},prefs) {true}
        controller.toggleVisibility();assertTrue(controller.state.value.hidden)
        assertTrue(WalletCardController({snapshot()},prefs) {true}.state.value.hidden)
        assertEquals(1,prefs.writes);assertEquals(0,requests)
    }
    @Test fun failedPreferenceCommitDoesNotClaimSavedOrChangeBalance()=runBlocking {
        val prefs=Memory();val controller=WalletCardController({snapshot()},prefs) {true}
        controller.refresh();prefs.fail=true;controller.toggleVisibility()
        assertFalse(controller.state.value.hidden);assertNotNull(controller.state.value.preferenceError)
        assertEquals(BigDecimal("12450.00"),controller.state.value.data!!.balances.available)
    }
    @Test fun unreadablePrivacyPreferenceFailsClosed() {
        val prefs=object:WalletVisibilityStore {override fun read():Boolean=error("Synthetic");override fun write(hidden:Boolean) {}}
        assertTrue(WalletCardController({snapshot()},prefs) {true}.state.value.hidden)
    }
    @Test fun preferenceNamespacesAreSeparatedByOwnerAndBackend() {
        assertNotEquals(walletVisibilityNamespace("https://one.example/api/v1/","42"),walletVisibilityNamespace("https://one.example/api/v1/","43"))
        assertNotEquals(walletVisibilityNamespace("https://one.example/api/v1/","42"),walletVisibilityNamespace("https://two.example/api/v1/","42"))
    }
    @Test fun formattingUsesKesSeparatorsAndExactDecimalAmounts() {
        assertEquals("KES 12,450.00",walletMoney(BigDecimal("12450.00")))
        assertEquals("KES 0.07",walletMoney(BigDecimal("0.07")))
        assertEquals("KES ••••••",walletVisibleMoney(BigDecimal("12450"),true))
    }
    @Test fun confirmedZeroBalanceAndNoActivityIsEmpty() { assertTrue(walletIsEmpty(snapshot("0","0"))) }
    @Test fun pendingFundsAndUnknownActivityAreNotMisrepresentedAsEmpty() {
        assertFalse(walletIsEmpty(snapshot("0","3200")))
        assertFalse(walletIsEmpty(snapshot("0","0",null)))
    }
    @Test fun nonzeroProcessingFundsAreNotEmpty() {
        val data=snapshot("0","0");assertFalse(walletIsEmpty(data.copy(balances=data.balances.copy(processing=BigDecimal.ONE))))
    }
    @Test fun latestTransactionKeepsServerOrderAndSignedAmount()=runBlocking {
        val row=SellerWalletTransaction("2","Withdrawal","Synthetic debit","Completed",BigDecimal("-125.50"),null)
        val data=snapshot(transactions=listOf(row,row.copy(id="1",amount=BigDecimal.TEN)))
        val controller=WalletCardController({data},Memory()) {true};controller.refresh()
        assertEquals(row,controller.state.value.data!!.transactions!!.first())
    }
    @Test fun sessionChangeDuringReadDiscardsPrivateData()=runBlocking {
        var current=true
        val controller=WalletCardController({current=false;snapshot()},Memory()) {current}
        controller.refresh();assertNull(controller.state.value.data);assertNotNull(controller.state.value.error)
    }
    @Test fun staleSessionCannotLoadOrChangeVisibility()=runBlocking {
        var reads=0;val prefs=Memory()
        val controller=WalletCardController({reads++;snapshot()},prefs) {false}
        controller.refresh();controller.toggleVisibility();assertEquals(0,reads);assertEquals(0,prefs.writes)
    }
    @Test fun cancellationReleasesRefreshGuard()=runBlocking {
        var gate:CompletableDeferred<SellerWalletSnapshot>?=CompletableDeferred()
        val controller=WalletCardController({gate?.await() ?: snapshot()},Memory()) {true}
        val job=launch(start=CoroutineStart.UNDISPATCHED) {controller.refresh()};job.cancelAndJoin()
        assertFalse(controller.state.value.loading);gate=null;controller.refresh();assertNotNull(controller.state.value.data)
    }
}
