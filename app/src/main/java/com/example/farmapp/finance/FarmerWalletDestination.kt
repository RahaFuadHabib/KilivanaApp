package com.example.farmapp.finance

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun FarmerWalletDestination(action: FarmerWalletAction,state: WalletCardState,modifier: Modifier=Modifier,
    onBack: () -> Unit,onRetry: () -> Unit) {
    val title=when(action) { FarmerWalletAction.WITHDRAW->"Withdraw";FarmerWalletAction.HISTORY->"Wallet history" }
    LazyColumn(modifier.fillMaxSize(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
        item { Row {
            IconButton(onClick=onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"Back to wallet") }
            Text(title,style=MaterialTheme.typography.headlineSmall,modifier=Modifier.weight(1f))
        } }
        when(action) {
            FarmerWalletAction.WITHDRAW -> item {
                // TODO: Integrate the existing withdrawal eligibility/account/approval flow after financial activation is approved.
                Text("Withdrawals are not available in this app yet. Your balance has not changed.")
            }
            FarmerWalletAction.HISTORY -> {
                if(state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if(state.error!=null || state.data?.transactions==null && !state.loading) item {
                    Text("Couldn't load wallet history")
                    TextButton(onClick=onRetry,enabled=!state.loading) { Text("Retry") }
                }
                if(state.data?.transactions?.isEmpty()==true && !state.loading && state.error==null) item { Text("No wallet activity yet.") }
                // TODO: Add older-page loading using the existing transactions endpoint. These are the latest 25 records.
                if(state.data?.transactions?.isNotEmpty()==true) item { Text("Recent transactions",style=MaterialTheme.typography.titleMedium) }
                items(state.data?.transactions.orEmpty(),key={it.id}) { entry ->
                    OutlinedCard(shape=RoundedCornerShape(16.dp),modifier=Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            Text(entry.detail,style=MaterialTheme.typography.titleSmall)
                            Text(if(state.hidden) "KES ••••••" else (if(entry.amount.signum()>=0) "+" else "−")+walletMoney(entry.amount.abs()))
                            Text(listOfNotNull(entry.status,entry.date).joinToString(" · "),style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}
