package com.example.farmapp.buyer

import org.junit.Assert.*
import org.junit.Test
import com.google.gson.Gson

class BuyerCartCompletionTest {
    private val items = mapOf(7L to 2)
    private fun captured() = BuyerCartCompletion().capture("quote", items, items)
    @Test fun verifiedCompletionEmptiesCartAndBadge() {
        val (cart, ledger) = captured().complete(42, "quote", items, items)
        assertTrue(cart.isEmpty()); assertEquals(0, cart.values.sum()); assertTrue(42L in ledger.completed)
    }
    @Test fun pendingAndFailedFlowsLeaveCapturedCartUntouched() {
        val ledger = captured()
        assertEquals(items, ledger.snapshots.getValue("quote").items)
        assertTrue(ledger.completed.isEmpty())
    }
    @Test fun newProductsArePreserved() {
        val cart = items + (8L to 3)
        val ledger = captured().edited(items, cart)
        assertEquals(mapOf(8L to 3), ledger.complete(42, "quote", cart, items).first)
    }
    @Test fun additionalUnitsOfPurchasedProductArePreserved() {
        val cart = mapOf(7L to 5)
        assertEquals(mapOf(7L to 3), captured().edited(items, cart).complete(42, "quote", cart, items).first)
    }
    @Test fun decreasedThenIncreasedQuantityIsRetainedConservatively() {
        val decreased = mapOf(7L to 1)
        val ledger = captured().edited(items, decreased).edited(decreased, items)
        assertEquals(items, ledger.complete(42, "quote", items, items).first)
    }
    @Test fun removedAndReaddedSameProductIsNotDeleted() {
        val ledger = captured().edited(items, emptyMap()).edited(emptyMap(), items)
        assertEquals(items, ledger.complete(42, "quote", items, items).first)
    }
    @Test fun repeatedSuccessCannotDeleteNewItems() {
        val (empty, completed) = captured().complete(42, "quote", items, items)
        val readded = completed.edited(empty, items)
        assertEquals(items, readded.complete(42, "quote", items, items).first)
    }
    @Test fun restartRetainsReceiptAndSnapshot() {
        val gson = Gson()
        val loaded = gson.fromJson(gson.toJson(captured()), BuyerCartCompletion::class.java)
        val (cart, completed) = loaded.complete(42, "quote", items, items)
        val restarted = gson.fromJson(gson.toJson(completed), BuyerCartCompletion::class.java)
        assertTrue(restarted.complete(42, "quote", cart, items).first.isEmpty())
    }
    @Test(expected=IllegalStateException::class) fun missingLegacySnapshotDoesNotDeleteAnything() {
        BuyerCartCompletion().complete(42, "quote", items, items)
    }
    @Test(expected=IllegalStateException::class) fun differentBasketCannotReuseSnapshot() {
        captured().capture("quote", mapOf(7L to 3), mapOf(7L to 3))
    }
    @Test fun repeatedCaptureDoesNotRebindNewerCart() {
        val cart = mapOf(7L to 4)
        val ledger = captured().edited(items, cart).capture("quote", cart, items)
        assertEquals(mapOf(7L to 2), ledger.complete(42, "quote", cart, items).first)
    }
}
