package com.aron.chatbot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 推特的「这一屏是哪一页」指纹。
 *
 * 这组用例锁的是四件事：换帖子要算换页、同一条帖子重复读要算同一页、
 * 私信按会话标题分、其它 App 不参与。
 */
class XPageKeyTest {

    private fun post(author: String, body: String) =
        ChatSnapshot(author, listOf(Msg("other", body)), sourcePkg = X_PACKAGE, kind = ChatKind.POST)

    private fun dm(title: String, last: String) =
        ChatSnapshot(title, listOf(Msg("other", last)), sourcePkg = X_PACKAGE, kind = ChatKind.DM)

    @Test
    fun twoPostsByTheSameAuthorAreDifferentPages() {
        // 同一个作者的两条帖子标题完全一样，光靠标题会把 B 帖当成 A 帖。
        val a = xPageKey(X_PACKAGE, post("@same_author", "第一条帖子的正文，讲的是远程办公。"))
        val b = xPageKey(X_PACKAGE, post("@same_author", "第二条帖子的正文，讲的是别的。"))
        assertNotEquals(a, b)
    }

    @Test
    fun theSamePostReadTwiceIsTheSamePage() {
        // 同一条帖子重复读，正文一模一样，必须命中同一页——否则每次点球都要重新生成。
        val a = xPageKey(X_PACKAGE, post("@same_author", "远程办公的效率取决于团队怎么协作。"))
        val b = xPageKey(X_PACKAGE, post("@same_author", "远程办公的效率取决于团队怎么协作。"))
        assertEquals(a, b)
    }

    @Test
    fun theTailOfALongPostDoesNotChangeThePage() {
        // 身份只看正文开头那一段：长贴后面附带的尾巴（翻译、引用、平台补的
        // 「显示更多」）变了，不该被当成换了一页，否则又要重新生成一次。
        val head = "这是一条很长的帖子，前半段就够区分了，后面无论怎么变都不该算换页，" +
            "因为身份只看开头这一段，多写一点把开头凑够长度，免得尾巴挤进来。"
        val a = xPageKey(X_PACKAGE, post("@same_author", head + "第一部分结尾。"))
        val b = xPageKey(X_PACKAGE, post("@same_author", head + "第二部分结尾多出来一大段。"))
        assertEquals(a, b)
    }

    @Test
    fun blankLinesAndSpacesDoNotChangeThePage() {
        val a = xPageKey(X_PACKAGE, post("@same_author", "第一行\n第二行"))
        val b = xPageKey(X_PACKAGE, post("@same_author", "第一行 第二行"))
        assertEquals(a, b)
    }

    @Test
    fun dmThreadsAreSplitByTitle() {
        val a = xPageKey(X_PACKAGE, dm("All-In", "在吗"))
        val b = xPageKey(X_PACKAGE, dm("另一个朋友", "在吗"))
        assertNotEquals(a, b)
        // 私信里来了新消息不算换页，否则正在写的那条会被作废。
        assertEquals(a, xPageKey(X_PACKAGE, dm("All-In", "刚发来的一条新消息")))
    }

    @Test
    fun otherAppsDoNotGetAPageKey() {
        assertNull(xPageKey("com.tencent.mobileqq", ChatSnapshot("Alice", listOf(Msg("other", "hi")))))
        assertNull(xPageKey(null, ChatSnapshot("Alice", listOf(Msg("other", "hi")))))
    }

    @Test
    fun theFeedIsItsOwnPage() {
        // 主页没有回复对象，但它得有个身份：从主页点进帖子时页面一定会变，
        // 不会沿用主页那一轮的令牌和候选。
        val feed = ChatSnapshot("主页", emptyList(), sourcePkg = X_PACKAGE, kind = ChatKind.FEED)
        assertEquals("feed", xPageKey(X_PACKAGE, feed))
    }

    @Test
    fun openingAPostFromTheFeedIsADifferentPage() {
        val feed = ChatSnapshot("主页", emptyList(), sourcePkg = X_PACKAGE, kind = ChatKind.FEED)
        val post = post("@same_author", "远程办公的效率取决于团队怎么协作。")
        assertNotEquals(xPageKey(X_PACKAGE, feed), xPageKey(X_PACKAGE, post))
    }
}
