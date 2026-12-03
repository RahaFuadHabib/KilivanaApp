package com.example.farmapp.finance

import android.content.Context
import com.example.farmapp.buyer.buyerScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.math.BigDecimal
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

internal enum class FarmerWalletAction { WITHDRAW, HISTORY }
internal interface WalletVisibilityStore { fun read(): Boolean; fun write(hidden: Boolean) }
internal fun walletVisibilityNamespace(origin: String,userId: String) = "farmer-wallet-visibility-" + buyerScope(origin,userId)
internal class WalletVisibilityPreferences(context: Context, origin: String, userId: String) : WalletVisibilityStore {
    private val prefs = context.applicationContext.getSharedPreferences(walletVisibilityNamespace(origin,userId),Context.MODE_PRIVATE)
    override fun read() = prefs.getBoolean("balance-hidden",false)
    // KTX edit returns Unit; retain the commit result so disk failures are not reported as saved.
    @android.annotation.SuppressLint("UseKtx")
    override fun write(hidden: Boolean) { check(prefs.edit().putBoolean("balance-hidden",hidden).commit()) }
}
internal data class WalletCardState(val loading: Boolean = false, val data: SellerWalletSnapshot? = null,
    val error: String? = null, val hidden: Boolean = false, val preferenceError: String? = null)

/** Read-only source; only the visibility preference is persisted. */
internal class WalletCardController(private val load: suspend () -> SellerWalletSnapshot,
    private val visibility: WalletVisibilityStore, private val isCurrent: () -> Boolean) {
    private val mutable = MutableStateFlow(WalletCardState(hidden=runCatching { visibility.read() }.getOrDefault(true)))
    val state = mutable.asStateFlow()
    suspend fun refresh() {
        if (mutable.value.loading) return
        mutable.update { it.copy(loading=true,error=null) }
        try {
            check(isCurrent())
            val data=load()
            check(isCurrent())
            mutable.update { it.copy(data=data,error=null) }
        } catch (failure: CancellationException) { throw failure }
        catch (_: Exception) { mutable.update { it.copy(data=null,error="Couldn't load your wallet") } }
        finally { mutable.update { it.copy(loading=false) } }
    }
    fun toggleVisibility() {
        if (!isCurrent()) return
        val next=!mutable.value.hidden
        try { visibility.write(next);mutable.update { it.copy(hidden=next,preferenceError=null) } }
        catch (_: Exception) { mutable.update { it.copy(preferenceError="Couldn't save your balance visibility preference.") } }
    }
}
internal fun walletMoney(value: BigDecimal): String = "KES " + DecimalFormat("#,##0.00",DecimalFormatSymbols(Locale.US)).format(value)
internal fun walletIsEmpty(data: SellerWalletSnapshot): Boolean = data.balances.available.signum()==0 &&
    data.balances.pending.signum()==0 && data.balances.processing.signum()==0 && data.transactions?.isEmpty()==true
internal fun walletVisibleMoney(value: BigDecimal, hidden: Boolean) = if(hidden) "KES ••••••" else walletMoney(value)

internal fun walletCompactMoney(value: BigDecimal): String = if(value.stripTrailingZeros().scale()<=0)
    "KES " + DecimalFormat("#,##0",DecimalFormatSymbols(Locale.US)).format(value) else walletMoney(value)
internal fun walletStripDescription(state: WalletCardState): String = when {
    state.loading || state.data==null && state.error==null -> "Loading wallet. Opens wallet."
    state.error!=null -> "Couldn't load your wallet. Retry or open wallet."
    state.hidden -> "Wallet balance hidden. Opens wallet."
    else -> "Wallet balance ${walletMoney(checkNotNull(state.data).balances.available).removePrefix("KES ")} Kenyan shillings" +
        (if(state.data.balances.pending.signum()>0) ", ${walletCompactMoney(state.data.balances.pending).removePrefix("KES ")} pending" else "") + ". Opens wallet."
}
