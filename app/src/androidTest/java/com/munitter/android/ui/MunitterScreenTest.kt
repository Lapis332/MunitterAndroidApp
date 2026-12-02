package com.munitter.android.ui

import android.graphics.Bitmap
import android.view.View
import android.webkit.WebView
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.munitter.android.web.WebFailureKind
import com.munitter.android.web.WebUiState
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MunitterScreenTest {
    @Test
    fun developmentEnvironmentBadgeIsVisibleWhenConfigured() {
        composeRule.setContent {
            MunitterTheme {
                MunitterScreen(
                    webView = null,
                    state = WebUiState(isLoading = true),
                    environmentBadge = "DEV",
                    onRetry = {},
                    onBack = {},
                )
            }
        }

        composeRule
            .onNodeWithTag(ENVIRONMENT_BADGE_TEST_TAG)
            .assertIsDisplayed()
            .assertTextEquals("DEV")
    }

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun edgeToEdgeWebViewResizesForKeyboardAndRecoversWhenItCloses() {
        lateinit var host: View
        lateinit var browser: WebView
        composeRule.setContent {
            host = LocalView.current
            val context = LocalContext.current
            browser = remember(context) { WebView(context) }
            MunitterTheme {
                MunitterScreen(
                    webView = browser,
                    state = WebUiState(hasVisibleContent = true),
                    webViewDrawsBehindSystemBars = true,
                    onRetry = {},
                    onBack = {},
                )
            }
        }
        val fullHeight = composeRule.runOnIdle { browser.height }
        val fullWidth = composeRule.runOnIdle { browser.width }
        val imeHeight = fullHeight / 3
        val statusHeight = 48
        val sideInset = 24
        fun setImeHeight(height: Int) = composeRule.runOnIdle {
            val insets = WindowInsetsCompat.Builder(requireNotNull(ViewCompat.getRootWindowInsets(host)))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, height))
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusHeight, 0, 0))
                .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(sideInset, 0, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 30))
                .setVisible(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars(), true)
                .setVisible(WindowInsetsCompat.Type.ime(), height > 0)
                .build()
            ViewCompat.dispatchApplyWindowInsets(host, insets)
        }
        setImeHeight(imeHeight)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(fullHeight - statusHeight - imeHeight, browser.height)
            assertEquals(fullWidth - sideInset, browser.width)
        }
        setImeHeight(0)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(fullHeight, browser.height)
            assertEquals(fullWidth, browser.width)
        }
    }

    @Test
    fun loadingStateShowsLoadingPanel() {
        composeRule.setContent {
            MunitterTheme {
                MunitterScreen(
                    webView = null,
                    state = WebUiState(
                        isLoading = true,
                        progress = 35,
                        hasVisibleContent = false,
                    ),
                    onRetry = {},
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag(LOADING_PANEL_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(ERROR_PANEL_TEST_TAG).assertDoesNotExist()
    }

    @Test
    fun coldLaunchShowsStartupOverlayAboveLoadingState() {
        composeRule.setContent {
            MunitterTheme {
                MunitterScreen(
                    webView = null,
                    state = WebUiState(isLoading = true),
                    startupOverlayVisible = true,
                    onRetry = {},
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag(STARTUP_OVERLAY_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(STARTUP_ICON_TEST_TAG)
            .assertWidthIsEqualTo(196.dp)
            .assertHeightIsEqualTo(196.dp)
    }

    @Test
    fun readyStateDoesNotKeepStartupOverlay() {
        composeRule.setContent {
            MunitterTheme {
                MunitterScreen(
                    webView = null,
                    state = WebUiState(hasVisibleContent = true),
                    startupOverlayVisible = false,
                    onRetry = {},
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag(STARTUP_OVERLAY_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(LOADING_PANEL_TEST_TAG).assertDoesNotExist()
    }

    @Test
    fun errorStateShowsErrorPanelAndRetryInvokesCallback() {
        val retryCount = AtomicInteger(0)
        composeRule.setContent {
            MunitterTheme {
                MunitterScreen(
                    webView = null,
                    state = WebUiState(
                        isLoading = false,
                        progress = 100,
                        hasVisibleContent = false,
                        failure = WebFailureKind.OFFLINE,
                    ),
                    onRetry = { retryCount.incrementAndGet() },
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag(ERROR_PANEL_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(LOADING_PANEL_TEST_TAG).assertDoesNotExist()
        composeRule.onNode(hasClickAction()).assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(1, retryCount.get())
        }
    }

    @Test
    fun visibleContentKeepsCapturedHeaderAboveNavigationCommitGap() {
        val snapshot = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        composeRule.setContent {
            MunitterTheme {
                MunitterScreen(
                    webView = null,
                    state = WebUiState(hasVisibleContent = true),
                    navigationHeaderSnapshot = snapshot,
                    onRetry = {},
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag(NAVIGATION_HEADER_SNAPSHOT_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(LOADING_PANEL_TEST_TAG).assertDoesNotExist()
    }
}
