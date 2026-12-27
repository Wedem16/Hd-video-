package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.ui.EmptyVideoPickerHero
import com.example.ui.theme.Luma4KTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `app name matches Luma4K`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Luma4K", context.getString(R.string.app_name))
    }

    @Test
    fun `empty picker hero displays pick button and handles click`() {
        var clicked = false
        composeTestRule.setContent {
            Luma4KTheme {
                EmptyVideoPickerHero(
                    isLoading = false,
                    errorMessage = null,
                    onPickVideo = { clicked = true }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("pick_video_button").assertIsDisplayed().performClick()
        assertTrue(clicked)
    }

    @Test
    fun `full LumaStudioApp root screen renders without crashing`() {
        composeTestRule.setContent {
            Luma4KTheme {
                com.example.ui.LumaStudioApp()
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("open_logs_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("open_diagnostics_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("pick_video_button").performScrollTo().assertIsDisplayed()
    }
}
