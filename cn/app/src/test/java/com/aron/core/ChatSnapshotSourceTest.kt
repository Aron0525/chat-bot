package com.aron.core

import com.aron.chatbot.core.ChatKind
import com.aron.chatbot.core.ChatSnapshot
import com.aron.chatbot.core.Msg
import com.aron.chatbot.core.isFromX
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 推特 / 其他 两个模式分界的地基：ChatSnapshot.withSource 打的来源标记
 * 和 isFromX 判据。推特走 CommentPrompts、其他 App 走聊天版，直填也只在
 * 推特上生效——判据错了推特就整个退化成聊天那套。锁住打标和判据防回归。
 */
class ChatSnapshotSourceTest {

    @Test
    fun withSourceTagsTheSnapshot() {
        val snap = ChatSnapshot("标题", listOf(Msg("other", "你好")))
        assertNull(snap.sourcePkg)
        val tagged = snap.withSource("com.twitter.android")
        assertEquals("com.twitter.android", tagged.sourcePkg)
    }

    @Test
    fun withSourceKeepsEverythingElseIntact() {
        val snap = ChatSnapshot("标题", listOf(Msg("other", "一"), Msg("me", "二")))
        val tagged = snap.withSource("com.tencent.mobileqq")
        assertEquals(snap.title, tagged.title)
        assertEquals(snap.messages, tagged.messages)
    }

    @Test
    fun withSourceIsIdempotent() {
        val tagged = ChatSnapshot(null, emptyList()).withSource("com.twitter.android")
        assertEquals("com.twitter.android", tagged.withSource("com.twitter.android").sourcePkg)
    }

    @Test
    fun withSourceKeepsTheScreenKind() {
        // 帖子页标记丢了会被当成聊天页，提示词就回到「看最近对话」那套
        val post = ChatSnapshot(null, emptyList(), kind = ChatKind.POST)
            .withSource("com.twitter.android")
        assertEquals(ChatKind.POST, post.kind)
    }

    @Test
    fun defaultKindIsConversation() {
        assertEquals(ChatKind.CHAT, ChatSnapshot(null, emptyList()).kind)
    }

    @Test
    fun isFromXNeedsEitherThePackageOrAnXScreenKind() {
        // 正常路径：captureNow 打了来源标
        assertTrue(ChatSnapshot(null, emptyList()).withSource("com.twitter.android").isFromX)
        // 兜底路径：来源标丢了，但形态是推特适配器产的 POST / DM
        assertTrue(ChatSnapshot(null, emptyList(), kind = ChatKind.POST).isFromX)
        assertTrue(ChatSnapshot(null, emptyList(), kind = ChatKind.DM).isFromX)
        // 其他 App：普通对话 +别家包名，两条都不占
        assertFalse(ChatSnapshot(null, emptyList()).isFromX)
        assertFalse(ChatSnapshot(null, emptyList()).withSource("com.tencent.mobileqq").isFromX)
    }

    @Test
    fun titleAliasIsCarriedButStaysOutOfTheSignature() {
        // 别名只给白名单匹配：作者行里的相对时间会变，绝不能进会话身份
        val snap = ChatSnapshot(
            "@all_in_2026", listOf(Msg("other", "帖子正文")),
            kind = ChatKind.POST, titleAlias = "All-In @all_in_2026 · 2小时"
        )
        assertEquals("All-In @all_in_2026 · 2小时", snap.titleAlias)
        assertEquals("@all_in_2026|帖子正文".substringBefore('|'), snap.title)
        assertEquals("other:帖子正文", snap.signature())
    }
}
