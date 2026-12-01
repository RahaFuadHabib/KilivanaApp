package com.example.farmapp.finance

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.farmapp.ui.theme.ForestGreen
import com.example.farmapp.ui.theme.KilivanaSpacing

private val WalletSoftGreen=Color(0xFFBFE0CB)
private val WalletSoftAmber=Color(0xFFFDE7B0)
private val WalletCredit=Color(0xFF9BE3B5)
private val WalletDebit=Color(0xFFFFB4AB)

@Composable
internal fun WalletCard(state: WalletCardState, onToggleBalance: () -> Unit, onRetry: () -> Unit,
    onAction: (FarmerWalletAction) -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxWidth().testTag("farmer-wallet-overview"),shape=RoundedCornerShape(16.dp),color=ForestGreen,contentColor=Color.White) {
        Column(Modifier.padding(KilivanaSpacing.content),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Default.AccountBalanceWallet,null,Modifier.size(20.dp),tint=WalletSoftGreen)
                Spacer(Modifier.width(8.dp))
                Text("Kilivana wallet",fontSize=12.sp,color=WalletSoftGreen,modifier=Modifier.weight(1f))
                IconButton(onClick=onToggleBalance,modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp)) {
                    Icon(if(state.hidden) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        if(state.hidden) "Show balance" else "Hide balance",tint=WalletSoftGreen)
                }
            }
            when {
                state.loading || state.data==null && state.error==null -> WalletSkeleton()
                state.error!=null -> {
                    Text("Couldn't load your wallet")
                    TextButton(onClick=onRetry,modifier=Modifier.heightIn(min=48.dp),colors=ButtonDefaults.textButtonColors(contentColor=WalletSoftAmber)) { Text("Retry") }
                }
                else -> {
                    val data=checkNotNull(state.data)
                    Text("Available balance",fontSize=12.sp,color=WalletSoftGreen)
                    Text(walletVisibleMoney(data.balances.available,state.hidden),fontSize=28.sp,fontWeight=FontWeight.Medium,
                        modifier=Modifier.fillMaxWidth().testTag("wallet-available-balance"))
                    if(data.balances.pending.signum()>0) Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.Schedule,null,Modifier.size(16.dp),tint=WalletSoftAmber)
                        Text("${walletVisibleMoney(data.balances.pending,state.hidden)} pending from orders",fontSize=12.sp,color=WalletSoftAmber,modifier=Modifier.weight(1f))
                    }
                    WalletActions(onAction)
                    if(walletIsEmpty(data)) Text("Earnings from your orders will appear here.",fontSize=12.sp,color=WalletSoftGreen)
                    if(data.transactions==null) Text("Recent activity couldn't be loaded. Refresh to retry.",fontSize=12.sp,color=WalletSoftAmber)
                    data.transactions?.firstOrNull()?.let { latest ->
                        HorizontalDivider(color=Color.White.copy(alpha=.2f))
                        WalletLatestTransaction(latest,state.hidden) { onAction(FarmerWalletAction.HISTORY) }
                    }
                }
            }
            state.preferenceError?.let { Text(it,fontSize=12.sp,color=WalletSoftAmber) }
        }
    }
}

@Composable private fun WalletSkeleton() {
    val animation=rememberInfiniteTransition(label="wallet-loading")
    val alpha by animation.animateFloat(.2f,.5f,infiniteRepeatable(tween(900),RepeatMode.Reverse),label="wallet-shimmer")
    Column(Modifier.fillMaxWidth().semantics { contentDescription="Loading wallet" },verticalArrangement=Arrangement.spacedBy(12.dp)) {
        listOf(.4f,.8f,.6f).forEachIndexed { index,width ->
            Box(Modifier.fillMaxWidth(width).height(if(index==1) 32.dp else 12.dp).background(Color.White.copy(alpha=alpha),RoundedCornerShape(6.dp)))
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable private fun WalletActions(onAction: (FarmerWalletAction) -> Unit) {
    val scale=LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if(scale>1.3f || maxWidth<260.dp) Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            FarmerWalletAction.entries.forEach { WalletActionButton(it,Modifier.fillMaxWidth(),onAction) }
        } else Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            FarmerWalletAction.entries.forEach { WalletActionButton(it,Modifier.weight(1f),onAction) }
        }
    }
}
@Composable private fun WalletActionButton(action: FarmerWalletAction,modifier: Modifier,onAction: (FarmerWalletAction) -> Unit) {
    val title=when(action) { FarmerWalletAction.WITHDRAW->"Withdraw";FarmerWalletAction.HISTORY->"History" }
    val icon=when(action) { FarmerWalletAction.WITHDRAW->Icons.Default.NorthEast;FarmerWalletAction.HISTORY->Icons.Default.History }
    Button(onClick={onAction(action)},modifier=modifier.heightIn(min=48.dp).semantics { contentDescription=when(action) {
        FarmerWalletAction.WITHDRAW->"Withdraw from wallet";FarmerWalletAction.HISTORY->"View wallet history" } },
        shape=RoundedCornerShape(10.dp),contentPadding=PaddingValues(6.dp,8.dp),colors=ButtonDefaults.buttonColors(
            containerColor=Color.White.copy(alpha=.14f),
            contentColor=Color.White)) {
        Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Icon(icon,null,Modifier.size(18.dp));Text(title,fontSize=12.sp)
        }
    }
}
@Composable private fun WalletLatestTransaction(entry: SellerWalletTransaction,hidden: Boolean,onClick: () -> Unit) {
    val modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(onClickLabel="Open wallet history",onClick=onClick)
    val amount=if(hidden) "KES ••••••" else (if(entry.amount.signum()>=0) "+" else "−")+walletMoney(entry.amount.abs())
    val color=if(entry.amount.signum()>=0) WalletCredit else WalletDebit
    if(LocalDensity.current.fontScale>1.3f) Column(modifier,verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text(entry.detail,fontSize=12.sp);Text(amount,fontSize=12.sp,color=color)
    } else Row(modifier,verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(entry.detail,fontSize=12.sp,modifier=Modifier.weight(1f));Text(amount,fontSize=12.sp,color=color)
    }
}
