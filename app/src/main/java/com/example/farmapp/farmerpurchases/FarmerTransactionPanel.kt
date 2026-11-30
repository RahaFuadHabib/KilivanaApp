package com.example.farmapp.farmerpurchases

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.farmapp.buyers.ui.theme.AmberIcon
import com.example.farmapp.buyers.ui.theme.AmberSurface
import com.example.farmapp.buyers.ui.theme.CancelledSurface
import com.example.farmapp.buyers.ui.theme.CancelledText
import com.example.farmapp.buyers.ui.theme.DangerSurface
import com.example.farmapp.buyers.ui.theme.ErrorRed
import com.example.farmapp.buyers.ui.theme.MessaGreen
import com.example.farmapp.buyers.ui.theme.MessaTint
import com.example.farmapp.buyers.ui.theme.NeutralBackground
import com.example.farmapp.buyers.ui.theme.NeutralSurface
import com.example.farmapp.buyers.ui.theme.SuccessSurface
import com.example.farmapp.buyers.ui.theme.TextSecondary
import com.example.farmapp.checkout.DeliverySelection
import com.example.farmapp.checkout.CheckoutQuoteRequest
import com.example.farmapp.checkout.toQuoteRequest
import com.example.farmapp.orders.OrderPrimaryButton
import com.example.farmapp.orders.OrderSection
import com.example.farmapp.orders.OrderStatusBadge

private fun validFarmerDelivery(selection: DeliverySelection?): Boolean = when (selection) {
    is DeliverySelection.Door -> selection.addressId > 0
    is DeliverySelection.Station -> selection.pickupStationId > 0
    is DeliverySelection.TypedPickup, null -> false
}
private fun validFarmerDelivery(request: CheckoutQuoteRequest): Boolean = when (request.deliveryMethod) {
    "DOOR_DELIVERY" -> request.addressId != null && request.addressId > 0 &&
        request.pickupStationId == null && request.pickupLocation == null
    "PICKUP_STATION" -> request.pickupStationId != null && request.pickupStationId > 0 &&
        request.addressId == null && request.pickupLocation == null
    else -> false
}

@Composable internal fun FarmerTransactionPanel(controller: FarmerTransactionController,
    items: Map<Long, Int>, selection: DeliverySelection?, autoStart: Boolean = false,
    estimatedSubtotal: java.math.BigDecimal? = null) {
    val state by controller.state.collectAsStateWithLifecycle()
    var phone by remember(controller, state.record?.key) { mutableStateOf(state.record?.phoneNumber.orEmpty()) }
    var approval by remember { mutableStateOf<FarmerQuoteApproval?>(null) }
    var autoStartConsumed by remember { mutableStateOf(false) }
    var visitTransactionKey by remember { mutableStateOf<String?>(null) }
    // When arriving from the basket with items, auto-start a fresh quote if the previous transaction is done.
    // Key on record.phase so it fires when the phase transitions to CONFIRMED (e.g. after recover()).
    val recordPhase = state.record?.phase
    LaunchedEffect(autoStart, selection, items, recordPhase, state.busy, estimatedSubtotal) {
        if (autoStart && controller.enabled && !state.busy && validFarmerDelivery(selection) && items.isNotEmpty() && estimatedSubtotal != null) {
            val savedRecord = controller.state.value.record
            if (savedRecord != null && savedRecord.phase !in setOf("QUOTE_READY", "CONFIRMED", "PAYMENT_FAILED", "PAYMENT_CANCELLED")) {
                // Re-enter the existing operation; never replace an uncertain payment with a new visit.
                if (!autoStartConsumed) {
                    visitTransactionKey = savedRecord.key
                    autoStartConsumed = true
                    controller.recover()
                }
            } else {
                val basketChanged = savedRecord != null && savedRecord.items != items
                val deliveryChanged = recordPhase == "QUOTE_READY" && savedRecord?.delivery != selection?.toQuoteRequest()
                if (!autoStartConsumed || recordPhase == null || basketChanged || deliveryChanged) {
                    val key = java.util.UUID.randomUUID().toString()
                    visitTransactionKey = key
                    autoStartConsumed = true
                    selection?.let { controller.prepare(items, it, estimatedSubtotal, transactionKey = key) }
                }
            }
        }
    }
    val record = state.record?.takeIf {
        !autoStart || visitTransactionKey != null && it.key == visitTransactionKey
    }
    val matchesBasket = record == null || record.items == items && selection?.toQuoteRequest() == record.delivery
    val subtotalIssue = record?.let { farmerQuoteSubtotalIssue(it, items, estimatedSubtotal) }
    fun refreshQuote() { if (matchesBasket) controller.refreshQuote(estimatedSubtotal) }
    // When autoStart is active (arrived from basket), hide the previous CONFIRMED transaction
    // so the user sees the fresh-start UI instead of the old "Payment confirmed" banner.
    val showFresh = autoStart && record?.phase == "CONFIRMED"
    Column(Modifier.fillMaxWidth().background(NeutralBackground).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        state.notice?.takeIf { !autoStart || state.record?.key == visitTransactionKey }?.let {
            Surface(shape = RoundedCornerShape(12.dp), color = if (state.busy) AmberSurface else DangerSurface, modifier = Modifier.fillMaxWidth()) {
                Text(it, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = MessaGreen)
        if (!matchesBasket) Text("An earlier checkout is saved for different products or delivery details. Resolve that checkout before paying for this cart.", color = ErrorRed)
        if (record == null || showFresh) {
            // ── Get delivery quote ───────────────────────────────────────
            OrderSection("Get delivery quote") {
                Text("Choose a saved delivery address or an available pickup station before requesting a quote. You can review the total before paying.", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                OrderPrimaryButton("Get delivery quote", { selection?.let { controller.prepare(items, it, estimatedSubtotal) } },
                    controller.enabled && validFarmerDelivery(selection) && items.isNotEmpty() && estimatedSubtotal != null)
            }
        } else {
            // ── Quote summary card ───────────────────────────────────────
            record.quote?.let { quote ->
                OrderSection(if (matchesBasket && subtotalIssue == null) "Order summary" else "Earlier or mismatched checkout � payment blocked") {
                    subtotalIssue?.let { Text(it, color = ErrorRed) }
                    estimatedSubtotal?.let { Text("Current cart items: ${farmerQuoteMoney(it)}", style = MaterialTheme.typography.bodyMedium) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Items subtotal", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                        Text(farmerQuoteMoney(quote.subtotal), style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Delivery fee", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                        Text(farmerQuoteMoney(quote.deliveryFee), style = MaterialTheme.typography.bodyMedium)
                    }
                    HorizontalDivider(color = Color(0xFFDCE3E0))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Total", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(farmerQuoteMoney(quote.total), style = MaterialTheme.typography.titleMedium, color = com.example.farmapp.orders.OrderGreen, fontWeight = FontWeight.Bold)
                    }
                    if (record.estimatedSubtotal != null && record.estimatedSubtotal.compareTo(quote.subtotal) != 0)
                        Text("Items changed from your cart estimate of ${farmerQuoteMoney(record.estimatedSubtotal)} to ${farmerQuoteMoney(quote.subtotal)}. Review this change and the final total before approving payment.", color = ErrorRed)
                    if (quote.cartId == null || quote.items == null)
                        Text("This saved quote has no complete product verification. Payment approval requires a fresh verified quote.", color = ErrorRed)
                    if (record.phase == "QUOTE_READY" && record.estimatedSubtotal == null)
                        Text("Request a fresh quote to review this cart's estimate and final total before payment.", color = ErrorRed)
                }
            }

            // ── Phase-specific status card ───────────────────────────────
            val statusCard = when (record.phase) {
                "QUOTE_READY" -> FarmerStatusCard(AmberSurface, AmberIcon, Icons.Default.PhoneAndroid, "Ready to pay", "Review the quote above. The purchase order will be created only after M-Pesa confirms payment.")
                "ORDER_PENDING" -> FarmerStatusCard(AmberSurface, AmberIcon, Icons.Default.Refresh, "Checking checkout…", "The checkout result is unresolved. Refresh its status before another submission.", spinner = true)
                "PAYMENT_PENDING" -> if (record.paymentId == null)
                    FarmerStatusCard(AmberSurface, AmberIcon, Icons.Default.Refresh, "Checkout result unverified", "The request may have reached the server. Check its status before requesting another payment.", spinner = true)
                else FarmerStatusCard(AmberSurface, AmberIcon, Icons.Default.PhoneAndroid, "Awaiting M-Pesa confirmation", "Your acknowledged payment is pending. Check its status before another payment.", spinner = true)
                "PAYMENT_FAILED" -> FarmerStatusCard(DangerSurface, ErrorRed, Icons.Default.Cancel, "Payment was unsuccessful", "No purchase order was created. Request a fresh quote to try again.")
                "PAYMENT_CANCELLED" -> FarmerStatusCard(CancelledSurface, CancelledText, Icons.Default.Cancel, "Payment cancelled", "No purchase order was created. Request a fresh quote to try again.")
                "CONFIRMED" -> FarmerStatusCard(SuccessSurface, com.example.farmapp.buyers.ui.theme.Green600, Icons.Default.CheckCircle, "Payment confirmed", "Your purchase has been paid. Purchase order #${record.orderId}.")
                else -> null
            }
            statusCard?.let { card ->
                FarmerStatusCardView(card)
            }

            // ── Phase-specific controls ──────────────────────────────────
            when (record.phase) {
                "PAYMENT_PENDING" -> OrderPrimaryButton(if (record.paymentId != null) "Check payment status" else "Check existing purchases", controller::recover,
                    controller.enabled && !state.busy)
                "QUOTE_READY" -> {
                    OrderSection("M-Pesa payment") {
                        Text("Enter the Kenyan mobile number to use for payment.", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                        OutlinedTextField(phone, { phone = it }, label = { Text("M-Pesa phone number") },
                            placeholder = { Text("07XXXXXXXX or 2547XXXXXXXX") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            shape = RoundedCornerShape(10.dp), enabled = !state.busy, modifier = Modifier.fillMaxWidth(),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = MessaGreen))
                        if (phone.isNotBlank() && runCatching { com.example.farmapp.payments.mpesaPhone(phone) }.isFailure)
                            Text("Enter a valid Kenyan mobile number.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        OrderPrimaryButton("Pay with M-Pesa", { approval = runCatching { FarmerQuoteApproval.reviewed(record, items, checkNotNull(selection).toQuoteRequest()) }.getOrNull() },
                            controller.enabled && !state.busy && matchesBasket && subtotalIssue == null && record.estimatedSubtotal != null && record.quote?.cartId != null && record.quote.items != null && validFarmerDelivery(record.delivery) && runCatching { com.example.farmapp.payments.mpesaPhone(phone) }.isSuccess)
                        TextButton(onClick = ::refreshQuote, enabled = !state.busy && matchesBasket, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Request a new quote") }
                    }
                }
                "PAYMENT_FAILED", "PAYMENT_CANCELLED" -> OrderPrimaryButton("Request a new quote", ::refreshQuote, controller.enabled && !state.busy && matchesBasket)
                "CONFIRMED" -> {
                    // Receipt / amount details card
                    Surface(shape = RoundedCornerShape(14.dp), color = NeutralSurface, shadowElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            record.quote?.total?.let {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Amount", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                                    Text("KES ${it.stripTrailingZeros()}", style = MaterialTheme.typography.titleSmall)
                                }
                            }
                            state.payment?.mpesaReceiptNumber?.let {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Receipt", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MessaGreen, fontWeight = FontWeight.Medium)
                                }
                            }
                            record.paymentId?.let {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Payment ID", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                                    Text("#$it", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                            (state.payment?.paidAt ?: state.order?.paidAt)?.let {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Paid", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                                    Text(com.example.farmapp.buyer.buyerDate(it), style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    if (state.busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = MessaGreen)
                        Text("Preparing checkout…", style = MaterialTheme.typography.bodyMedium, color = TextSecondary, modifier = Modifier.align(Alignment.CenterHorizontally))
                    } else {
                        OrderPrimaryButton("Start another purchase", {
                            selection?.let { sel -> controller.prepare(items, sel) }
                        }, validFarmerDelivery(selection) && items.isNotEmpty())
                    }
                }
            }

            // ── Payment security info ────────────────────────────────────
            if (record.phase in setOf("QUOTE_READY", "PAYMENT_FAILED", "PAYMENT_CANCELLED")) {
                Surface(shape = RoundedCornerShape(14.dp), color = MessaTint, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.VerifiedUser, null, tint = MessaGreen)
                            Text("Payment security", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MessaGreen)
                        }
                        Text("\u2022 Secure payment via Safaricom M-Pesa\n\u2022 You will be prompted on your phone\n\u2022 Enter your PIN only in the M-Pesa prompt\n\u2022 Never share your M-Pesa PIN", style = MaterialTheme.typography.bodySmall, color = TextSecondary, lineHeight = 20.sp)
                    }
                }
            }

            // ── Refresh action ───────────────────────────────────────────
            TextButton(onClick = controller::recover, enabled = !state.busy && controller.enabled, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                Text(if (record.phase == "CONFIRMED") "Refresh order details" else "Refresh checkout status")
            }
        }
    }
    approval?.let { reviewed -> AlertDialog(onDismissRequest = { approval = null }, title = { Text("Approve ${farmerQuoteMoney(reviewed.quote.total)} payment") },
        text = { Text("Items subtotal ${farmerQuoteMoney(reviewed.quote.subtotal)}\nDelivery fee ${farmerQuoteMoney(reviewed.quote.deliveryFee)}\nFinal payable amount ${farmerQuoteMoney(reviewed.quote.total)}\nSend an M-Pesa prompt to the entered phone number?") },
        confirmButton = { TextButton(enabled = !state.busy && matchesBasket && subtotalIssue == null && reviewed.items == items && reviewed.quote == record?.quote && reviewed.checkoutKey == record?.key,
            onClick = { approval = null; controller.submitOrder(phone, reviewed) }) { Text("Approve and send prompt") } },
        dismissButton = { TextButton(onClick = { approval = null }) { Text("Cancel") } }) }
}

internal fun farmerQuoteMoney(amount: java.math.BigDecimal) = "KES " + amount.setScale(maxOf(2, amount.scale())).toPlainString()

private data class FarmerStatusCard(val bg: Color, val tint: Color, val icon: ImageVector, val title: String, val body: String, val spinner: Boolean = false)

@Composable private fun FarmerStatusCardView(card: FarmerStatusCard) {
    Surface(shape = RoundedCornerShape(16.dp), color = card.bg, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (card.spinner) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(36.dp), color = card.tint, strokeWidth = 3.dp)
                }
            } else {
                Box(Modifier.size(48.dp).background(card.tint.copy(alpha = 0.15f), RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    Icon(card.icon, null, Modifier.size(28.dp), tint = card.tint)
                }
            }
            Text(card.title, style = MaterialTheme.typography.titleLarge, color = card.tint)
            Text(card.body, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        }
    }
}
