package com.example.farmapp.finance

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.example.farmapp.ui.theme.FarmAppTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.math.BigDecimal

class WalletCardPresentationTest {
    @get:Rule val compose=createComposeRule()
    private fun data(available:String="12450",pending:String="3200",activity:Boolean=true)=SellerWalletSnapshot(
        SellerWalletBalances(BigDecimal(pending),BigDecimal(available),BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO),
        if(activity) listOf(SellerWalletTransaction("1","Sale credit","Maize order payout","Completed",BigDecimal("250"),null)) else emptyList(),null,null)
    private fun show(state:WalletCardState=WalletCardState(data=data()),scale:Float=1f,dark:Boolean=false,
        action:(FarmerWalletAction)->Unit={},retry:()->Unit={}) {
        compose.setContent {
            val density=LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                FarmAppTheme(darkTheme=dark) {
                    var value by remember { mutableStateOf(state) }
                    Box(Modifier.width(360.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        WalletCard(value,{value=value.copy(hidden=!value.hidden)},retry,action)
                    }
                }
            }
        }
        // Wait for this test's Compose root, not an arbitrary delay between ActivityScenario instances.
        compose.waitUntil(timeoutMillis=5_000) {
            runCatching { compose.onAllNodesWithTag("farmer-wallet-overview").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
    }
    private fun screenshot(name:String) {
        val image=compose.onNodeWithTag("farmer-wallet-overview").captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,name).outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
        }
    }
    @Test fun normalCardShowsActualAmountsAndEarningsActions() {
        val actions=mutableListOf<FarmerWalletAction>();show(action={actions+=it})
        compose.onNodeWithText("KES 12,450.00").assertIsDisplayed()
        compose.onNodeWithText("KES 3,200.00 pending from orders").assertIsDisplayed()
        screenshot("wallet-light.png")
        listOf("Withdraw from wallet","View wallet history").forEach {
            compose.onNodeWithContentDescription(it).performScrollTo().assertHeightIsAtLeast(44.dp).performClick()
        }
        compose.runOnIdle { assertEquals(FarmerWalletAction.entries.toList(),actions) }
    }
    @Test fun hiddenBalanceDoesNotExposePendingOrLatestTransactionAmounts() {
        show();compose.onNodeWithContentDescription("Hide balance").performClick()
        compose.onNodeWithText("KES 12,450.00").assertDoesNotExist()
        compose.onNodeWithText("KES 3,200.00 pending from orders").assertDoesNotExist()
        compose.onNodeWithText("+KES 250.00").assertDoesNotExist()
        compose.onNodeWithContentDescription("Show balance").performClick()
        compose.onNodeWithText("KES 12,450.00").assertIsDisplayed()
    }
    @Test fun confirmedEmptyWalletShowsEarningsActions() {
        show(WalletCardState(data=data("0","0",false)))
        compose.onNodeWithText("KES 0.00").assertIsDisplayed()
        compose.onNodeWithText("Earnings from your orders will appear here.").assertExists()
        compose.onNodeWithContentDescription("Withdraw from wallet").assertExists()
        compose.onNodeWithContentDescription("View wallet history").assertExists()
        compose.onNodeWithText("pending from orders",substring=true).assertDoesNotExist()
    }
    @Test fun errorHasRetryAndNeverInventsZero() {
        var retries=0;show(WalletCardState(error="Synthetic"),retry={retries++})
        compose.onNodeWithText("Couldn't load your wallet").assertIsDisplayed()
        compose.onNodeWithText("KES 0.00").assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick();compose.runOnIdle { assertEquals(1,retries) }
    }
    @Test fun loadingShowsSkeletonWithoutFakeBalanceOrFinancialActions() {
        show(WalletCardState(loading=true))
        compose.onNodeWithContentDescription("Loading wallet").assertExists()
        compose.onNodeWithText("KES 0.00").assertDoesNotExist()
    }
    @Test fun latestTransactionOpensHistory() {
        var action:FarmerWalletAction?=null;show(action={action=it})
        compose.onNodeWithText("Maize order payout").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(FarmerWalletAction.HISTORY,action) }
    }
    @Test fun darkCardFitsNarrowViewportAtLargeFontScale() {
        show(scale=2f,dark=true)
        val card=compose.onNodeWithTag("farmer-wallet-overview").fetchSemanticsNode().boundsInRoot
        listOf("Withdraw from wallet","View wallet history").forEach {
            val node=compose.onNodeWithContentDescription(it);node.performScrollTo().assertIsDisplayed()
            val bounds=node.fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.left>=card.left);assertTrue(bounds.right<=card.right)
            node.assertHeightIsAtLeast(44.dp)
        }
    }
    @Test fun darkCardUsesTheSameAccessibleWalletLayout() {
        show(dark=true)
        compose.onNodeWithText("Available balance").assertIsDisplayed()
        screenshot("wallet-dark.png")
        compose.onNodeWithContentDescription("Hide balance").assertExists()
    }
}
