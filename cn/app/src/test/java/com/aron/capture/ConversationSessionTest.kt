package com.aron.chatbot.capture

import org.junit.Assert.*
import org.junit.Test

class ConversationSessionTest {
    private val chatA = ConversationSession.Target("com.tencent.mobileqq", 7, "Alice")
    private val chatB = chatA.copy(title = "Bob")

    @Test fun unchangedConversationAcceptsBothCallbacks() {
        val session = ConversationSession()
        session.observe(chatA)
        val request = session.begin()!!
        assertFalse(session.observe(chatA))
        assertTrue(session.accepts(request)) // judgment
        assertTrue(session.accepts(request)) // replies
    }

    @Test fun switchingChatRejectsOldResultsAndFill() {
        val session = ConversationSession()
        session.observe(chatA)
        val request = session.begin()!!
        session.observe(chatB)
        assertFalse(session.accepts(request))
        assertTrue(session.accepts(session.begin()!!))
    }

    @Test fun returningToOriginalChatDoesNotReviveOldRequest() {
        val session = ConversationSession()
        session.observe(chatA)
        val old = session.begin()!!
        session.observe(chatB)
        session.observe(chatA)
        assertFalse(session.accepts(old))
    }

    @Test fun sameTitleInDifferentAppIsDifferentTarget() {
        val session = ConversationSession()
        session.observe(chatA)
        val request = session.begin()!!
        session.observe(chatA.copy(pkg = "com.twitter.android"))
        assertFalse(session.accepts(request))
    }

    @Test fun replacementWindowInvalidatesTarget() {
        val session = ConversationSession()
        session.observe(chatA)
        val request = session.begin()!!
        session.observe(chatA.copy(windowId = 8))
        assertFalse(session.accepts(request))
    }

    /** Identity is app + window + title (#71): new messages in the same chat keep an in-flight request valid. */
    @Test fun newMessagesInTheSameChatKeepTheRequest() {
        val session = ConversationSession()
        session.observe(chatA.copy(messagesSignature = "other:hello"))
        val request = session.begin()!!
        session.observe(chatA.copy(messagesSignature = "other:goodbye"))
        assertTrue(session.accepts(request))
    }

    @Test fun leavingChatInvalidatesResultsAndDelayedWrites() {
        val session = ConversationSession()
        session.observe(chatA)
        val request = session.begin()!!
        session.observe(null)
        assertFalse(session.accepts(request))
        assertNull(session.begin())
    }

    @Test fun newRequestRejectsPreviousRequestEvenInSameChat() {
        val session = ConversationSession()
        session.observe(chatA)
        val old = session.begin()!!
        val new = session.begin()!!
        assertFalse(session.accepts(old))
        assertTrue(session.accepts(new))
    }

    @Test fun explicitInvalidationRejectsScreenshotAndNetworkCallbacks() {
        val session = ConversationSession()
        session.observe(chatA)
        val screenshot = session.token()!!
        val request = session.begin()!!
        session.invalidate()
        assertFalse(session.accepts(screenshot))
        assertFalse(session.accepts(request))
    }

    /**
     * 推特：同一个作者、同一个窗口、同一个标题，但是从一条帖子翻到了另一条。
     * 这种情况必须算「换了会话」，否则旧候选会填到新帖子上。
     */
    @Test fun anotherPageUnderTheSameTitleIsAnotherConversation() {
        val session = ConversationSession()
        val postA = ConversationSession.Target(X_PKG, 3, "@same_author", pageKey = "post|@same_author|第一条正文")
        val postB = postA.copy(pageKey = "post|@same_author|第二条正文")
        session.observe(postA)
        val request = session.begin()!!
        session.observe(postB)
        assertFalse(session.accepts(request))
        assertTrue(session.accepts(session.begin()!!))
    }

    @Test fun samePageKeepsTheRequestAlive() {
        val session = ConversationSession()
        val postA = ConversationSession.Target(X_PKG, 3, "@same_author", pageKey = "post|@same_author|第一条正文")
        session.observe(postA)
        val request = session.begin()!!
        session.observe(postA.copy(pageKey = "post|@same_author|第一条正文"))
        assertTrue(session.accepts(request))
    }

    private companion object {
        const val X_PKG = "com.twitter.android"
    }
}
