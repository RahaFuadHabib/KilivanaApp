package com.example.farmapp.farmerpurchases

import android.content.Context
import com.example.farmapp.BuildConfig
import com.example.farmapp.buyer.buyerScope
import com.example.farmapp.network.canonical.CanonicalJson

/** New Farmer-only namespace. No Buyer or earlier unresolved checkout journal is overwritten. */
internal class FarmerTransactionPreferences(context: Context, user: String) : FarmerTransactionStore {
    private val prefs = context.applicationContext.getSharedPreferences(
        "farmer-transactions-v1-" + buyerScope(BuildConfig.API_BASE_URL, user), Context.MODE_PRIVATE)
    private var version = -1L
    override fun read(): FarmerTransactionRecord? = synchronized(lock) {
        version = prefs.getLong("version", 0)
        prefs.getString("record", null)?.let { json ->
            CanonicalJson.gson.fromJson(json, FarmerTransactionRecord::class.java).also { record ->
                check(record.key.isNotBlank() && record.items.isNotEmpty() && record.items.all { it.key > 0 && it.value > 0 })
                // These are durable write-ahead states too. In particular, START_PENDING is
                // saved before POST /checkout and PAYMENT_CANCELLED after reconciliation.
                // Rejecting either here makes the entire journal unreadable after a process death.
                check(record.phase in setOf("START_PENDING", "PREPARING", "QUOTE_READY", "ORDER_PENDING",
                    "ORDER_CREATED", "PAYMENT_PENDING", "PAYMENT_FAILED", "PAYMENT_CANCELLED", "CONFIRMED"))
                check(record.orderId == null || record.orderId > 0)
            }
        }
    }
    override fun write(record: FarmerTransactionRecord) = synchronized(lock) {
        check(version >= 0 && version == prefs.getLong("version", 0)) { "Another checkout changed" }
        check(prefs.edit().putString("record", CanonicalJson.gson.toJson(record)).putLong("version", version + 1).commit())
        version++
        Unit
    }
    override fun archive(record: FarmerTransactionRecord) = synchronized(lock) {
        val archived = prefs.getString("archived-records", null)?.let { raw ->
            val array = com.google.gson.JsonParser.parseString(raw).asJsonArray
            array.map { CanonicalJson.gson.fromJson(it, FarmerTransactionRecord::class.java) }.toMutableList()
        } ?: mutableListOf()
        if (archived.none { it.key == record.key }) archived += record
        val retained = archived.takeLast(20)
        val json = CanonicalJson.gson.toJsonTree(retained).asJsonArray.toString()
        check(prefs.edit().putString("archived-records", json).commit())
        Unit
    }
    private companion object { val lock = Any() }
}
