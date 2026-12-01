package com.example.farmapp.finance

import com.example.farmapp.farmerpurchases.FarmerPurchaseFixture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

class SellerWalletSummaryTest {
    private val balances="""{"success":true,"data":{"pendingBalance":3200,"availableBalance":12450,"processingBalance":0,"totalPaid":0,"totalEarned":15650}}"""
    @Test fun homeSummaryUsesExistingAuthenticatedReadEndpointsOnly()=runBlocking {
        val f=FarmerPurchaseFixture()
        f.handler={ if(it.url.encodedPath.endsWith("transactions")) """{"success":true,"data":[{"id":2,"transactionType":"sale_credit","amount":25,"description":"Synthetic order payout"}]}""" else balances }
        val data=SellerWalletRepository(f.api(),f.sessions,f.expected,WalletSellerRole.FARMER).loadSummary()
        assertEquals(BigDecimal("12450"),data.balances.available)
        assertEquals("Synthetic order payout",data.transactions!!.first().detail)
        assertEquals(listOf("/api/v1/wallet/me","/api/v1/wallet/me/transactions"),f.requests.map {it.url.encodedPath})
        assertTrue(f.requests.all {it.method=="GET" && it.tag(com.example.farmapp.network.SessionSnapshot::class.java)==f.expected})
        assertEquals("createdAt,desc",f.requests.last().url.queryParameter("sort"))
        assertEquals("25",f.requests.last().url.queryParameter("size"))
    }
    @Test fun existingProfileWalletStillLoadsAllItsSections()=runBlocking {
        val f=FarmerPurchaseFixture()
        f.handler={ request -> when {
            request.url.encodedPath.endsWith("transactions") || request.url.encodedPath.endsWith("payout-accounts") -> """{"success":true,"data":[]}"""
            request.url.encodedPath.endsWith("earnings") -> """{"success":true,"data":{"totalEarned":15650}}"""
            else -> balances
        } }
        val data=SellerWalletRepository(f.api(),f.sessions,f.expected,WalletSellerRole.FARMER).load()
        assertEquals(BigDecimal("15650"),data.earnings)
        assertTrue(data.payoutAccounts!!.isEmpty());assertTrue(data.sectionErrors.isEmpty())
        assertEquals(listOf("/api/v1/wallet/me","/api/v1/wallet/me/transactions","/api/v1/wallet/me/earnings","/api/v1/wallet/me/payout-accounts"),f.requests.map {it.url.encodedPath})
    }
    @Test fun negativeAdjustmentsDeductionsAndWithdrawalReversalsKeepCorrectSigns()=runBlocking {
        val f=FarmerPurchaseFixture()
        f.handler={ if(it.url.encodedPath.endsWith("transactions")) """{"success":true,"data":[{"id":1,"transactionType":"adjustment","amount":-7},{"id":2,"transactionType":"commission_deduction","amount":3},{"id":3,"transactionType":"withdrawal_reversal","amount":4}]}""" else balances }
        val data=SellerWalletRepository(f.api(),f.sessions,f.expected,WalletSellerRole.FARMER).loadSummary()
        assertEquals(listOf(BigDecimal("-7"),BigDecimal("-3"),BigDecimal("4")),data.transactions!!.map {it.amount})
    }
    @Test fun unavailableActivityDoesNotBecomeAnEmptyWallet()=runBlocking {
        val f=FarmerPurchaseFixture()
        f.handler={request -> f.status=if(request.url.encodedPath.endsWith("transactions")) 500 else 200;balances}
        val data=SellerWalletRepository(f.api(),f.sessions,f.expected,WalletSellerRole.FARMER).loadSummary()
        assertNull(data.transactions);assertFalse(walletIsEmpty(data));assertTrue(data.sectionErrors.containsKey("Transactions"))
    }
    @Test fun missingBalanceIsAnErrorRatherThanFabricatedZero()=runBlocking {
        val f=FarmerPurchaseFixture();f.handler={ """{"success":true,"data":{}}""" }
        try { SellerWalletRepository(f.api(),f.sessions,f.expected,WalletSellerRole.FARMER).loadSummary();fail("Missing balances accepted") }
        catch (_:IllegalStateException) {}
    }
    @Test fun anotherRoleCannotReadFarmerSummary()=runBlocking {
        val f=FarmerPurchaseFixture();f.session.value=f.expected.copy(auth=f.expected.auth!!.copy(role="BUYER"))
        try { SellerWalletRepository(f.api(),f.sessions,f.expected,WalletSellerRole.FARMER).loadSummary();fail("Role mismatch accepted") }
        catch (_:IllegalStateException) {}
        assertTrue(f.requests.isEmpty())
    }
}
