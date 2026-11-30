package com.example.farmapp.checkout

import com.example.farmapp.network.SessionSnapshot
import com.example.farmapp.network.SessionStore
import com.example.farmapp.network.canonical.CanonicalApiResponse
import com.example.farmapp.network.canonical.CanonicalResponseFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import retrofit2.Response
import java.math.BigDecimal
import java.time.Instant

/** One workflow; role-specific repositories, policies and validators supply the supported contract. */
internal class CheckoutController<CartData,CreatedOrderId,OrderData>(
    private val repository:CheckoutRepository<CartData,CreatedOrderId,OrderData>,
    private val contract:CheckoutContract<CartData,CreatedOrderId,OrderData>,
    sessions:SessionStore,
    expected:SessionSnapshot,
    policy:PurchaserPolicy,
    private val disk:CheckoutJournalStore,
    private val scope:CoroutineScope,
    private val now:()->Instant={Instant.now()}
) {
    private val sessionGuard=CheckoutSessionGuard(sessions,expected,policy)
    private var journal: CheckoutJournal
    init {
        // Read once so the VersionedCheckoutJournalStore has the correct version before any write.
        val loaded = runCatching { disk.read() }.getOrElse { CheckoutJournal("UNRESOLVED") }
        // Silently reset phases with no server-side order risk so the user never sees a stale
        // warning on a fresh session. Phases where an order may already exist on the server or
        // a cart upload was mid-flight are kept so recover() can reconcile them.
        val safeToReset = loaded.orderId == null && loaded.phase !in setOf(
            "ORDER_PENDING", "PAYMENT_PENDING", "PAYMENT_FAILED", "PAYMENT_CANCELLED", "ORDER_RETURNED", "ORDER_VERIFIED",
            "UPLOAD_PENDING", "QUANTITY_PENDING", "CHECKOUT_PENDING"
        )
        journal = if (safeToReset && loaded.phase != "NONE") {
            runCatching { disk.write(CheckoutJournal()) }
            CheckoutJournal()
        } else loaded
    }
    private val mutable=MutableStateFlow(CheckoutState<OrderData>(quote=journal.quote.takeIf{journal.phase=="QUOTE_READY"},uncertain=journal.phase !in setOf("NONE","QUOTE_READY","ORDER_VERIFIED","CONFIRMED"),
        needsRecovery=journal.orderId!=null,
        notice=if(journal.phase=="NONE")null else "An earlier checkout is saved. Check its status before submitting anything again."))
    val state=mutable.asStateFlow()
    private var paidOrderObserver: ((Long, String, Map<Long, Int>) -> Unit)? = null
    fun observePaidOrders(observer: (Long, String, Map<Long, Int>) -> Unit) { paidOrderObserver = observer }
    private fun completeCart(row: OrderData) {
        if (contract.isPaid(row)) paidOrderObserver?.invoke(contract.orderId(row), checkNotNull(journal.quote).quoteId, journal.items)
    }
    fun matchesCart(items:Map<Long,Int>)=journal.items==items
    private fun current(operation:CheckoutOperation=CheckoutOperation.READ_CART):SessionSnapshot = sessionGuard.current(operation)
    private suspend fun <T> performRequest(operation:CheckoutOperation,action:suspend()->Response<CanonicalApiResponse<T>>):Response<CanonicalApiResponse<T>> {
        current(operation)
        val response=action()
        try{current(operation)}catch(failure:Exception){response.errorBody()?.close();throw failure}
        return response
    }
    private fun save(value:CheckoutJournal){disk.write(value);journal=value}
    private class SubtotalMismatch(message: String): Exception(message)
    private class QuoteContractMismatch(message: String): Exception(message)
    private class Rejected(val stage:String,val status:Int,val code:String?=null,val detail:String?=null):Exception("$stage failed (HTTP $status${code?.let{", $it"}.orEmpty()}). "+listOfNotNull(detail,when(status){
        400,422->"The backend rejected these checkout details. Check quantity, stock and delivery information."
        401,403->"Sign in again or check Buyer permissions."
        404->"The backend could not find the requested cart, product, address or endpoint."
        409->"The backend reported a checkout conflict. Check your existing cart and Orders."
        429->"Too many requests. Wait before trying again."
        else->"The result may be unresolved. Check status before submitting again."})
        .distinct().joinToString(" "))
    private fun safeBackendDetail(value:String?)=value?.replace(Regex("[\\p{Cc}\\p{Cf}]")," ")
        ?.trim()?.takeIf{it.isNotEmpty()}?.take(240)
    private fun <T> envelope(r:Response<CanonicalApiResponse<T>>,stage:String):CanonicalApiResponse<T> {
        if(!r.isSuccessful){
            // Retain only bounded, sanitized backend detail and machine code for actionable feedback.
            val failure=runCatching{r.errorBody()?.use{body->body.charStream().use{reader->
                val buffer=CharArray(8192);val count=reader.read(buffer)
                if(count<=0)null else com.google.gson.JsonParser.parseString(String(buffer,0,count)).asJsonObject
            }}}.getOrNull()
            val error=failure?.get("error")?.takeIf{it.isJsonObject}?.asJsonObject
            val code=safeBackendDetail(error?.get("code")?.takeIf{it.isJsonPrimitive}?.asString)
                ?.takeIf{Regex("[A-Z][A-Z0-9_]{0,63}").matches(it)}
            val detail=safeBackendDetail(error?.get("details")?.takeIf{it.isJsonPrimitive}?.asString
                ?: failure?.get("message")?.takeIf{it.isJsonPrimitive}?.asString)
            throw Rejected(stage,r.code(),code,detail)
        }
        return (r.body() ?: error("$stage returned an incomplete response.")).also{
            try{it.requireSuccess()}catch(e:CanonicalResponseFailure){
                val code=e.errorCode?.takeIf{value->Regex("[A-Z][A-Z0-9_]{0,63}").matches(value)}
                throw Rejected(stage,r.code(),code,safeBackendDetail(it.error?.details ?: it.message))
            }
        }
    }
    private fun <T> data(r:Response<CanonicalApiResponse<T>>,stage:String)=envelope(r,stage).requireData()
    private fun metadata(value:CartData):CheckoutCartMetadata=contract.cartMetadata(value,current().auth!!.userId.toLong())
    private fun launch(action:suspend()->Unit){
        if(mutable.value.busy){
            mutable.update{it.copy(notice="Checkout is already processing. Wait for it to finish before continuing.")}
            return
        }
        mutable.update{it.copy(busy=true,notice=null)}
        scope.launch{try{current();action()}catch(e:CancellationException){throw e}catch(e:Exception){
            if(e is Rejected && e.status in setOf(400,401,403,404,409,422,429)) {
                // Only documented, definite rejections can be resubmitted by another explicit user action.
                if(journal.phase in setOf("UPLOAD_PENDING","QUANTITY_PENDING"))runCatching{save(journal.copy(phase="CART_REJECTED"))}
                // createOrderFromQuote is transactional. A definite 4xx rolls it back, so
                // retain the prepared cart but discard the rejected quote and allow refresh.
                if(journal.phase in setOf("ORDER_PENDING","PAYMENT_PENDING","PAYMENT_FAILED","PAYMENT_CANCELLED") && journal.orderId==null && journal.paymentId==null)runCatching{
                    save(journal.copy(phase="CHECKOUT_ACKNOWLEDGED",quote=null))
                }
            }
            val priceChanged = e is SubtotalMismatch
            val pending=journal.phase !in setOf("NONE","QUOTE_READY","ORDER_VERIFIED") && !priceChanged
            val failureMessage = safeBackendDetail(e.message)
            mutable.update{it.copy(notice=if(e is Rejected)e.message else when(e){
                is SubtotalMismatch->e.message
                is QuoteContractMismatch->e.message
                is java.io.IOException->"Connection interrupted. The last operation may have reached the server. Check checkout status; no write was retried."
                else->failureMessage ?: "Checkout could not be verified. Check status before submitting again."},uncertain=pending,quote=it.quote.takeUnless{pending})}
        }finally{mutable.update{it.copy(busy=false)}}}
    }
    fun prepare(items:Map<Long,Int>,subtotal:BigDecimal,request:CheckoutQuoteRequest)=launch {
        check(items.isNotEmpty() && items.keys.all{it>0} && items.values.all{it>0} && subtotal.signum()>0)
        if(journal.phase in setOf("QUOTE_READY","CHECKOUT_ACKNOWLEDGED") && journal.items!=items) {
            // These phases have not submitted an order, so a different current basket can safely replace them.
            save(CheckoutJournal())
            mutable.update{it.copy(quote=null,order=null,phone="",uncertain=false)}
        }
        check(journal.phase in setOf("NONE","CART_REJECTED","QUOTE_READY","CHECKOUT_ACKNOWLEDGED")){"An earlier checkout is unresolved. Check status instead of submitting again."}
        if(journal.phase in setOf("QUOTE_READY","CHECKOUT_ACKNOWLEDGED")) check(journal.items==items){"A different cart checkout is already in progress."}
        val refreshedSubtotal = repository.refreshedSubtotal(items) ?: subtotal
        if (refreshedSubtotal.compareTo(subtotal) != 0) {
            throw SubtotalMismatch("Product prices changed since the cart was displayed. Refresh the cart and review the updated prices before uploading.")
        }
        if(journal.phase=="CHECKOUT_ACKNOWLEDGED") {
            check(journal.items==items){"A different cart checkout is already in progress."}
            // Preparation already succeeded. Retain its basket and refresh only its price expectation.
            save(journal.copy(expectedSubtotal=refreshedSubtotal))
            refreshQuote(request)
            return@launch
        }
        if(journal.phase=="QUOTE_READY"){
            check(journal.items==items){"A different cart checkout is already in progress."}
            save(journal.copy(expectedSubtotal=refreshedSubtotal,quote=null))
            mutable.update{it.copy(quote=null)}
            refreshQuote(request);return@launch
        }

        // Only recover() may reconcile an interrupted checkout, using its ORIGINAL snapshot.
        // Cart metadata alone cannot prove an upload or an unknown order outcome.
        check(journal.phase in setOf("NONE","CART_REJECTED")){"An earlier checkout is unresolved. Check status instead of submitting again."}
        save(CheckoutJournal("NONE",items,refreshedSubtotal))

        // GET item lines are optional here: upload acknowledgements + quote + exact order readback form the verification chain.
        val response=performRequest(CheckoutOperation.READ_CART){repository.readCart(current().auth!!.userId.toLong())}
        val cartData=if(response.code()==404){response.errorBody()?.close();null}else data(response,"Read cart")
        val cart=cartData?.let(::metadata)
        check(cart==null || cart.status=="ACTIVE"){"An earlier checkout is unresolved. Check status instead of submitting again."}
        save(journal.copy(cartId=cart?.id))
        // Only remove explicit server lines absent from the reviewed basket. Never clear blindly.
        cartData?.let { value -> contract.cartItems(value)?.keys?.minus(items.keys)?.sorted()?.forEach { id ->
            save(journal.copy(phase="QUANTITY_PENDING"))
            envelope(performRequest(CheckoutOperation.SET_QUANTITY){repository.removeItem(checkNotNull(journal.cartId),id)},"Remove stale cart item")
        } }
        items.toSortedMap().forEach{(id,q)->
            save(journal.copy(phase="UPLOAD_PENDING"))
            val upload=performRequest(CheckoutOperation.UPLOAD_CART){repository.addItem(id,q)}
            val accepted=if(upload.code()==409){
                // Do not turn an arbitrary conflict into a different write. Require the
                // documented duplicate-product rejection before setting an exact quantity.
                val duplicate=runCatching{upload.errorBody()?.use{body->body.charStream().use{reader->
                    val buffer=CharArray(8192);val count=reader.read(buffer)
                    count>0 && com.google.gson.JsonParser.parseString(String(buffer,0,count)).asJsonObject
                        .get("message")?.asString=="Product already in cart"
                }}==true}.getOrDefault(false)
                if(!duplicate)throw Rejected("Upload cart item",409)
                val existing=journal.cartId ?: metadata(data(performRequest(CheckoutOperation.READ_CART){repository.readCart(current().auth!!.userId.toLong())},"Read existing cart")).id
                save(journal.copy(phase="QUANTITY_PENDING",cartId=existing))
                data(performRequest(CheckoutOperation.SET_QUANTITY){repository.setQuantity(existing,id,q)},"Set cart quantity")
            }else {
                val added=metadata(data(upload,"Upload cart item"))
                check(added.status=="ACTIVE" && (journal.cartId==null || added.id==journal.cartId))
                // POST may increment an existing line. The reviewed basket specifies an exact quantity.
                save(journal.copy(phase="QUANTITY_PENDING",cartId=added.id))
                data(performRequest(CheckoutOperation.SET_QUANTITY){repository.setQuantity(added.id,id,q)},"Set cart quantity")
            }
            val verified=metadata(accepted)
            check(verified.status=="ACTIVE" && (journal.cartId==null || verified.id==journal.cartId))
            save(journal.copy(phase="UPLOAD_ACKNOWLEDGED",cartId=verified.id))
        }
        save(journal.copy(phase="CHECKOUT_PENDING",request=request))
        envelope(performRequest(CheckoutOperation.START_CHECKOUT){repository.startCheckout(checkNotNull(journal.cartId))},"Start checkout")
        save(journal.copy(phase="CHECKOUT_ACKNOWLEDGED"))
        // Cart GET returns the ACTIVE basket, creating another one after checkout.
        // The quote endpoint validates the authenticated CHECKOUT_PROCESSING basket.
        refreshQuote(request)
    }
    private suspend fun refreshQuote(request:CheckoutQuoteRequest){
        // Bind preparation and quoting to the same acknowledged server cart.
        val boundRequest = if (repository.requiresCartIdentity) request.copy(cartId=checkNotNull(journal.cartId)) else request
        val responseQuote=data(performRequest(CheckoutOperation.REQUEST_QUOTE){repository.deliveryQuote(boundRequest)},"Delivery quote")
        if(repository.requiresCartIdentity && (responseQuote.cartId==null || responseQuote.items==null)) {
            throw QuoteContractMismatch("The backend returned a delivery quote without the cart ID and item lines needed to verify your selected products. No order was created. The backend must return cartId and items (productId, quantity, unitPrice and lineSubtotal); retry after it is updated.")
        }
        val quote=verifiedCheckoutQuote(responseQuote,boundRequest,now())
        if (journal.expectedSubtotal != null && quote.subtotal.compareTo(journal.expectedSubtotal) != 0) {
            throw SubtotalMismatch("The product prices changed while checkout was being prepared. Refresh cart prices and calculate the quote again before placing the order.")
        }
        if (repository.requiresCartIdentity) {
            try { verifyQuotedBasket(quote, checkNotNull(journal.cartId), journal.items) }
            catch (_: IllegalArgumentException) {
                throw QuoteContractMismatch("The backend delivery quote does not match your selected cart and product quantities. No order was created. Check the server cart before retrying.")
            }
        }
        save(journal.copy(phase="QUOTE_READY",quote=quote,request=boundRequest))
        mutable.update{it.copy(quote=quote,uncertain=false,notice="Review the server-confirmed total before creating your order.")}
    }
    fun create(items:Map<Long,Int>,quoteId:String,phone:String)=launch {
        check(journal.phase=="QUOTE_READY" && journal.items==items && journal.quote?.quoteId==quoteId)
        val quote=verifiedCheckoutQuote(journal.quote!!,journal.request!!,now())
        if (repository.requiresCartIdentity) verifyQuotedBasket(quote, checkNotNull(journal.cartId), journal.items)
        val number=contract.normalizePhone(phone)
        // Do not read purchase history as a prerequisite for sending the payment prompt.
        // The payment ID returned by this quote is the correlation key for callback recovery.
        // Match the Farmer quote-payment flow: persist the pending payment attempt before
        // requesting STK, then bind all recovery to the payment ID returned by this quote.
        save(journal.copy(phase="PAYMENT_PENDING",beforeOrderIds=emptySet(), phoneNumber=number))
        val response = data(performRequest(CheckoutOperation.CREATE_ORDER){repository.createOrder(quote.quoteId,number)},"Create order")
        val isAsync=contract.isAsyncCheckout(response)
        val paymentId=contract.paymentId(response)
        val existingId=contract.existingOrderId(response)
        if (isAsync) {
            // Async checkout: no order row exists yet. Store the paymentId and wait for
            // payment confirmation before showing an order screen.
            check(paymentId != null && paymentId > 0) { "Async checkout response is missing its payment ID. Check Orders before trying again." }
            // A prompt may already have been sent. Persist the ID before checking its amount/status
            // so recovery stays bound to this exact attempt even when the payload is inconsistent.
            save(journal.copy(phase="PAYMENT_PENDING",paymentId=paymentId))
            check(contract.validAsyncCheckout(response, quote)) {
                "The backend payment ID, pending status or amount did not match the reviewed quote. Do not retry this checkout; refresh its status."
            }
            check(existingId == null) { "Async checkout response must not include an orderId." }
            mutable.update{it.copy(order=null,paymentId=paymentId,phone=number,quote=quote,uncertain=false,justCreated=true,
                notice="Payment prompt sent. Check your phone for the M-Pesa STK push. The order will appear after payment is confirmed.")}
            return@launch
        }
        if (existingId != null) {
            check(contract.isPaidReplay(response, quote)) { "The backend returned an existing order without confirming that this quote was already paid." }
            val row=contract.verifyOrder(data(performRequest(CheckoutOperation.READ_ORDERS){repository.readOrder(existingId)},"Read existing paid order"),current().auth!!.userId.toLong(),journal.items,quote)
            check(contract.orderId(row)==existingId && contract.isPaid(row)) { "The backend's existing order is not verified as paid." }
            save(journal.copy(phase="ORDER_VERIFIED",orderId=existingId,paymentId=null))
            completeCart(row)
            mutable.update{it.copy(order=row,phone=number,quote=quote,uncertain=false,justCreated=false,notice="Payment was already confirmed. Your existing order is in Orders.")}
            return@launch
        }
        // Sync checkout: orderId is returned immediately (legacy path).
        val id = existingId ?: contract.createdOrderId(response)
        save(journal.copy(phase="ORDER_RETURNED",orderId=id)) // durable before payment screen or any STK call
        val row=contract.verifyOrder(data(performRequest(CheckoutOperation.READ_ORDERS){repository.readOrder(id)},"Read created order"),current().auth!!.userId.toLong(),journal.items,quote)
        check(contract.orderId(row)==id)
        check(contract.isPayable(row)){"The returned order is not payable."}
        save(journal.copy(phase="ORDER_VERIFIED"))
        completeCart(row)
        mutable.update{it.copy(order=row,phone=number,quote=quote,uncertain=false,justCreated=true,notice="Order verified. Review the amount and phone number before confirming payment.")}
    }
    /** Discard a stuck or mismatched checkout journal so the user can start fresh. Safe only when no order has been created. */
    fun resetJournal() {
        if (mutable.value.busy) return
        val interruptedWithoutPaymentId = journal.phase in setOf("ORDER_PENDING", "PAYMENT_PENDING", "PAYMENT_FAILED", "PAYMENT_CANCELLED") && journal.paymentId == null
        // Never discard an attempt whose payment ID or order may already exist on the server.
        if (journal.paymentId != null || journal.orderId != null || journal.phase in setOf("ORDER_RETURNED", "ORDER_VERIFIED") ||
            journal.phase == "ORDER_PENDING" && !interruptedWithoutPaymentId ||
            journal.phase in setOf("PAYMENT_PENDING", "PAYMENT_FAILED", "PAYMENT_CANCELLED") && !interruptedWithoutPaymentId) {
            mutable.update { it.copy(notice = "Cannot reset: a payment prompt may have been sent or an order created. Check Orders or contact support.") }
            return
        }
        save(CheckoutJournal())
        mutable.value = CheckoutState<OrderData>(notice = if (interruptedWithoutPaymentId)
            "Interrupted checkout cleared on this device. If you received an M-Pesa prompt or were charged, do not pay again; contact support. You can now calculate a new delivery quote."
            else "Checkout reset. You can now start a fresh quote.")
    }
    /** One-shot flag consumed by the UI to navigate to a freshly created order. Recovered orders never trigger it. */
    fun consumeJustCreated() { mutable.update { it.copy(justCreated = false) } }

    /** Checks for the paid order created by the async payment callback. */
    suspend fun reconcilePaidAsyncOrder(): Boolean {
        if (journal.phase!="PAYMENT_PENDING" || journal.paymentId==null) return false
        val payment=data(performRequest(CheckoutOperation.READ_PAYMENTS){repository.readPayment(journal.paymentId!!)},"Read checkout payment")
        if(payment.id!=journal.paymentId || payment.amount==null || payment.amount.compareTo(checkNotNull(journal.quote).total)!=0 ||
            payment.status?.lowercase() !in setOf("paid","held","settled")) return false
        val orderId=payment.orderId?.takeIf{it>0} ?: return false
        val newOrder=data(performRequest(CheckoutOperation.READ_ORDERS){repository.readOrder(orderId)},"Read paid checkout order")
        val verified=contract.verifyOrder(newOrder,current().auth!!.userId.toLong(),journal.items,checkNotNull(journal.quote))
        check(contract.orderId(verified)==orderId && contract.isPaid(verified) && payment.amount<=checkNotNull(journal.quote).total)
        save(journal.copy(phase="ORDER_VERIFIED",orderId=orderId,paymentId=null))
        mutable.update{it.copy(order=newOrder,paymentId=null,uncertain=false,needsRecovery=false,justCreated=true,
            notice="Payment confirmed. Your order has been created.")}
        return true
    }
    private suspend fun reconcilePayment() {
        if (journal.phase != "PAYMENT_PENDING" || journal.paymentId == null) {
            mutable.update { it.copy(notice = "The checkout request returned no payment ID. No payment prompt was retried. Check My purchases for an order before continuing.") }
            return
        }
        val payment = data(performRequest(CheckoutOperation.READ_PAYMENTS) { repository.readPayment(journal.paymentId!!) }, "Read checkout payment")
        check(payment.id == journal.paymentId && payment.amount?.compareTo(checkNotNull(journal.quote).total) == 0) {
            "The backend payment status did not match this checkout quote. Keep this payment attempt and contact support; do not send another prompt."
        }
        mutable.update { it.copy(payment = payment) }
        val outcome = payment.status?.lowercase()
        when (outcome) {
            "failed" -> {
                save(journal.copy(phase = "PAYMENT_FAILED", paymentId = payment.id))
                mutable.update { it.copy(notice = "Payment failed. You can retry checkout or refresh the quote.") }
            }
            "cancelled" -> {
                save(journal.copy(phase = "PAYMENT_CANCELLED", paymentId = payment.id))
                mutable.update { it.copy(notice = "Payment was cancelled. You can retry checkout or refresh the quote.") }
            }
            "paid", "held", "settled" -> {
                val orderId = payment.orderId?.takeIf { it > 0 }
                if (orderId == null) {
                    mutable.update { it.copy(notice = "Payment confirmed. The backend is still linking your order to this payment.") }
                    return
                }
                val order = data(performRequest(CheckoutOperation.READ_ORDERS) { repository.readOrder(orderId) }, "Read paid checkout order")
                val verified = contract.verifyOrder(order, current().auth!!.userId.toLong(), journal.items, checkNotNull(journal.quote))
                check(contract.orderId(verified) == orderId && contract.isPaid(verified) && payment.amount <= checkNotNull(journal.quote).total) {
                    "The backend order status did not match the confirmed payment."
                }
                save(journal.copy(phase = "ORDER_VERIFIED", orderId = orderId, paymentId = payment.id))
                completeCart(verified)
                mutable.update { it.copy(order = order, paymentId = payment.id, uncertain = false, needsRecovery = false, justCreated = true,
                    notice = "Payment confirmed. Your order has been created.") }
            }
            else -> {
                mutable.update { it.copy(notice = "Payment is pending. Check your phone for the M-Pesa prompt. The order will appear after payment is confirmed.") }
            }
        }
    }
    fun confirmPaymentComplete()=launch {
        if (journal.phase=="ORDER_VERIFIED" && journal.orderId!=null) return@launch
        if (journal.phase in setOf("PAYMENT_PENDING", "PAYMENT_FAILED", "PAYMENT_CANCELLED") && journal.paymentId!=null) {
            reconcilePayment()
        } else if (!reconcilePaidAsyncOrder()) {
            // Backend confirmed payment but the order row has not appeared yet.
            // Keep the journal in PAYMENT_PENDING so the user can retry from Orders.
            mutable.update{it.copy(notice="Payment confirmed. Your order is being created; refresh Orders shortly.")}
        }
    }

    /** Start a separate checkout while leaving the earlier owned order in Orders. No server mutation. */
    fun startNewBasket()=launch {
        check(journal.phase=="ORDER_VERIFIED" && journal.orderId!=null)
        save(CheckoutJournal())
        mutable.value=CheckoutState<OrderData>(busy=true,notice="Ready for a new checkout. Review your cart before uploading it.")
    }
    /** Read-only reconciliation. Never uses similarity alone to adopt an order after an unknown create result. */
    fun recover()=launch {
        if(journal.orderId!=null){
            val row=data(performRequest(CheckoutOperation.READ_ORDERS){repository.readOrder(journal.orderId!!)},"Recover order")
            contract.verifyOrder(row,current().auth!!.userId.toLong(),journal.items,checkNotNull(journal.quote))
            check(contract.orderId(row)==journal.orderId)
            if(contract.isFinished(row) || contract.isAwaitingPayment(row)){
                // Owned order is settled or has an outstanding payment attempt awaiting admin
                // confirmation. It remains visible in Orders; clear the checkout journal so a
                // new basket can start instead of re-hitting the "earlier checkout is unresolved"
                // guard. A pending payment is the buyer's responsibility, not a cancellation.
                save(CheckoutJournal())
                mutable.update{it.copy(order=null,uncertain=false,needsRecovery=false,justCreated=false,notice="Your order and payment are in progress. It stays visible in Orders while the admin confirms payment.")}
                return@launch
            }
            save(journal.copy(phase="ORDER_VERIFIED"))
            mutable.update{it.copy(order=row,uncertain=false,needsRecovery=false,justCreated=false,notice="Existing order recovered. No new order or payment was submitted.")}
        }else if(journal.phase=="PAYMENT_PENDING" && journal.paymentId!=null && journal.quote!=null && journal.request!=null){
            // Async checkout: payment is in flight but no order row exists yet.
            // Reconcile the payment status instead of just keeping the pending state.
            reconcilePayment()
        }else if(journal.phase in setOf("PAYMENT_FAILED", "PAYMENT_CANCELLED") && journal.paymentId!=null && journal.quote!=null && journal.request!=null){
            // Payment failed or was cancelled, allow retry from quote
            reconcilePayment()
        }else if(journal.phase=="CHECKOUT_ACKNOWLEDGED" && journal.request!=null && journal.items.isNotEmpty() && journal.expectedSubtotal!=null){
            // The acknowledged transition is durable. ACTIVE cart GET is not its status lookup.
            refreshQuote(journal.request!!)
        }else if(journal.phase in setOf("ORDER_PENDING","PAYMENT_PENDING")){
            // Older saved attempts used ORDER_PENDING. Do not search history or issue another
            // prompt when the original request has no saved payment ID.
            mutable.update{it.copy(uncertain=true,notice="No payment ID was received. The first request may have reached M-Pesa. Do not send another prompt for this quote; check payment status or purchases before continuing.")}
        }else {
            val cart=data(performRequest(CheckoutOperation.READ_CART){repository.readCart(current().auth!!.userId.toLong())},"Reconcile cart").let(::metadata)
            if(journal.phase in setOf("CHECKOUT_PENDING","CHECKOUT_ACKNOWLEDGED") && journal.cartId!=null &&
                cart.id==journal.cartId && cart.status=="CHECKOUT_PROCESSING" && journal.request!=null &&
                journal.items.isNotEmpty() && journal.expectedSubtotal!=null) {
                refreshQuote(journal.request!!);return@launch
            }
            mutable.update{it.copy(uncertain=journal.phase !in setOf("NONE","QUOTE_READY"),notice="Cart status refreshed. An uncertain upload cannot be retried without authoritative item reconciliation.")}
        }
    }
}
