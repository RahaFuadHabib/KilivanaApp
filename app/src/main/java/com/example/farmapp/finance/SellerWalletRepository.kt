package com.example.farmapp.finance

import com.example.farmapp.network.SessionSnapshot
import com.example.farmapp.network.SessionStore
import com.example.farmapp.network.canonical.CanonicalApiResponse
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Tag
import java.math.BigDecimal

internal enum class WalletSellerRole(val wireRole: String) {
    FARMER("FARMER"), SUPPLIER("SUPPLIER")
}

internal data class SellerWalletBalances(
    val pending: BigDecimal,
    val available: BigDecimal,
    val processing: BigDecimal,
    val totalPaid: BigDecimal,
    val totalEarned: BigDecimal
)

internal data class SellerWalletTransaction(
    val id: String,
    val type: String,
    val detail: String,
    val status: String,
    val amount: BigDecimal,
    val date: String?
)

internal data class SellerPayoutAccount(val label: String, val detail: String, val isDefault: Boolean)

internal data class SellerWalletSnapshot(
    val balances: SellerWalletBalances,
    val transactions: List<SellerWalletTransaction>?,
    val earnings: BigDecimal?,
    val payoutAccounts: List<SellerPayoutAccount>?,
    val sectionErrors: Map<String, String> = emptyMap()
)

internal interface SellerWalletApi {
    @GET("wallet/me")
    suspend fun wallet(@Tag session: SessionSnapshot): Response<CanonicalApiResponse<JsonElement>>

    @GET("wallet/me/summary")
    suspend fun summary(@Tag session: SessionSnapshot): Response<CanonicalApiResponse<JsonElement>>

    @GET("wallet/me/transactions")
    suspend fun transactions(
        @retrofit2.http.Query("page") page: Int = 0,
        @retrofit2.http.Query("size") size: Int = 25,
        @retrofit2.http.Query("sort") sort: String = "createdAt,desc",
        @Tag session: SessionSnapshot
    ): Response<CanonicalApiResponse<JsonElement>>

    @GET("wallet/me/earnings")
    suspend fun earnings(@Tag session: SessionSnapshot): Response<CanonicalApiResponse<JsonElement>>

    @GET("wallet/me/payout-accounts")
    suspend fun payoutAccounts(@Tag session: SessionSnapshot): Response<CanonicalApiResponse<JsonElement>>
}

/** Read-only finance adapter. It keeps role/session checks around every authenticated request. */
internal class SellerWalletRepository(
    private val api: SellerWalletApi,
    private val sessions: SessionStore,
    private val expected: SessionSnapshot,
    private val role: WalletSellerRole
) {
    private class WalletApiFailure(val status: Int, val endpoint: String, val apiCode: String?, message: String) :
        IllegalStateException(message)

    private fun current(): SessionSnapshot {
        val now = sessions.session.value
        check(now.generation == expected.generation && !now.loggingOut && !now.isDemo &&
            now.auth?.backendContract == "canonical" && now.auth.role == role.wireRole &&
            now.auth.userId == expected.auth?.userId) {
            "Sign in with the matching ${role.wireRole.lowercase()} account to view its wallet."
        }
        return now
    }

    private suspend fun <T> request(endpoint: String, action: suspend (SessionSnapshot) -> Response<CanonicalApiResponse<T>>): T {
        val response = action(current())
        if (!response.isSuccessful) {
            val code = runCatching {
                response.errorBody()?.use { body ->
                    val root = com.google.gson.JsonParser.parseString(body.string()).takeIf { it.isJsonObject }?.asJsonObject
                    val error = root?.getAsJsonObject("error")
                    (error?.get("code") ?: root?.get("code"))?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString?.takeIf { Regex("[A-Z][A-Z0-9_]{0,63}").matches(it) }
                }
            }.getOrNull()
            current()
            val status = response.code()
            val suffix = code?.let { " ($it)" }.orEmpty()
            val message = when (status) {
                401 -> "Your session expired. Sign in again to load wallet data."
                403 -> "This account is not allowed to view this wallet."
                404 -> "GET /api/v1/$endpoint returned 404$suffix. Confirm this wallet resource exists for the signed-in seller and the finance API is deployed."
                else -> "GET /api/v1/$endpoint failed (HTTP $status$suffix)."
            }
            throw WalletApiFailure(status, endpoint, code, message)
        }
        val value = response.body()?.requireData()
        current()
        return value ?: error("Wallet API returned an empty response.")
    }

    private suspend fun balances(): SellerWalletBalances {
        val walletJson = try { request("wallet/me") { api.wallet(it) } }
        catch (failure: WalletApiFailure) {
            if (failure.status != 404) throw failure
            request("wallet/me/summary") { api.summary(it) }
        }
        return parseBalances(walletJson)
    }

    /** Home needs only balances and recent activity, not earnings or payout-account details. */
    suspend fun loadSummary(): SellerWalletSnapshot {
        val balances = balances()
        val errors = linkedMapOf<String,String>()
        val transactions = try { parseTransactions(request("wallet/me/transactions") { api.transactions(session=it) }) }
        catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
        catch (_: Exception) { errors["Transactions"]="Recent activity could not be loaded.";null }
        current()
        return SellerWalletSnapshot(balances,transactions,null,null,errors)
    }

    suspend fun load(): SellerWalletSnapshot {
        val balances = balances()
        val sectionErrors = linkedMapOf<String, String>()
        suspend fun <T> optional(section: String, load: suspend () -> T): T? = try {
            load()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            sectionErrors[section] = "$section could not be loaded. Pull to refresh and try again."
            null
        }
        val transactions = optional("Transactions") { parseTransactions(request("wallet/me/transactions") { api.transactions(session = it) }) }
        val earnings = optional("Earnings") { parseEarnings(request("wallet/me/earnings") { api.earnings(it) }) }
        val payoutAccounts = optional("Payout accounts") { parsePayoutAccounts(request("wallet/me/payout-accounts") { api.payoutAccounts(it) }) }
        current()
        return SellerWalletSnapshot(balances, transactions, earnings, payoutAccounts, sectionErrors)
    }

    private fun parseBalances(data: JsonElement): SellerWalletBalances {
        val row = unwrapObject(data, "wallet", "sellerWallet")
        fun amount(vararg names: String): BigDecimal {
            val value = names.firstNotNullOfOrNull { row.get(it)?.takeUnless(JsonElement::isJsonNull) }
                ?: error("Wallet response is missing ${names.first()}.")
            val parsed = runCatching { value.asBigDecimal }.getOrElse { error("Wallet ${names.first()} is invalid.") }
            check(parsed.signum() >= 0) { "Wallet ${names.first()} is invalid." }
            return parsed
        }
        return SellerWalletBalances(
            pending = amount("pendingBalance", "pending_balance"),
            available = amount("availableBalance", "available_balance"),
            processing = amount("processingBalance", "processing_balance"),
            totalPaid = amount("totalPaid", "total_paid"),
            totalEarned = amount("totalEarned", "total_earned")
        )
    }

    private fun parseTransactions(data: JsonElement): List<SellerWalletTransaction> = findArray(data,
        "transactions", "content", "items").mapIndexed { index, element ->
        val row = element.asJsonObject
        val id = row.string("id", "transactionId", "transaction_id") ?: index.toString()
        val type = row.string("transactionType", "transaction_type", "type", "category")
            ?: "Wallet transaction"
        val rawAmount = row.decimal("amount", "netAmount", "net_amount")
            ?: error("A wallet transaction amount is missing.")
        val isDebit = !type.contains("reversal", true) && (type.contains("withdraw", true) || type.contains("payout", true) ||
            type.contains("debit", true) || type.contains("fee", true) || type.contains("deduction", true))
        val amount = if (rawAmount.signum() < 0) rawAmount else if (isDebit) rawAmount.negate() else rawAmount
        SellerWalletTransaction(
            id = id,
            type = type.humanize(),
            detail = row.string("description", "reference", "referenceId", "reference_id", "orderNumber", "order_number")
                ?: "Wallet activity",
            status = row.string("status")?.humanize() ?: "Recorded",
            amount = amount,
            date = row.string("createdAt", "created_at", "transactionDate", "transaction_date")
        )
    }

    private fun parseEarnings(data: JsonElement): BigDecimal {
        if (data.isJsonPrimitive && data.asJsonPrimitive.isNumber) return data.asBigDecimal.also { check(it.signum() >= 0) }
        val row = unwrapObject(data, "earnings", "summary")
        return row.decimal("totalEarned", "total_earned", "totalEarnings", "total_earnings", "earnings", "amount")
            ?.also { check(it.signum() >= 0) } ?: error("Earnings response did not include a total.")
    }

    private fun parsePayoutAccounts(data: JsonElement): List<SellerPayoutAccount> = findArray(data,
        "payoutAccounts", "payout_accounts", "accounts", "content").map { element ->
        val row = element.asJsonObject
        val provider = row.string("payoutMethod", "payout_method", "provider", "type", "channel", "method")?.humanize() ?: "Payout account"
        val name = row.string("accountName", "account_name", "holderName", "holder_name")
        val maskedMpesa = row.string("maskedMpesaPhone", "masked_mpesa_phone")
        val maskedBank = row.string("maskedBankAccount", "masked_bank_account")
        val number = row.string("mpesaPhone", "mpesa_phone", "bankAccountNumber", "bank_account_number",
            "accountNumber", "account_number", "phoneNumber", "phone_number", "number")
        val maskedNumber = maskedMpesa ?: maskedBank ?: number?.let(::maskAccount)
        SellerPayoutAccount(
            label = provider,
            detail = listOfNotNull(name, maskedNumber).joinToString(" · ").ifBlank { "Account details unavailable" },
            isDefault = row.boolean("isDefault", "is_default", "default") == true
        )
    }

    private fun unwrapObject(data: JsonElement, vararg nestedKeys: String): JsonObject {
        var obj = data.asJsonObject
        repeat(2) {
            val nested = nestedKeys.firstNotNullOfOrNull { key -> obj.get(key)?.takeIf { it.isJsonObject } }
            if (nested != null) obj = nested.asJsonObject
        }
        return obj
    }

    private fun findArray(data: JsonElement, vararg keys: String): JsonArray {
        if (data.isJsonArray) return data.asJsonArray
        var obj = data.asJsonObject
        repeat(2) {
            val array = keys.firstNotNullOfOrNull { key -> obj.get(key)?.takeIf { it.isJsonArray } }
            if (array != null) return array.asJsonArray
            val nested = obj.get("data")?.takeIf { it.isJsonObject }
            if (nested != null) obj = nested.asJsonObject
        }
        error("Wallet list response has an unexpected format.")
    }

    private fun JsonObject.string(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        get(key)?.takeUnless(JsonElement::isJsonNull)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf(String::isNotBlank)
    }

    private fun JsonObject.decimal(vararg keys: String): BigDecimal? = keys.firstNotNullOfOrNull { key ->
        get(key)?.takeUnless(JsonElement::isJsonNull)?.let { runCatching { it.asBigDecimal }.getOrNull() }
    }

    private fun JsonObject.boolean(vararg keys: String): Boolean? = keys.firstNotNullOfOrNull { key ->
        get(key)?.takeUnless(JsonElement::isJsonNull)?.let { runCatching { it.asBoolean }.getOrNull() }
    }

    private fun String.humanize() = replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }
    private fun maskAccount(value: String): String {
        val compact = value.filterNot(Char::isWhitespace)
        return if (compact.length <= 4) "•••• $compact" else "•••• ${compact.takeLast(4)}"
    }
}
