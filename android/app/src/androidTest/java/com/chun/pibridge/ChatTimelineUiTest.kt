package com.chun.pibridge

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic content only: no PC, network, or model input. */
@RunWith(AndroidJUnit4::class)
class ChatTimelineUiTest {
    @get:Rule val ui = createComposeRule()
    private lateinit var state: LazyListState

    private fun show(count: Int, height: Int = 80) {
        ui.setContent { MaterialTheme {
            state = rememberLazyListState()
            ChatTimeline(state, Modifier.size(320.dp, 400.dp)) {
                items(count) { Text("Message $it", Modifier.height(height.dp)) }
            }
        } }
    }

    private fun jump() {
        ui.onNodeWithTag("jumpToLatest").assertIsDisplayed().performClick()
        ui.waitUntil(5000) { !state.canScrollForward }
        ui.onNodeWithTag("chatBottom").assertIsDisplayed()
        ui.onNodeWithTag("jumpToLatest").assertDoesNotExist()
    }

    @Test fun shortHistoryDoesNotShowButton() {
        show(1)
        ui.onNodeWithTag("chatBottom").assertIsDisplayed()
        ui.onNodeWithTag("jumpToLatest").assertDoesNotExist()
    }

    @Test fun longHistoryJumpsToBottomAndButtonReturnsWhenReadingEarlier() {
        show(200)
        jump()
        ui.onNodeWithTag("chat").performScrollToIndex(10)
        jump()
    }

    @Test fun finalMessageTallerThanViewportJumpsToItsEnd() {
        show(1, height = 2400)
        jump()
    }

    @Test fun appendedContentMakesButtonVisibleWithoutMovingReader() {
        var count by mutableIntStateOf(20)
        ui.setContent { MaterialTheme {
            state = rememberLazyListState()
            ChatTimeline(state, Modifier.size(320.dp, 400.dp)) {
                items(count) { Text("Message $it", Modifier.height(80.dp)) }
            }
        } }
        jump()
        ui.runOnIdle { count += 20 }
        ui.onNodeWithTag("jumpToLatest").assertIsDisplayed()
        jump()
    }

    @Test fun emptyHistoryDoesNotShowButton() {
        show(0)
        ui.onNodeWithTag("jumpToLatest").assertDoesNotExist()
    }
}
