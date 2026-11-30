package com.example.farmapp.farmerpurchases

import com.example.farmapp.checkout.*
import com.example.farmapp.network.*
import com.example.farmapp.network.canonical.*
import com.example.farmapp.orders.*
import com.example.farmapp.supplier.supplierAuth
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response
import java.lang.reflect.Proxy
import java.math.BigDecimal

class FarmerQuoteAmountTest {
    private class Fixture {
        val sessions = signedInStore(supplierAuth().copy(role = "FARMER"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val items = mapOf(340L to 1)
        val delivery = DeliverySelection.Station(3)
        var saved: FarmerTransactionRecord? = null
        var writes = 0
        var responseAmount: BigDecimal? = null
        var loseResponse = false
        var requestedCart: Long? = null
        var quote = CheckoutQuote("q1", null, BigDecimal("1.00"), BigDecimal("1.00"), BigDecimal("2.00"),
            "KES", "2099-01-01T00:00:00Z", "PICKUP_STATION", pickupStationId = 3, cartId = 145,
            items = listOf(CheckoutQuoteItem(340, 1, BigDecimal("1.00"), BigDecimal("1.00"))))
        private fun <T> ok(value: T) = Response.success(CanonicalApiResponse(true, data = value))
        val api = object : FarmerTransactionApi {
            override suspend fun prepare(session: SessionSnapshot) = ok(FarmerPreparedCart(145, 42, "ACTIVE"))
            override suspend fun start(cartId: Long, session: SessionSnapshot) = ok(Unit)
            override suspend fun quote(request: FarmerQuoteRequest, session: SessionSnapshot): Response<CanonicalApiResponse<CheckoutQuote>> {
                requestedCart = request.cartId
                return ok(quote)
            }
            override suspend fun order(request: FarmerQuoteOrder, session: SessionSnapshot): Response<CanonicalApiResponse<BuyerStkResponse>> {
                writes++
                assertEquals(quote.quoteId, request.quoteId)
                if (loseResponse) throw java.net.SocketTimeoutException("Synthetic uncertain dispatch")
                return ok(BuyerStkResponse(paymentId = 501, amount = responseAmount ?: quote.total, status = "pending"))
            }
        }
        val orders = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BuyerOrdersApi::class.java)) { _, method, _ ->
            when (method.name) {
                "orders" -> ok(emptyList<BuyerOrderDto>())
                "payment" -> ok(PaymentDto(id = 501, amount = responseAmount ?: quote.total, status = "pending"))
                else -> error("Unexpected synthetic operation ${method.name}")
            }
        } as BuyerOrdersApi
        fun controller() = FarmerTransactionController(api, orders, sessions, sessions.session.value,
            object : FarmerTransactionStore {
                override fun read() = saved
                override fun write(record: FarmerTransactionRecord) { saved = record }
            }, scope, true, paymentAllowed = { true })
        fun approval() = FarmerQuoteApproval.reviewed(checkNotNull(saved), items, delivery.toQuoteRequest())
    }
    private fun scenario(block: Fixture.() -> Unit) {
        val fixture = Fixture()
        try { fixture.block() } finally { fixture.scope.cancel() }
    }

    @Test fun oneShillingItemUsesExactQuoteComponentsAndRequiresExplicitApproval() = scenario {
        val c = controller(); c.prepare(items, delivery, BigDecimal.ONE)
        assertEquals(145L, requestedCart)
        assertEquals("KES 1.00", farmerQuoteMoney(saved!!.quote!!.subtotal))
        assertEquals("KES 1.00", farmerQuoteMoney(saved!!.quote!!.deliveryFee))
        assertEquals("KES 2.00", farmerQuoteMoney(saved!!.quote!!.total))
        c.submitOrder("0712345678")
        assertEquals(0, writes)
        val reviewed = approval()
        c.submitOrder("0712345678", reviewed)
        assertEquals(1, writes); assertEquals("PAYMENT_PENDING", saved?.phase)
        assertEquals(501L, saved?.paymentId)
        assertEquals(0, saved!!.quote!!.total.compareTo(c.state.value.payment!!.amount))
        repeat(3) { c.submitOrder("0712345678", reviewed) }
        assertEquals(1, writes)
    }
    @Test fun backendQuoteFieldsAreParsedWithoutSwappingItemsAndDelivery() {
        val parsed = CanonicalJson.gson.fromJson("""{"quoteId":"old","subtotal":400,"deliveryFee":1,"total":401,"currency":"KES","expiresAt":"2099-01-01T00:00:00Z","deliveryMethod":"PICKUP_STATION","pickupStationId":3}""", CheckoutQuote::class.java)
        assertEquals(BigDecimal("400"), parsed.subtotal)
        assertEquals(BigDecimal.ONE, parsed.deliveryFee)
        assertEquals(BigDecimal("401"), parsed.total)
        assertEquals(parsed.total, parsed.subtotal.add(parsed.deliveryFee))
        assertEquals("KES 0.07", farmerQuoteMoney(BigDecimal("0.07")))
    }
    @Test fun cataloguePriceOneAndQuantityOneProduceCartSubtotalOne() {
        val product = com.example.farmapp.data.model.canonical.CanonicalProductDto(id = 340, sellerId = 9,
            sellerType = "supplier", categoryId = 2, name = "Synthetic cultivator", unit = "pieces",
            price = BigDecimal("1.00"), stockQty = 12, reservedQty = 0, soldQty = 0,
            minimumOrderQty = 1, status = "active", images = emptyList()).toFarmerProduct()
        val cart = FarmerPurchaseState(items = mapOf(340L to 1), products = listOf(product), basketVerified = true)
        assertEquals(BigDecimal("1.00"), cart.estimatedSubtotal)
    }
    @Test fun oldPendingProduct337CannotBePresentedAsApprovedProduct340() = scenario {
        saved = FarmerTransactionRecord("previous", mapOf(337L to 1), delivery.toQuoteRequest(), phase = "PAYMENT_PENDING",
            quote = quote.copy(subtotal = BigDecimal("400"), total = BigDecimal("401"), cartId = null, items = null), cartId = 145)
        val before = saved
        val c = controller()
        assertThrows(IllegalArgumentException::class.java) { approval() }
        c.prepare(items, delivery, BigDecimal.ONE)
        c.submitOrder("0712345678")
        c.recover()
        assertEquals(before, saved); assertEquals(0, writes)
    }
    @Test fun oneShillingBasketRejectsFourHundredQuoteEvenWithForgedApproval() = scenario {
        quote = quote.copy(subtotal = BigDecimal("400"), total = BigDecimal("401"),
            items = listOf(CheckoutQuoteItem(340, 1, BigDecimal("400"), BigDecimal("400"))))
        val c = controller(); c.prepare(items, delivery, BigDecimal.ONE)
        assertEquals(BigDecimal.ONE, saved!!.estimatedSubtotal)
        assertNull(saved!!.quote)
        assertTrue(c.state.value.notice!!.contains("400"))
        assertTrue(c.state.value.notice!!.contains("Payment is blocked"))
        assertEquals(0, writes)
        // A legacy persisted QUOTE_READY record cannot evade the controller guard either.
        saved = saved!!.copy(phase="QUOTE_READY", quote=quote)
        assertThrows(IllegalArgumentException::class.java) { approval() }
        val reopened = controller()
        reopened.submitOrder("0712345678", FarmerQuoteApproval(saved!!.key,quote,items,delivery.toQuoteRequest()))
        assertEquals(0, writes)
        assertEquals("QUOTE_READY", saved?.phase)
        assertNull(saved?.paymentId)
    }
    @Test fun freshPriceBaselineCannotOverrideTheReviewedOneShillingBasket() = scenario {
        saved = FarmerTransactionRecord("saved",items,delivery.toQuoteRequest(),phase="QUOTE_READY",
            quote=quote.copy(subtotal=BigDecimal("400"),total=BigDecimal("401"),items=listOf(CheckoutQuoteItem(340,1,BigDecimal("400"),BigDecimal("400")))),
            cartId=145,estimatedSubtotal=BigDecimal.ONE,expectedSubtotal=BigDecimal("400"))
        val before=saved
        val c=controller()
        c.submitOrder("0712345678",FarmerQuoteApproval(saved!!.key,saved!!.quote!!,items,delivery.toQuoteRequest()))
        assertEquals(0,writes); assertEquals(before,saved)
        assertNotNull(farmerQuoteSubtotalIssue(saved!!,items,BigDecimal.ONE))
    }
    @Test fun decimalScaleAndGenuineDeliveryFeeRemainSeparate() = scenario {
        quote=quote.copy(deliveryFee=BigDecimal("12.35"),total=BigDecimal("13.35"))
        val c=controller();c.prepare(items,delivery,BigDecimal("1.000"))
        assertEquals(0,saved!!.quote!!.subtotal.compareTo(BigDecimal.ONE))
        val reviewed=approval();c.submitOrder("0712345678",reviewed)
        assertEquals(1,writes)
        assertEquals(0,reviewed.quote.total.compareTo(c.state.value.payment!!.amount))
        assertEquals(BigDecimal("12.35"),reviewed.quote.deliveryFee)
    }
    @Test fun currentBasketPriceChangeInvalidatesAlreadySavedQuoteBeforeConfirmation() = scenario {
        val c=controller();c.prepare(items,delivery,BigDecimal.ONE)
        assertNull(farmerQuoteSubtotalIssue(saved!!,items,BigDecimal("1.00")))
        assertNotNull(farmerQuoteSubtotalIssue(saved!!,items,BigDecimal("0.75")))
        assertNotNull(farmerQuoteSubtotalIssue(saved!!,mapOf(337L to 1),BigDecimal("400")))
        assertEquals(0,writes)
    }
    @Test fun refreshedOrMutatedQuoteInvalidatesAnOpenConfirmation() = scenario {
        val c = controller(); c.prepare(items, delivery, BigDecimal.ONE)
        val reviewed = approval()
        quote = quote.copy(quoteId = "q2")
        c.refreshQuote(BigDecimal.ONE)
        c.submitOrder("0712345678", reviewed)
        assertEquals(0, writes); assertEquals("QUOTE_READY", saved?.phase)
    }
    @Test fun wrongProductsMissingLinesAndIncorrectQuantitiesNeverReachPayment() {
        for (kind in listOf("missing", "product", "quantity", "expired", "arithmetic")) scenario {
            quote = when (kind) {
                "missing" -> quote.copy(items = null, cartId = null)
                "product" -> quote.copy(items = listOf(quote.items!!.single().copy(productId = 337)))
                "quantity" -> quote.copy(items = listOf(quote.items!!.single().copy(quantity = 2)))
                "expired" -> quote.copy(expiresAt = "2000-01-01T00:00:00Z")
                else -> quote.copy(total = BigDecimal("401"))
            }
            val c = controller(); c.prepare(items, delivery, BigDecimal.ONE)
            assertNull(saved?.quote); assertEquals(0, writes)
        }
    }
    @Test fun uncertainDispatchSurvivesRestartAndCannotBeRepeated() = scenario {
        val c = controller(); c.prepare(items, delivery, BigDecimal.ONE)
        val reviewed = approval(); loseResponse = true
        c.submitOrder("0712345678", reviewed)
        val pending = saved
        saved = CanonicalJson.gson.fromJson(CanonicalJson.gson.toJson(saved), FarmerTransactionRecord::class.java)
        val restarted = controller(); restarted.recover()
        restarted.submitOrder("0712345678", reviewed)
        assertEquals(pending, saved); assertEquals("PAYMENT_PENDING", saved?.phase); assertEquals(1, writes)
    }
    @Test fun mismatchedPaymentAmountRetainsItsIdentityWithoutConfirmationOrRetry() = scenario {
        val c = controller(); c.prepare(items, delivery, BigDecimal.ONE)
        val reviewed = approval(); responseAmount = BigDecimal("401")
        c.submitOrder("0712345678", reviewed)
        assertEquals(501L, saved?.paymentId); assertEquals("PAYMENT_PENDING", saved?.phase)
        assertNull(c.state.value.order)
        c.submitOrder("0712345678", reviewed); assertEquals(1, writes)
    }
}
