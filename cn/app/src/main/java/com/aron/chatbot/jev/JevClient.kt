package com.aron.chatbot.jev

import com.aron.chatbot.core.Analysis
import com.aron.chatbot.core.ChatSnapshot
import com.aron.chatbot.core.Prefs
import com.aron.chatbot.core.RankedReply
import com.aron.chatbot.core.kb.ChatContext

/**
 * Thin facade over the three split clients so callers keep one entry point.
 * Construct with [Prefs] — every route reads its own address / key / model from
 * there, so switching providers in settings takes effect on the next call.
 */
class JevClient(prefs: Prefs) {

    private val judgeClient = JudgeClient(prefs)
    private val replyClient = ReplyClient(prefs)

    /** The 7 judgment questions. Errors come back inside [Analysis.error]. */
    fun judge(snapshot: ChatSnapshot, relationship: String, ctx: ChatContext? = null): Analysis =
        judgeClient.judge(snapshot, relationship, ctx)

    /**
     * Draft [count] candidates on the reply route, then rank them on the judge
     * route. A single candidate has nothing to rank, so that round is skipped.
     * [avoid] = replies already shown for this chat (the "换一组" request).
     */
    fun draftAndRank(
        snapshot: ChatSnapshot,
        relationship: String,
        ctx: ChatContext? = null,
        count: Int = 3,
        avoid: List<String> = emptyList()
    ): List<RankedReply> {
        val candidates = replyClient.draft(snapshot, relationship, ctx, count, avoid)
        if (candidates.size <= 1) return candidates.map { RankedReply(it, 1.0) }
        return judgeClient.rank(snapshot, relationship, candidates, ctx)
    }

    /**
     * 只写候选、不排序。排序本身是另一趟模型调用，推特直填用不上——
     * 它不显示卡片、也不显示概率，直接填第一条，多打一次接口只是多花钱、
     * 多一次超时的机会。
     */
    fun draftOnly(
        snapshot: ChatSnapshot,
        relationship: String,
        ctx: ChatContext? = null,
        count: Int = 3,
        avoid: List<String> = emptyList()
    ): List<RankedReply> =
        replyClient.draft(snapshot, relationship, ctx, count, avoid)
            .map { RankedReply(it, 1.0) }

    /** Judge + replies, sequential. Used by the settings connectivity test. */
    fun analyze(snapshot: ChatSnapshot, relationship: String, ctx: ChatContext? = null): Analysis {
        val a = judge(snapshot, relationship, ctx)
        if (a.error != null) return a
        val ranked = try { draftAndRank(snapshot, relationship, ctx) } catch (e: Exception) { emptyList() }
        return a.copy(rankedReplies = ranked)
    }
}
