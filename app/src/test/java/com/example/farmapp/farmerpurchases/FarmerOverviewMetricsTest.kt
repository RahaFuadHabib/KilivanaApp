package com.example.farmapp.farmerpurchases

import com.example.farmapp.ui.screens.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class FarmerOverviewMetricsTest {
    private fun metric(f: FarmerPurchaseFixture) = FarmerOverviewCountController {
        farmerOverviewSessionMatches(f.expected, f.session.value)
    }
    @Test fun incomingCountUsesSameSellerSnapshotIncludingPlacedAndCompleted() = runBlocking {
        val f=FarmerPurchaseFixture()
        f.handler={ """{"success":true,"data":[{"id":201,"status":"COMPLETED","total":1,"itemCount":1},{"id":202,"status":"PLACED","total":4,"itemCount":2},{"id":203,"status":"PLACED","total":1,"itemCount":1}]}""" }
        val orders=FarmerSellerOrdersRefreshController()
        orders.refresh { FarmerSellerOrdersRepository(f.api(),f.sessions,f.expected).list() }
        assertEquals(3,orders.orders!!.size)
        assertEquals(setOf("COMPLETED","PLACED"),orders.orders!!.map { it.status }.toSet())
        assertEquals("/api/v1/orders/seller/42",f.requests.single().url.encodedPath)
    }
    @Test fun suppliesCountUsesOwnedPurchaseHistoryNotCartQuantities() = runBlocking {
        val f=FarmerPurchaseFixture();val state=metric(f)
        state.refresh { f.orders.listOrders(42).body()!!.requireData().size }
        assertEquals(1,state.count)
        assertEquals("/api/v1/orders/buyer/42",f.requests.single().url.encodedPath)
        assertEquals(f.expected,f.requests.single().tag(com.example.farmapp.network.SessionSnapshot::class.java))
    }
    @Test fun successfullyEmptyOrderAndSupplyListsShowZero() = runBlocking {
        val f=FarmerPurchaseFixture();f.handler={ """{"success":true,"data":[]}""" }
        val seller=FarmerSellerOrdersRefreshController();seller.refresh { FarmerSellerOrdersRepository(f.api(),f.sessions,f.expected).list() }
        val supply=metric(f);supply.refresh { f.orders.listOrders(42).body()!!.requireData().size }
        assertEquals(0,seller.orders!!.size);assertEquals(0,supply.count)
        assertEquals("0",farmerOverviewMetricText(supply.count,supply.loading,supply.error))
    }
    @Test fun unrequestedLoadingAndFailedMetricsNeverInventZero() = runBlocking {
        val state=FarmerOverviewCountController { true }
        assertEquals("Not loaded",farmerOverviewMetricText(state.count,state.loading,state.error))
        val gate=CompletableDeferred<Int>()
        val job=launch(start=CoroutineStart.UNDISPATCHED) { state.refresh { gate.await() } }
        assertEquals("Loading…",farmerOverviewMetricText(state.count,state.loading,state.error))
        gate.completeExceptionally(java.io.IOException());job.join()
        assertNull(state.count);assertEquals("Retry",farmerOverviewMetricText(state.count,state.loading,state.error))
    }
    @Test fun homeReentryRefreshesAfterCreateAndRemoveWithoutResettingState() = runBlocking {
        val f=FarmerPurchaseFixture();val state=metric(f)
        state.refresh { f.orders.listOrders(42).body()!!.requireData().size };assertEquals(1,state.count)
        f.handler={ """{"success":true,"data":[${FarmerPurchaseFixture.orderJson},${FarmerPurchaseFixture.orderJson.replace("\"id\":105","\"id\":106")}]}""" }
        state.refresh { f.orders.listOrders(42).body()!!.requireData().size };assertEquals(2,state.count)
        f.handler={ """{"success":true,"data":[]}""" }
        state.refresh { f.orders.listOrders(42).body()!!.requireData().size };assertEquals(0,state.count)
        assertEquals(3,f.requests.size)
    }
    @Test fun overlappingRefreshTriggersMakeOneRequest() = runBlocking {
        val state=FarmerOverviewCountController { true };val gate=CompletableDeferred<Int>();var calls=0
        val job=launch(start=CoroutineStart.UNDISPATCHED) { state.refresh { calls++;gate.await() } }
        state.refresh { calls++;99 }
        assertEquals(1,calls);gate.complete(2);job.join();assertEquals(2,state.count)
    }
    @Test fun failureRetainsLastSnapshotAndSuccessfulRetryClearsError() = runBlocking {
        val state=FarmerOverviewCountController { true }
        state.refresh { 4 };state.refresh { throw java.io.IOException() }
        assertEquals(4,state.count);assertNotNull(state.error)
        state.refresh { 5 };assertEquals(5,state.count);assertNull(state.error)
    }
    @Test fun supplyFailureDoesNotDiscardSuccessfulSellerOrders() = runBlocking {
        val f=FarmerPurchaseFixture();val state=metric(f)
        val seller=FarmerSellerOrdersRefreshController();seller.refresh { FarmerSellerOrdersRepository(f.api(),f.sessions,f.expected).list() }
        f.status=403;state.refresh { val response=f.orders.listOrders(42);if (!response.isSuccessful) { response.errorBody()?.close();throw FarmerOverviewReadFailure(response.code()) };response.body()!!.requireData().size }
        assertTrue(state.error!!.contains("permission"));assertNull(state.count);assertEquals(1,seller.orders!!.size)
    }
    @Test fun staleSessionBeforeReadMakesNoRequest() = runBlocking {
        val f=FarmerPurchaseFixture();val state=metric(f);f.stale()
        state.refresh { f.orders.listOrders(42).body()!!.requireData().size }
        assertNull(state.count);assertTrue(f.requests.isEmpty());assertNotNull(state.error)
    }
    @Test fun sessionChangeDuringReadCannotPublishAnotherAccountsCount() = runBlocking {
        val f=FarmerPurchaseFixture();val state=metric(f);f.hook=f::stale
        state.refresh { f.orders.listOrders(42).body()!!.requireData().size }
        assertNull(state.count);assertNotNull(state.error)
    }
    @Test fun matchingUserWithDifferentRoleOriginOrGenerationCannotReuseCount() {
        val f=FarmerPurchaseFixture();val owner=f.expected
        assertTrue(farmerOverviewSessionMatches(owner,owner))
        assertFalse(farmerOverviewSessionMatches(owner.copy(auth=owner.auth!!.copy(role="BUYER")),owner))
        assertFalse(farmerOverviewSessionMatches(owner,owner.copy(auth=owner.auth!!.copy(role="BUYER"))))
        assertFalse(farmerOverviewSessionMatches(owner,owner.copy(auth=owner.auth!!.copy(sessionOrigin="https://other.example/"))))
        assertFalse(farmerOverviewSessionMatches(owner,owner.copy(generation=owner.generation+1)))
        assertFalse(farmerOverviewSessionMatches(owner,owner.copy(auth=owner.auth!!.copy(userId="99"))))
    }
    @Test fun cancelledRefreshDoesNotPublishAndReleasesSingleFlightGuard() = runBlocking {
        val state=FarmerOverviewCountController { true };val gate=CompletableDeferred<Int>()
        val job=launch(start=CoroutineStart.UNDISPATCHED) { state.refresh { gate.await() } }
        job.cancelAndJoin();assertNull(state.count);assertFalse(state.loading)
        state.refresh { 1 };assertEquals(1,state.count)
    }
}
