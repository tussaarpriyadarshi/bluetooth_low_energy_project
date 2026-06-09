package com.example.holderapp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test

class HolderUiTest {
    @get:Rule
    val composeTestRule = createComposeRule()
    @Test
    fun test_IdlePhase_ShowsScanButton(){
        //launch the ui in idle state
        composeTestRule.setContent {
            HolderScreen(
                phase =HolderPhase.IDLE,
                statusLine="",
                requestedFields = emptyList(),
                finalMessage = "",
                onScanQr = {}, onAllow = {}, onDeny = {}, onReset = {}
            )
        }
        //checking if scan button is visible
        composeTestRule.onNodeWithText("Scan Verifier's QR Code").assertIsDisplayed()
    }
    @Test
    fun test_ConsentPhase_ShowsAllDenyButton() {
        //launch the ui in consent prompt phase
        composeTestRule.setContent {
            HolderScreen(
                phase = HolderPhase.CONSENT_PROMPT,
                statusLine = "",
                requestedFields = listOf("name", "dob"),
                finalMessage = "",
                onScanQr = {}, onAllow = {}, onDeny = {}, onReset = {}
            )
        }
        //check if the warning header is visible
        composeTestRule.onNodeWithText("Traffic Police is requesting your Driving Licence")
            .assertIsDisplayed()
        //check if allow and deny button is exist
        composeTestRule.onNodeWithText("Allow").assertIsDisplayed()
        composeTestRule.onNodeWithText("Deny").assertIsDisplayed()
    }
    }
