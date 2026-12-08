package com.chun.pibridge

/** Full histories live in the disk cache, not in a session-count-sized memory cache.
 * Pending/unconfirmed drafts must survive eviction and are reconciled after reopening.
 */
internal fun BridgeState.retainingViewedChat(key: String): BridgeState = copy(
    chats = chats.mapNotNull { (pane, chat) ->
        when {
            pane == key -> pane to chat
            chat.pending.isNotEmpty() -> pane to chat.copy(entries = emptyList(), leaf = "", seq = 0)
            else -> null
        }
    }.toMap()
)

internal fun Conversation?.hasLoadedHistory(): Boolean =
    this != null && (entries.isNotEmpty() || leaf.isNotEmpty())
