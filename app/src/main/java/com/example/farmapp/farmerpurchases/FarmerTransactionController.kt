package com.example.farmapp.farmerpurchases

import com.example.farmapp.checkout.*
import com.example.farmapp.network.*
import com.example.farmapp.network.canonical.CanonicalApiResponse
import com.example.farmapp.marketplace.MarketplaceRepository
import com.example.farmapp.orders.*
import com.example.farmapp.payments.mpesaPhone
import com.example.farmapp.payments.paymentOutcome
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import retrofit2.Response
import retrofit2.http.*
import java.time.Instant
import java.util.UUID

internal data class FarmerPreparedCart(val id: Long, val buyerId: Long, val status: String)
internal data class FarmerQuoteRequest(val deliveryMethod: String, val addressId: Long?, val pickupLocation: String?,
    val pickupStationId: Long?, val cartId: Long? = null)
internal data class FarmerQuoteOrder(val quoteId: String, val phoneNumber: String?) {
    override fun toString() = "FarmerQuoteOrder(redacted)"
}
internal data class FarmerIntentRequest(val orderId: Long, val phoneNumber: String, val requestId: String) {
    override fun toString() = "FarmerIntentRequest(redacted)"
}
internal interface FarmerTransactionApi {
    @POST("checkout/validate") suspend fun prepare( @Tag session: SessionSnapshot): Response<CanonicalApiResponse<FarmerPreparedCart>>
    @POST("carts/{cartId}/checkout") suspend fun start(@Path("cartId") cartId: Long, @Tag session: SessionSnapshot): Response<CanonicalApiResponse<Unit>>
    @POST("checkout/delivery-quote") suspend fun quote(@Body request: FarmerQuoteRequest, @Tag session: SessionSnapshot): Response<CanonicalApiResponse<CheckoutQuote>>
    @POST("checkout/order") suspend fun order(@Body request: FarmerQuoteOrder, @Tag session: SessionSnapshot): Response<CanonicalApiResponse<BuyerStkResponse>>
}
internal data class FarmerTransactionRecord(val key: String,
    @field:com.google.gson.annotations.JsonAdapter(JournalProductMapAdapter::class) val items: Map<Long, Int>, val delivery: CheckoutQuoteRequest,
    val phase: String = "PREPARING", val quote: CheckoutQuote? = null, val orderId: Long? = null,
    val paymentKey: String? = null, val paymentId: Long? = null, val quoteRequestId: String? = null, val cartId: Long? = null,
    val phoneNumber: String? = null, val beforeOrderIds: Set<Long>? = emptySet(),
    val estimatedSubtotal: java.math.BigDecimal? = null, val expectedSubtotal: java.math.BigDecimal? = null)

/** Immutable values shown in the payment confirmation, bound to one checkout and basket. */
internal data class FarmerQuoteApproval(val checkoutKey: String, val quote: CheckoutQuote,
    val items: Map<Long, Int>, val delivery: CheckoutQuoteRequest) {
    companion object {
        fun reviewed(record: FarmerTransactionRecord, items: Map<Long, Int>, delivery: CheckoutQuoteRequest): FarmerQuoteApproval {
            require(record.phase == "QUOTE_READY" && record.items == items && record.delivery == delivery)
            require(farmerQuoteSubtotalIssue(record, items, record.estimatedSubtotal) == null)
            return FarmerQuoteApproval(record.key, checkNotNull(record.quote).copy(items = record.quote.items?.toList()), items.toMap(), delivery)
        }
    }
}
/** Price disagreement is a blocker, not an amount the confirmation dialog can override. */
internal fun farmerQuoteSubtotalIssue(record: FarmerTransactionRecord, items: Map<Long, Int>, subtotal: java.math.BigDecimal?): String? {
    if (record.items != items) return "This saved checkout belongs to different products. Your current cart was retained; resolve the earlier checkout before paying."
    if (subtotal == null) return "Refresh product prices before approving this quote. No new payment was requested."
    val quote = record.quote ?: return "A verified delivery quote is required before payment."
    val baselines = listOfNotNull(subtotal, record.estimatedSubtotal, record.expectedSubtotal)
    val mismatch = baselines.firstOrNull { it.compareTo(quote.subtotal) != 0 }
    return mismatch?.let {
        "Items subtotal mismatch: selected products KES ${it.toPlainString()}, backend quote KES ${quote.subtotal.toPlainString()}. Payment is blocked. Refresh product prices and reconcile the quoted cart; the server quote was not overridden."
    }
}

internal interface FarmerTransactionStore {
    fun read(): FarmerTransactionRecord?
    fun write(record: FarmerTransactionRecord)
    fun archive(record: FarmerTransactionRecord) {}
}
internal data class FarmerTransactionState(val busy: Boolean = false, val record: FarmerTransactionRecord? = null,
    val order: BuyerOrderDto? = null, val payment: PaymentDto? = null, val notice: String? = null)

/** The quote checkout endpoint sends STK and creates the order only after Daraja confirms payment. */
internal class FarmerTransactionController(private val api: FarmerTransactionApi, private val orders: BuyerOrdersApi,
    private val sessions: SessionStore, private val expected: SessionSnapshot, private val disk: FarmerTransactionStore,
    private val scope: CoroutineScope, val enabled: Boolean, private val pollMs: Long = 5000,
    private val now: () -> Instant = Instant::now,
    private val reportFailure: (Throwable) -> Unit = {},
    private val paymentAllowed: () -> Boolean = BuyerMpesaEnvironment::ready,
    private val serverCart: FarmerCartRepository? = null,
    private val marketplace: MarketplaceRepository? = null) {
    private val mutable = MutableStateFlow(FarmerTransactionState())
    val state = mutable.asStateFlow()
    private var readable = true
    private var polling: Job? = null
    private val sessionGuard = CheckoutSessionGuard(sessions, expected, FarmerPurchaserPolicy)
    private class ClientValidation(message: String) : Exception(message)
    private class BackendRejection(val status: Int, val code: String? = null, detail: String? = null) :
        Exception(buildString {
            append("Farmer checkout backend rejected the request (HTTP $status")
            code?.let { append(", $it") }
            append(").")
            detail?.let { append(" ").append(it) }
        })
    private fun safeBackendDetail(value: String?): String? = value
        ?.replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.take(240)
    private fun <T> reject(response: Response<CanonicalApiResponse<T>>): BackendRejection {
        val body = response.body()
        val detail = safeBackendDetail(body?.error?.details ?: body?.message)
        val code = safeBackendDetail(body?.error?.code)
        if (response.isSuccessful) return BackendRejection(response.code(), code, detail)
        val raw = runCatching { response.errorBody()?.string() }.getOrNull()
        val parsed = runCatching {
            com.google.gson.JsonParser.parseString(raw).asJsonObject
        }.getOrNull()
        val error = parsed?.getAsJsonObject("error")
        val parsedCode = safeBackendDetail(error?.get("code")?.takeIf { it.isJsonPrimitive }?.asString)
        val parsedDetail = safeBackendDetail(error?.get("details")?.takeIf { it.isJsonPrimitive }?.asString
            ?: parsed?.get("message")?.takeIf { it.isJsonPrimitive }?.asString)
        return BackendRejection(response.code(), parsedCode, parsedDetail)
    }
    private fun requireDelivery(selection: DeliverySelection) {
        when (selection) {
            is DeliverySelection.Door -> check(selection.addressId > 0)
            is DeliverySelection.Station -> check(selection.pickupStationId > 0)
            is DeliverySelection.TypedPickup ->
                throw ClientValidation("Select a saved delivery address or an available pickup station before requesting a quote or creating an order.")
        }
    }
    private fun requireDelivery(request: CheckoutQuoteRequest) {
        val validDoor = request.deliveryMethod == "DOOR_DELIVERY" && request.addressId != null &&
            request.addressId > 0 && request.pickupStationId == null && request.pickupLocation == null
        val validStation = request.deliveryMethod == "PICKUP_STATION" && request.addressId == null &&
            request.pickupStationId != null && request.pickupLocation == null
        if (!validDoor && !validStation) {
            throw ClientValidation("Select a saved delivery address or an available pickup station before requesting a quote or creating an order.")
        }
        request.pickupStationId?.let { check(it > 0) }
    }
    init {
        try { mutable.value = FarmerTransactionState(record = disk.read()) }
        catch (_: Exception) { readable = false; mutable.value = FarmerTransactionState(notice = "Saved checkout cannot be read. No record was replaced.") }
    }
    private fun current(): SessionSnapshot = sessionGuard.current(CheckoutOperation.READ_ORDERS).also {
        check(enabled && readable)
    }
    private fun save(record: FarmerTransactionRecord) {
        current(); disk.write(record); mutable.update { it.copy(record = record) }
    }
    private suspend fun <T> request(action: suspend (SessionSnapshot) -> Response<CanonicalApiResponse<T>>): T {
        val response = action(current())
        try { current() } catch (e: Exception) { response.errorBody()?.close(); throw e }
        if (!response.isSuccessful) {
            throw reject(response)
        }
        response.body()?.takeIf { it.success == false }?.let { throw reject(response) }
        return response.requirePurchaseData()
    }
    private fun verifiedQuote(quote: CheckoutQuote, cartId: Long, items: Map<Long, Int>,
        delivery: CheckoutQuoteRequest): CheckoutQuote {
        try { verifiedCheckoutQuote(quote, delivery, now()) }
        catch (_: Exception) { throw ClientValidation("The delivery quote did not match the selected delivery details, totals, or expiry.") }
        val hasCartId = quote.cartId != null
        val hasItems = quote.items != null
        if (!hasCartId || !hasItems) throw ClientValidation("The backend quote must include its cart ID and priced product lines before payment can be approved. No payment was requested.")
        if (hasCartId) try { verifyQuotedBasket(quote, cartId, items) }
        catch (_: Exception) { throw ClientValidation("The quoted cart or priced item lines did not match the saved basket. No purchase order was created.") }
        val record = checkNotNull(state.value.record)
        farmerQuoteSubtotalIssue(record.copy(quote = quote), items, record.estimatedSubtotal)?.let { throw ClientValidation(it) }
        return quote
    }
    private fun run(action: suspend () -> Unit) {
        if (state.value.busy) return
        mutable.update { it.copy(busy = true, notice = null) }
        scope.launch {
            try { current(); action() }
            catch (e: CancellationException) { throw e }
            catch (failure: Exception) {
                reportFailure(failure)
                val saved = state.value.record
                val notice = when {
                    failure is ClientValidation -> failure.message
                    saved?.phase == "PAYMENT_PENDING" && saved.paymentId != null ->
                        "Payment was requested, but its result could not be verified. Refresh checkout status before trying again."
                    saved?.phase == "PAYMENT_PENDING" && failure is BackendRejection ->
                        "${failure.message} No payment ID was returned. Check My purchases before starting another checkout; no request was retried."
                    saved?.phase == "PAYMENT_PENDING" && failure is java.io.IOException ->
                        "The checkout response was interrupted and no payment ID was received. The request may have reached the backend. Check My purchases; no prompt was retried."
                    else -> "Checkout is pending or could not be verified. Refresh to reconcile the saved request before trying again."
                }
                mutable.update { it.copy(notice = notice) }
            }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }
    fun prepare(items: Map<Long, Int>, delivery: DeliverySelection, estimatedSubtotal: java.math.BigDecimal? = null,
        transactionKey: String = UUID.randomUUID().toString()) = run {
        check(state.value.record == null || state.value.record?.phase in setOf("QUOTE_READY", "CONFIRMED", "PAYMENT_FAILED", "PAYMENT_CANCELLED")) { "Recover saved checkout first" }
        require(items.isNotEmpty() && items.size <= 100 && items.all { it.key > 0 && it.value > 0 })
        requireDelivery(delivery)
        require(estimatedSubtotal == null || estimatedSubtotal.signum() > 0)
        polling?.cancel()
        polling = null
        state.value.record?.let(disk::archive)
        save(FarmerTransactionRecord(transactionKey, items.toSortedMap(), delivery.toQuoteRequest(), estimatedSubtotal = estimatedSubtotal))
        prepareSaved()
    }
    private suspend fun freshSubtotal(items: Map<Long, Int>, quote: CheckoutQuote? = null): java.math.BigDecimal? {
        val catalogue = marketplace ?: return null
        var subtotal = java.math.BigDecimal.ZERO
        for ((productId, quantity) in items.toSortedMap()) {
            val product = catalogue.detail(current(), productId)
            current()
            check(product.productId.toLongOrNull() == productId && product.sellerId != expected.auth!!.userId)
            FarmerPurchaserPolicy.validateQuantity(product, quantity)
            if (quote != null && quote.items?.singleOrNull { it.productId == productId }?.unitPrice?.compareTo(product.unitPrice) != 0)
                throw ClientValidation("The quoted unit price for product #$productId differs from its current catalogue price. Payment is blocked; refresh prices and request a new quote.")
            subtotal = subtotal.add(product.unitPrice.multiply(quantity.toBigDecimal()))
        }
        return subtotal
    }
    private suspend fun prepareSaved() {
        var record = state.value.record!!
        requireDelivery(record.delivery)
        if (record.cartId == null) {
            // A failed/cancelled payment leaves its cart in CHECKOUT_PROCESSING. Start the next
            // attempt on a new ACTIVE cart and reapply exact saved quantities before checkout.
            serverCart?.let { cart -> record.items.toSortedMap().forEach { (productId, quantity) ->
                cart.add(productId, quantity)
            } }
        }
        freshSubtotal(record.items)?.let { subtotal ->
            record = record.copy(expectedSubtotal = subtotal)
            save(record)
        }
        val cartId = if (record.cartId == null) {
            val cart = request { api.prepare(it) }
            check(cart.id > 0 && cart.buyerId == expected.auth!!.userId.toLong() && cart.status == "ACTIVE")
            save(record.copy(cartId = cart.id, phase = "START_PENDING"))
            val response = api.start(cart.id, current())
            current()
            check(response.isSuccessful && response.body()?.success == true) { "Cart preparation was not acknowledged. Refresh cart and orders before continuing." }
            save(state.value.record!!.copy(phase = "PREPARING"))
            cart.id
        } else record.cartId
        val selection = record.delivery
        val quote = request { api.quote(FarmerQuoteRequest(selection.deliveryMethod, selection.addressId,
            selection.pickupLocation, selection.pickupStationId, cartId), it) }
        val verified = verifiedQuote(quote, cartId, record.items, selection)
        save(state.value.record!!.copy(phase = "QUOTE_READY", quote = verified))
    }
    fun submitOrder(phoneInput: String, approval: FarmerQuoteApproval? = null) = run {
        val record = state.value.record!!
        if (record.phase != "QUOTE_READY" || approval == null || approval.checkoutKey != record.key ||
            approval.items != record.items || approval.delivery != record.delivery || approval.quote != record.quote || record.estimatedSubtotal == null)
            throw ClientValidation("Review and explicitly approve the current basket and final quote before requesting payment.")
        requireDelivery(record.delivery)
        val phone = try { mpesaPhone(phoneInput) }
        catch (_: Exception) { throw ClientValidation("Enter a valid Kenyan M-Pesa phone number before requesting payment.") }
        verifiedQuote(record.quote!!, record.cartId ?: throw ClientValidation("The saved cart ID is unavailable. Reconcile checkout before continuing."),
            record.items, record.delivery)
        val quote = record.quote!!
        freshSubtotal(record.items, quote)?.let { fresh ->
            if (fresh.compareTo(quote.subtotal) != 0)
                throw ClientValidation("Current product subtotal KES ${fresh.toPlainString()} differs from the quoted KES ${quote.subtotal.toPlainString()}. Payment is blocked; refresh prices and reconcile the cart.")
        }
        check(paymentAllowed()) { "Sandbox payment configuration is required." }
        save(record.copy(phase = "PAYMENT_PENDING", phoneNumber = phone, paymentId = null,
            orderId = null, beforeOrderIds = emptySet()))
        val result = request { api.order(FarmerQuoteOrder(quote.quoteId, phone), it) }
        val paymentId = result.paymentId?.takeIf { it > 0 }
        if (paymentId != null) {
            // Persist the attempt ID before validating the rest of the response. If the server
            // accepted the prompt but returned a mismatched/partial payload, status recovery
            // must still query that same attempt instead of inviting a duplicate prompt.
            save(state.value.record!!.copy(paymentId = paymentId))
            check(result.orderId == null && result.amount?.compareTo(quote.total) == 0) {
                "The backend payment response did not match the reviewed quote. The same payment attempt was saved for status checks; do not send another prompt."
            }
            reconcilePayment()
            poll()
            return@run
        }
        // Backend is idempotent for a quote that already produced an order: after successful
        // callback it returns {orderId, amount, status: PAID} instead of a second payment ID.
        // This is the normal recovery result when the first response was lost after payment.
        val completedOrderId = result.orderId?.takeIf { it > 0 }
        if (completedOrderId != null && result.amount?.compareTo(quote.total) == 0) {
            val completed = request { orders.order(completedOrderId, it) }
            validateFarmerPurchaseOrder(completed, expected.auth!!.userId.toLong())
            check(completed.id == completedOrderId && paymentOutcome(completed.paymentStatus) == "confirmed")
            FarmerCheckoutContract.verifyOrder(completed, expected.auth!!.userId.toLong(), record.items, quote)
            mutable.update { it.copy(order = completed) }
            save(state.value.record!!.copy(phase = "CONFIRMED", orderId = completedOrderId))
            return@run
        }
        throw ClientValidation("The backend did not return a usable payment ID or a verified paid order. Refresh checkout status before retrying; do not send another prompt.")
    }
    fun refreshQuote(estimatedSubtotal: java.math.BigDecimal? = null) = run {
        val record = state.value.record!!
        check(record.phase in setOf("QUOTE_READY", "PAYMENT_FAILED", "PAYMENT_CANCELLED"))
        require(estimatedSubtotal == null || estimatedSubtotal.signum() > 0)
        save(record.copy(phase = "PREPARING", quote = null, paymentId = null, orderId = null,
            estimatedSubtotal = estimatedSubtotal ?: record.estimatedSubtotal,
            quoteRequestId = UUID.randomUUID().toString()))
        prepareSaved()
    }
    private suspend fun recoverOrder() = reconcilePayment()
    private suspend fun readOrder(): BuyerOrderDto {
        val record = state.value.record!!
        val orderId = record.orderId!!
        val purchaserId = expected.auth!!.userId.toLong()
        val order = try { request { orders.order(orderId, it) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            throw ClientValidation("Purchase order #$orderId was created, but its details could not be loaded. Refresh order details; no payment prompt was sent.")
        }
        if (order.id != orderId || order.buyerId != purchaserId)
            throw ClientValidation("Purchase order #$orderId was created, but its identity or owner could not be verified. No payment prompt was sent.")
        try { validateFarmerPurchaseOrder(order, purchaserId) }
        catch (_: Exception) {
            throw ClientValidation("Purchase order #$orderId was created, but its amounts, delivery details, or ownership could not be verified. No payment prompt was sent.")
        }
        try { FarmerCheckoutContract.verifyOrder(order, purchaserId, record.items, record.quote!!) }
        catch (_: Exception) {
            throw ClientValidation("Purchase order #$orderId was created, but its details did not match the reviewed quote. No payment prompt was sent.")
        }
        mutable.update { it.copy(order = order) }
        return order
    }
    fun initiate(phone: String) = submitOrder(phone)
    private suspend fun reconcilePayment() {
        val record = state.value.record!!
        val paymentId = record.paymentId
        if (paymentId == null) {
            mutable.update { it.copy(notice = "The checkout request returned no payment ID. No payment prompt was retried. Check My purchases for an order before continuing.") }
            return
        }
        val latest = request { orders.payment(paymentId, it) }
        check(latest.id == paymentId && latest.amount?.compareTo(checkNotNull(record.quote).total) == 0) {
            "The backend payment status did not match this checkout quote. Keep this payment attempt and contact support; do not send another prompt."
        }
        val outcome = paymentOutcome(latest.status)
        check(outcome != "unverified")
        mutable.update { it.copy(payment = latest) }
        when (outcome) {
            "failed" -> save(record.copy(phase = "PAYMENT_FAILED", paymentId = latest.id))
            "cancelled" -> save(record.copy(phase = "PAYMENT_CANCELLED", paymentId = latest.id))
            "confirmed" -> {
                val id = latest.orderId?.takeIf { it > 0 }
                if (id == null) {
                    mutable.update { it.copy(notice = "Payment confirmed. The backend is still linking your order to this payment.") }
                    return
                }
                val verified = request { orders.order(id, it) }
                validateFarmerPurchaseOrder(verified, expected.auth!!.userId.toLong())
                check(verified.id == id && paymentOutcome(verified.paymentStatus) == "confirmed")
                FarmerCheckoutContract.verifyOrder(verified, expected.auth!!.userId.toLong(), record.items, record.quote!!)
                mutable.update { it.copy(order = verified) }
                save(record.copy(phase = "CONFIRMED", orderId = id, paymentId = latest.id))
            }
        }
    }

    fun recover() = run {
        when (state.value.record?.phase) {
            "START_PENDING" -> {
                val record = state.value.record!!
                val response = api.start(checkNotNull(record.cartId), current())
                current()
                check(response.isSuccessful && response.body()?.success == true)
                save(record.copy(phase = "PREPARING")); prepareSaved()
            }
            "PREPARING" -> prepareSaved() // Backend commits preparation/quote under original keys.
            "ORDER_PENDING" -> recoverOrder()
            "ORDER_CREATED" -> readOrder()
            "PAYMENT_PENDING" -> {
                reconcilePayment()
                if (state.value.record?.phase == "PAYMENT_PENDING" && state.value.record?.paymentId != null) poll()
            }
            "PAYMENT_FAILED", "PAYMENT_CANCELLED", "CONFIRMED" -> reconcilePayment()
        }
    }
    private fun poll() {
        if (polling?.isActive == true) return
        polling = scope.launch {
            val deadline = System.currentTimeMillis() + 120_000L
            var timeoutShown = false
            while (isActive && state.value.record?.phase == "PAYMENT_PENDING" && state.value.record?.paymentId != null) {
                delay(if (timeoutShown) maxOf(pollMs, 10_000L) else pollMs)
                if (state.value.busy) continue
                if (!timeoutShown && System.currentTimeMillis() > deadline) {
                    timeoutShown = true
                    mutable.update { it.copy(notice = "Payment is taking longer than expected. Checking this same order for the backend's final status; no duplicate prompt was sent.") }
                }
                mutable.update { it.copy(busy = true) }
                try { current(); reconcilePayment() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { mutable.update { it.copy(notice = "Waiting for authoritative payment reconciliation. No new prompt was sent.") } }
                finally { mutable.update { it.copy(busy = false) } }
            }
        }
    }
}
