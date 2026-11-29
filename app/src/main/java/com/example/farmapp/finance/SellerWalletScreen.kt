package com.example.farmapp.finance

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.farmapp.network.TokenManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.text.DecimalFormat

internal data class SellerWalletUiState(
    val loading: Boolean = true,
    val data: SellerWalletSnapshot? = null,
    val error: String? = null
)

@Composable
internal fun SellerWalletContent(role: WalletSellerRole, modifier: Modifier = Modifier, onBack: () -> Unit) {
    val session by TokenManager.session.collectAsStateWithLifecycle()
    val repository = remember(role, session.generation) {
        SellerWalletRepository(
            com.example.farmapp.data.remote.ApiClient.sellerWalletApi,
            TokenManager,
            session,
            role
        )
    }
    var state by remember(role, session.generation) { mutableStateOf(SellerWalletUiState()) }
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        if (state.loading) return
        state = state.copy(loading = true, error = null)
        try { state = SellerWalletUiState(loading = false, data = repository.load()) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            state = state.copy(loading = false, error = e.message ?: "Wallet data could not be loaded.")
        }
    }
    LaunchedEffect(repository) {
        state = SellerWalletUiState(loading = true)
        try { state = SellerWalletUiState(loading = false, data = repository.load()) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { state = SellerWalletUiState(loading = false, error = e.message ?: "Wallet data could not be loaded.") }
    }

    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to profile") }
                Column(Modifier.weight(1f)) {
                    Text("${role.wireRole.lowercase().replaceFirstChar { it.uppercase() }} wallet",
                        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text("Live wallet data", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { scope.launch { refresh() } }, enabled = !state.loading) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh wallet")
                }
            }
            if (state.loading && state.data == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Loading wallet…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            state.error?.let { message ->
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(message, color = MaterialTheme.colorScheme.onErrorContainer)
                        TextButton(onClick = { scope.launch { refresh() } }, enabled = !state.loading) { Text("Try again") }
                    }
                }
            }
            state.data?.let { wallet ->
                val balances = wallet.balances
                Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary) {
                    Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            Icon(Icons.Default.AccountBalanceWallet, null)
                            Text("AVAILABLE BALANCE", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }
                        Text(kes(balances.available), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                        Text("Ready for withdrawal", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimary.copy(alpha = .8f))
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    WalletMetric("Pending", kes(balances.pending), Icons.Default.Savings, Modifier.weight(1f))
                    WalletMetric("Processing", kes(balances.processing), Icons.Default.Refresh, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    WalletMetric("Total earned", kes(balances.totalEarned), Icons.Default.ArrowDownward, Modifier.weight(1f))
                    WalletMetric("Total paid", kes(balances.totalPaid), Icons.Default.ArrowUpward, Modifier.weight(1f))
                }

                Text("Earnings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                wallet.earnings?.let { WalletMetric("Reported earnings", kes(it), Icons.Default.ArrowDownward, Modifier.fillMaxWidth()) }
                wallet.sectionErrors["Earnings"]?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                Text("Payout accounts", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                wallet.sectionErrors["Payout accounts"]?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (wallet.payoutAccounts?.isEmpty() == true) {
                    Text("No payout accounts are linked.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                wallet.payoutAccounts.orEmpty().forEach { account ->
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Default.AccountBalanceWallet, null, tint = MaterialTheme.colorScheme.primary)
                            Column(Modifier.weight(1f)) {
                                Text(account.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(account.detail, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (account.isDefault) Text("Default", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Recent activity", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Icon(Icons.Default.History, null, tint = MaterialTheme.colorScheme.primary)
                }
                wallet.sectionErrors["Transactions"]?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (wallet.transactions?.isEmpty() == true) Text("No wallet activity yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                wallet.transactions.orEmpty().forEach { WalletEntryRow(it) }
                Text("Balances and transactions are loaded from your seller wallet.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
    }
}

@Composable
private fun WalletMetric(label: String, amount: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(amount, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun WalletEntryRow(entry: SellerWalletTransaction) {
    val positive = entry.amount.signum() >= 0
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = CircleShape, color = if (positive) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer) {
                Icon(if (positive) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward, null,
                    Modifier.padding(10.dp), tint = if (positive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(entry.type, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(entry.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(listOfNotNull(entry.status, entry.date).joinToString(" · "), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text((if (positive) "+" else "−") + kes(entry.amount.abs()), color = if (positive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        }
    }
}

private fun kes(value: BigDecimal): String = "KES ${DecimalFormat("#,##0.00").format(value)}"
