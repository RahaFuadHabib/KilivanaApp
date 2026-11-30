package com.example.farmapp.buyer

/** Durable local checkout receipt. Never substitutes for server order verification. */
internal data class BuyerCartSnapshot(val items: Map<Long, Int>, val generations: Map<Long, String>)
internal data class BuyerCartCompletion(
    val generations: Map<Long, String> = emptyMap(),
    val snapshots: Map<String, BuyerCartSnapshot> = emptyMap(),
    val completed: Set<Long> = emptySet()
) {
    fun edited(before: Map<Long, Int>, after: Map<Long, Int>): BuyerCartCompletion = copy(
        generations = after.mapValues { (id, quantity) ->
            generations[id]?.takeIf { id in before && quantity >= before.getValue(id) }
                ?: java.util.UUID.randomUUID().toString()
        })
    fun capture(key: String, cart: Map<Long, Int>, items: Map<Long, Int>): BuyerCartCompletion {
        snapshots[key]?.let { check(it.items == items); return this }
        check(key.isNotBlank() && items.isNotEmpty() && cart == items) { "Your cart changed. Review checkout again." }
        val ready = edited(cart, cart)
        return ready.copy(snapshots = snapshots + (key to BuyerCartSnapshot(items.toMap(), ready.generations.toMap())))
    }
    fun complete(orderId: Long, key: String, cart: Map<Long, Int>, items: Map<Long, Int>): Pair<Map<Long, Int>, BuyerCartCompletion> {
        require(orderId > 0)
        if (orderId in completed) return cart to this
        val snapshot = checkNotNull(snapshots[key]) { "The saved checkout cart snapshot is unavailable. Your selection was retained." }
        check(snapshot.items == items)
        val remaining = cart.toMutableMap()
        items.forEach { (id, quantity) ->
            if (generations[id] == snapshot.generations[id] && (cart[id] ?: 0) >= quantity) {
                val left = cart.getValue(id) - quantity
                if (left == 0) remaining.remove(id) else remaining[id] = left
            }
        }
        return remaining to copy(generations = generations.filterKeys { it in remaining }, completed = completed + orderId)
    }
}
