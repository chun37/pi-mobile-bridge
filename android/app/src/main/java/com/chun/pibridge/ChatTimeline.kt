package com.chun.pibridge

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** A jump target after the content also handles a final message taller than the viewport. */
@Composable
internal fun ChatTimeline(
    listState: LazyListState,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    val showLatest by remember(listState) { derivedStateOf { listState.canScrollForward } }
    Box(modifier) {
        LazyColumn(
            Modifier.fillMaxSize().testTag("chat"),
            state = listState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            content()
            item { Spacer(Modifier.fillMaxWidth().height(1.dp).testTag("chatBottom")) }
        }
        if (showLatest) {
            SmallFloatingActionButton(
                onClick = {
                    scope.launch {
                        listState.animateScrollToItem(listState.layoutInfo.totalItemsCount - 1)
                    }
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp).testTag("jumpToLatest"),
            ) {
                Icon(Icons.Default.ArrowDownward, contentDescription = "最新へ")
            }
        }
    }
}
