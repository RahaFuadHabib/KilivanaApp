package com.example.farmapp.finance

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.example.farmapp.ui.theme.FarmAppTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.math.BigDecimal

class WalletStripPresentationTest {
    @get:Rule val compose=createComposeRule()
    private fun data(available:String="12450",pending:String="3200")=SellerWalletSnapshot(
        SellerWalletBalances(BigDecimal(pending),BigDecimal(available),BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO),emptyList(),null,null)
    private fun show(state:WalletCardState=WalletCardState(data=data()),scale:Float=1f,open:()->Unit={},retry:()->Unit={}) {
        compose.setContent {
            val density=LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density,scale)) {
                FarmAppTheme { Box(Modifier.width(360.dp).padding(16.dp)) { WalletStrip(state,open,retry) } }
            }
        }
        // Wait for this test's Compose root, not an arbitrary delay between ActivityScenario instances.
        compose.waitUntil(timeoutMillis=5_000) {
            runCatching { compose.onAllNodesWithTag("farmer-home-wallet-strip").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
    }
    private fun captureStrip(name:String) {
        val image=compose.onNodeWithTag("farmer-home-wallet-strip").captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,name).outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
        }
    }
    @Test fun populatedStripIsCompactAndHasNoHomeVisibilityToggle() {
        show()
        compose.onNodeWithTag("farmer-home-wallet-strip").assertHeightIsEqualTo(72.dp)
        compose.onNodeWithTag("wallet-strip-balance",useUnmergedTree=true).assertTextEquals("KES 12,450.00")
        compose.onNodeWithContentDescription("Hide balance").assertDoesNotExist()
        captureStrip("wallet-strip-populated.png")
    }
    @Test fun entireStripOpensTheSameWalletEntry() {
        var opened=0;show(open={opened++})
        compose.onNodeWithTag("farmer-home-wallet-strip").performClick()
        compose.runOnIdle { assertEquals(1,opened) }
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
    }
    @Test fun emptyStripKeepsItsHeightAndHasNoHelperParagraph() {
        show(WalletCardState(data=data("0","0")))
        compose.onNodeWithTag("farmer-home-wallet-strip").assertHeightIsEqualTo(72.dp)
        compose.onNodeWithTag("wallet-strip-balance",useUnmergedTree=true).assertTextEquals("KES 0.00")
        captureStrip("wallet-strip-empty.png")
    }
    @Test fun loadingDoesNotChangeStripHeightOrFabricateBalance() {
        show(WalletCardState(loading=true))
        compose.onNodeWithTag("farmer-home-wallet-strip").assertHeightIsEqualTo(72.dp)
        compose.onNodeWithText("KES 0.00").assertDoesNotExist()
    }
    @Test fun errorHasRetryWithoutOpeningWalletAndKeepsHeight() {
        var opened=0;var retries=0;show(WalletCardState(error="Synthetic"),open={opened++},retry={retries++})
        compose.onNodeWithTag("farmer-home-wallet-strip").assertHeightIsEqualTo(72.dp)
        compose.onNodeWithText("Retry").performClick()
        compose.runOnIdle { assertEquals(1,retries);assertEquals(0,opened) }
    }
    @Test fun largeFontsFitNarrowWidthWithoutHorizontalOverflow() {
        show(scale=2f)
        val strip=compose.onNodeWithTag("farmer-home-wallet-strip").fetchSemanticsNode().boundsInRoot
        val balance=compose.onNodeWithTag("wallet-strip-balance",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
        assertTrue(balance.left>=strip.left);assertTrue(balance.right<=strip.right)
        assertTrue(balance.top>=strip.top);assertTrue(balance.bottom<=strip.bottom)
        compose.onNodeWithTag("farmer-home-wallet-strip").assertHeightIsEqualTo(120.dp)
        captureStrip("wallet-strip-large-font.png")
    }
    @Test fun persistedHiddenPreferenceIsRespectedWithoutHomeToggle() {
        show(WalletCardState(data=data(),hidden=true))
        compose.onNodeWithTag("wallet-strip-balance",useUnmergedTree=true).assertTextEquals("KES ••••••")
        compose.onNodeWithContentDescription("Wallet balance hidden. Opens wallet.").assertExists()
    }
    @Test fun profileAndHomeReadTheSameUpdatedBalanceAndRowOpensWallet() {
        var opens=0
        lateinit var update:(WalletCardState)->Unit
        compose.setContent {
            var shared by remember { mutableStateOf(WalletCardState(data=data())) }
            update={shared=it}
            FarmAppTheme {
                Column(Modifier.width(360.dp).fillMaxHeight()) {
                    WalletStrip(shared,{opens++},{})
                    Box(Modifier.weight(1f)) {
                        val auth=com.example.farmapp.data.model.AuthResponse("profile-test","farmer@example.test","Synthetic Farmer","FARMER","","","")
                        com.example.farmapp.ui.screens.FarmerProfileContent(auth,com.example.farmapp.viewmodel.FarmerProfileState(),{}, {},null,
                            Modifier.fillMaxSize(),false,{}, {},false,onOpenWallet={opens++},walletState=shared)
                    }
                }
            }
        }
        compose.onNodeWithTag("farmer-wallet-entry").performScrollTo()
        compose.onNodeWithTag("profile-wallet-balance",useUnmergedTree=true).assertTextEquals("KES 12,450")
        compose.onAllNodesWithText("KES 3,200 pending",useUnmergedTree=true).assertCountEquals(2)
        compose.runOnIdle { update(WalletCardState(data=data("0.07","0"))) }
        compose.onNodeWithTag("profile-wallet-balance",useUnmergedTree=true).assertTextEquals("KES 0.07")
        compose.onNodeWithTag("wallet-strip-balance",useUnmergedTree=true).assertTextEquals("KES 0.07")
        compose.onAllNodesWithText("KES 3,200 pending",useUnmergedTree=true).assertCountEquals(0)
        compose.onNodeWithText("Earnings, payouts and history",useUnmergedTree=true).assertExists()
        compose.onNodeWithTag("farmer-wallet-entry").performClick()
        compose.runOnIdle { assertEquals(1,opens) }
    }

    @Test fun fullWalletReusesSharedStateAndOwnsVisibilityToggle() {
        compose.setContent {
            var shared by remember { mutableStateOf(WalletCardState(data=data())) }
            FarmAppTheme {
                Box(Modifier.width(360.dp).fillMaxHeight().verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    SellerWalletContent(WalletSellerRole.FARMER,sharedState=shared,onRefreshWallet={},
                        onToggleBalance={shared=shared.copy(hidden=!shared.hidden)},onWalletAction={},onBack={})
                }
            }
        }
        compose.onNodeWithContentDescription("Hide balance").performScrollTo().performClick()
        compose.onNodeWithText("KES 12,450.00").assertDoesNotExist()
        compose.onNodeWithContentDescription("Show balance").assertExists()
        listOf("Withdraw from wallet","View wallet history").forEach {
            compose.onNodeWithContentDescription(it).performScrollTo().assertExists()
        }
    }

}
