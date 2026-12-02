package com.aron.chatbot.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 推特帖子详情页挑正文的规则。
 *
 * 产品要求锁死在这一组用例里：上面是帖子、下面是别人的回复，回复只依据
 * 帖子正文写一条——所以正文必须是主贴，评论区里再长再有趣的话都不能顶替它。
 */
class XPickPostTest {

    private val h = 2670

    /** 典型一屏：标题栏 / 作者 / 正文 / 计数 / 按钮 / 回复框 / 回复。 */
    private fun typicalScreen(reply: String = "我觉得完全相反，线下面对面才能出点子。") = listOf(
        PostText(120, "帖子"),
        PostText(300, "In The Flesh @InTheFleshAI"),
        PostText(360, "远程办公的效率取决于团队怎么协作，工具只是放大器。"),
        PostText(520, "1.2万"),
        PostText(600, "回复"),
        PostText(640, "转推"),
        PostText(900, "Elon Musk @elonmusk"),
        PostText(960, reply)
    )

    @Test
    fun picksThePostAndNeverTheReplies() {
        val pick = pickPost(typicalScreen(), replyBoxTop = 700, screenHeight = h)
        assertEquals("In The Flesh @InTheFleshAI", pick?.author)
        assertEquals("远程办公的效率取决于团队怎么协作，工具只是放大器。", pick?.body)
    }

    @Test
    fun aLongerReplyBelowTheBoxDoesNotBecomeThePost() {
        val longReply = "我觉得完全相反：".repeat(10) + "线下面对面才能出点子，屏幕上根本吵不起来。"
        val pick = pickPost(typicalScreen(longReply), replyBoxTop = 700, screenHeight = h)
        assertEquals("远程办公的效率取决于团队怎么协作，工具只是放大器。", pick?.body)
    }

    @Test
    fun aPostMentioningReplyIsStillThePost() {
        // 旧规则见到「回复」两个字就把整条正文扔掉，正常帖子因此读不出来。
        val items = listOf(
            PostText(200, "某人 @someone"),
            PostText(260, "回复 这件事我觉得应该慢一点，先看清楚再下结论。")
        )
        val pick = pickPost(items, replyBoxTop = 900, screenHeight = h)
        assertEquals("回复 这件事我觉得应该慢一点，先看清楚再下结论。", pick?.body)
    }

    @Test
    fun buttonsAndCountsAreNotTheBody() {
        val items = listOf(
            PostText(200, "Sam Altman @sama"),
            PostText(260, "Reply"),
            PostText(300, "12K"),
            PostText(340, "Like"),
            PostText(420, "this is the whole point of the product")
        )
        val pick = pickPost(items, replyBoxTop = 900, screenHeight = h)
        assertEquals("this is the whole point of the product", pick?.body)
        assertEquals("Sam Altman @sama", pick?.author)
    }

    @Test
    fun scrolledIntoTheCommentsThereIsNoPostToReplyTo() {
        // 作者名已经滚出上半屏，屏幕上只剩别人的回复：不能拿它们当帖子。
        val items = listOf(
            PostText(1500, "Elon Musk @elonmusk"),
            PostText(1600, "这条回复看着很像帖子，但它不是。"),
            PostText(1800, "Another reply @someone_else")
        )
        assertNull(pickPost(items, replyBoxTop = 2000, screenHeight = h))
    }

    @Test
    fun noBodyAboveTheReplyBoxMeansUnknown() {
        val items = listOf(
            PostText(200, "某人 @someone"),
            PostText(300, "Elon Musk @elonmusk"),
            PostText(400, "一条回复，位置在回复框下面。")
        )
        assertNull(pickPost(items, replyBoxTop = 250, screenHeight = h))
    }

    @Test
    fun bodyAboveTheAuthorIsNotTaken() {
        val items = listOf(
            PostText(200, "正文跑到作者名上面去了，这不是正常的一屏。"),
            PostText(400, "某人 @someone")
        )
        assertNull(pickPost(items, replyBoxTop = 900, screenHeight = h))
    }

    @Test
    fun titleBarWithoutAHandleIsNotAPost() {
        // 没有 @handle 的标题栏（DM 列表的「聊天」页签、空会话页）不该被当成帖子页。
        val items = listOf(
            PostText(200, "聊天"),
            PostText(900, "一条看起来像正文的东西。")
        )
        assertNull(pickPost(items, replyBoxTop = 1200, screenHeight = h))
    }

    @Test
    fun emptyScreenIsUnknown() {
        assertNull(pickPost(emptyList(), replyBoxTop = 700, screenHeight = h))
    }

    @Test
    fun aColonInsideASentenceIsNotAMessageRow() {
        // 帖子正文里带冒号时，不能被读成「谁：正文」的私信行，
        // 否则整个帖子页会被当成私信，正文变成发件人。
        assertFalse(looksLikeDmSender("这件事的关键：工具只是放大器"))
        assertFalse(looksLikeDmSender("远程办公的效率取决于团队怎么协作，工具只是放大器"))
    }

    @Test
    fun dmSenderLabelsAreShortNames() {
        assertTrue(looksLikeDmSender("你"))
        assertTrue(looksLikeDmSender("You"))
        assertTrue(looksLikeDmSender("All-In"))
        assertTrue(looksLikeDmSender("@all_in_2026"))
    }

    @Test
    fun grokPanelTextIsNotAPost() {
        // Grok 面板的文案和正文在节点树里长得一样，而且往往就在作者名下面。
        // 拿它当正文的后果不是读不出，而是写出来的回复在接 Grok 的话。
        val items = listOf(
            PostText(200, "某人 @someone"),
            PostText(260, "Grok 正在分析这条帖子，请稍候。"),
            PostText(900, "Grok")
        )
        assertNull(pickPost(items, replyBoxTop = 1200, screenHeight = h))
    }

    @Test
    fun grokIsNotAConversationPartner() {
        // Grok 的入口/回答在树里也是「Grok：内容」这种行，读成私信就等于跟 Grok 聊天。
        assertFalse(looksLikeDmSender("Grok"))
        assertFalse(looksLikeDmSender("GROK"))
        assertFalse(looksLikeDmSender("问问 Grok"))
    }

    @Test
    fun aRealPostThatMentionsGrokSurvives() {
        // 正常帖子聊到 Grok 不能被一起挡掉。
        val items = listOf(
            PostText(200, "某人 @someone"),
            PostText(260, "Grok 4 这次的长上下文确实好用，价格也算克制。")
        )
        val pick = pickPost(items, replyBoxTop = 900, screenHeight = h)
        assertEquals("Grok 4 这次的长上下文确实好用，价格也算克制。", pick?.body)
    }

    // ---- 主页 / 列表页：认得出，但不在这里写回复 ----

    @Test
    fun aTimelineWithSeveralPostsIsAFeed() {
        val items = listOf(
            PostText(300, "In The Flesh @InTheFleshAI · 2小时"),
            PostText(360, "远程办公的效率取决于团队怎么协作，工具只是放大器。"),
            PostText(900, "Elon Musk @elonmusk · 4小时"),
            PostText(960, "顺便说一句，家里养猫的人应该都懂这种效率。"),
            PostText(1500, "Sam Altman @sama · 5小时"),
            PostText(1560, "这条是转来的，原帖作者说得挺清楚。")
        )
        assertTrue(looksLikeFeed(items))
    }

    @Test
    fun aSinglePostWithoutAReplyBoxIsNotAFeed() {
        // 帖子详情页在路上（回复框还没进树）时只有一行作者，不能当成主页。
        val items = listOf(
            PostText(300, "In The Flesh @InTheFleshAI · 2小时"),
            PostText(360, "远程办公的效率取决于团队怎么协作，工具只是放大器。")
        )
        assertFalse(looksLikeFeed(items))
    }

    @Test
    fun aDmListIsNotAFeed() {
        // 私信列表的每一行是「名字, @handle, 预览…」，不是作者行。
        val items = listOf(
            PostText(300, "All-In, @all_in_2026, 你这个说的就是那…"),
            PostText(500, "Sam, @sam_2026, 明天那件事定了吗"),
            PostText(700, "Kai, @kai_dev, 我先把方案发你")
        )
        assertFalse(looksLikeFeed(items))
    }

    @Test
    fun aBareHandleColumnIsNotAnAuthorLine() {
        // 私信列表如果把手柄单独放一列，那一列不该让整屏被认成主页。
        val items = listOf(
            PostText(300, "All-In, @all_in_2026, 你这个说的就是那…"),
            PostText(340, "@all_in_2026"),
            PostText(380, "@sam_2026")
        )
        assertFalse(looksLikeFeed(items))
    }
}
