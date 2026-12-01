package com.example.farmapp.finance

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.farmapp.ui.theme.ForestGreen

/** 72dp at normal font size. All states reserve the same font-aware height. */
@Composable
internal fun WalletStrip(state: WalletCardState,onOpenWallet: () -> Unit,onRetry: () -> Unit,
    modifier: Modifier=Modifier) {
    val height=(24f+48f*maxOf(1f,LocalDensity.current.fontScale)).dp
    val softGreen=Color(0xFFBFE0CB)
    Surface(onClick=onOpenWallet,modifier=modifier.fillMaxWidth().height(height).testTag("farmer-home-wallet-strip")
        .semantics { contentDescription=walletStripDescription(state) },shape=RoundedCornerShape(16.dp),color=ForestGreen,contentColor=Color.White) {
        Row(Modifier.padding(horizontal=14.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            Surface(shape=CircleShape,color=Color.White.copy(alpha=.14f),modifier=Modifier.size(38.dp)) {
                Box(contentAlignment=Alignment.Center) { Icon(Icons.Default.AccountBalanceWallet,null,Modifier.size(20.dp),tint=softGreen) }
            }
            when {
                state.loading || state.data==null && state.error==null -> {
                    val animation=rememberInfiniteTransition(label="wallet-strip-loading")
                    val alpha by animation.animateFloat(.2f,.5f,infiniteRepeatable(tween(900),RepeatMode.Reverse),label="wallet-strip-shimmer")
                    Column(Modifier.weight(1f).semantics { contentDescription="Loading wallet" },verticalArrangement=Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.fillMaxWidth(.5f).height(8.dp).background(Color.White.copy(alpha=alpha),CircleShape))
                        Box(Modifier.fillMaxWidth(.8f).height(18.dp).background(Color.White.copy(alpha=alpha),CircleShape))
                    }
                }
                state.error!=null -> {
                    Text("Couldn't load your wallet",fontSize=12.sp,lineHeight=14.sp,maxLines=2,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f))
                    TextButton(onClick=onRetry,modifier=Modifier.heightIn(min=44.dp),colors=ButtonDefaults.textButtonColors(contentColor=Color(0xFFFDE7B0))) { Text("Retry",maxLines=1) }
                }
                else -> {
                    val data=checkNotNull(state.data)
                    Column(Modifier.weight(1f)) {
                        Text("Wallet balance",fontSize=11.sp,lineHeight=12.sp,color=softGreen,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text(walletVisibleMoney(data.balances.available,state.hidden),fontSize=20.sp,lineHeight=22.sp,fontWeight=FontWeight.Medium,
                            maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.testTag("wallet-strip-balance"))
                        if(data.balances.pending.signum()>0) Text(
                            "${if(state.hidden) "KES ••••••" else walletCompactMoney(data.balances.pending)} pending",
                            fontSize=11.sp,lineHeight=12.sp,color=Color(0xFFFDE7B0),maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
