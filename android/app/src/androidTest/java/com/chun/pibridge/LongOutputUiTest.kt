package com.chun.pibridge

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Only synthetic tool output; no connection to a PC or model. */
@RunWith(AndroidJUnit4::class)
class LongOutputUiTest {
    @get:Rule val ui = createComposeRule()

    private fun show(output: String) {
        val call = JSONObject().put("entryId", "call").put("message", JSONObject()
            .put("role", "assistant").put("content", JSONArray().put(JSONObject()
                .put("type", "toolCall").put("id", "long-read").put("name", "read")
                .put("arguments", JSONObject().put("path", "/synthetic/long-output.txt")))))
        val result = JSONObject().put("entryId", "result").put("message", JSONObject()
            .put("role", "toolResult").put("toolCallId", "long-read").put("content", output))
        val entries = listOf(call, result)
        ui.setContent { MaterialTheme {
            LazyColumn(Modifier.padding(top = 48.dp)) { item { MessageCard(call, entries) } }
        } }
    }

    @Test fun multiMegabyteToolResultLoadsCollapsedWithoutRenderingTheEntireOutput() {
        show("first\nsecond\nthird\n" + "日本語の長いツール出力😀\n".repeat(200000))
        ui.onNodeWithText("ツール: read").assertIsDisplayed()
        ui.onNodeWithText("first\nsecond\nthird").assertIsDisplayed()
        ui.onNodeWithText("成功").assertIsDisplayed()
    }

    @Test fun normalReadLimitOf2000LinesCanBeExpandedAndCollapsed() {
        show((1..2000).joinToString("\n") { "line $it: 日本語の試験出力" })
        ui.onNodeWithText("ツール: read").performClick()
        ui.onNodeWithText("line 2000:", substring = true).assertExists()
        ui.onNodeWithText("ツール: read").performClick()
        ui.onNodeWithText("line 2000:", substring = true).assertDoesNotExist()
        ui.onNodeWithText("成功").assertIsDisplayed()
    }
}
