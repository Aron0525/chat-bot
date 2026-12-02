package com.aron.chatbot.capture

import android.content.res.Resources
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.aron.chatbot.core.BubbleRect
import com.aron.chatbot.core.ChatKind
import com.aron.chatbot.core.ChatSnapshot
import com.aron.chatbot.core.Msg

/**
 * Per-app capture rules. An adapter turns one messaging app's open chat window
 * into a neutral [ChatSnapshot]; everything downstream (Jev judgment, overlay,
 * fill) is app-agnostic.
 *
 * [extract]'s three-way contract (v1.3 B stage — the service depends on it):
 * - `null`            → not in this app's chat window (list screen, moments,
 *                       settings…). The service does nothing at all.
 * - messages empty    → in a chat window, but the tree carries no message text.
 *                       The service may fall back to screenshot + OCR. Each
 *                       adapter names below what proves "we are in a chat".
 * - messages non-empty→ normal capture.
 *
 * Adapters only read what the app exposes to an ordinary accessibility service.
 * An app that hides its node tree or blocks screenshots is not supported.
 */
interface ChatAppAdapter {
    val pkg: String
    fun extract(root: AccessibilityNodeInfo, res: Resources): ChatSnapshot?
}

/** Shared helpers. */
private fun looksLikeTimestamp(t: String): Boolean =
    Regex("""\d{1,2}[:：]\d{2}""").containsMatchIn(t) ||
        Regex("""\d+月\d+日""").containsMatchIn(t) ||
        t == "昨天" || t == "今天"

/**
 * Conversation title in the top action bar: the topmost short, roughly centered
 * text above the first message bubble. Constrained so we never grab an in-chat
 * timestamp. Used by QQ as a fallback when its title id is absent, by X, and by
 * the bubble menu's manual OCR capture.
 */
internal fun findTitleInActionBar(
    root: AccessibilityNodeInfo,
    firstBubbleTop: Int,
    width: Int,
    res: Resources,
    minCenterRatio: Double = 0.25,
    maxCenterRatio: Double = 0.75
): String? {
    val actionBarMax = minOf(firstBubbleTop, (res.displayMetrics.heightPixels * 0.14).toInt())
    val minCenterX = (width * minCenterRatio).toInt()
    val maxCenterX = (width * maxCenterRatio).toInt()
    val stack = ArrayDeque<AccessibilityNodeInfo>()
    stack.addLast(root)
    var best: String? = null
    var bestTop = Int.MAX_VALUE
    var guard = 0
    while (stack.isNotEmpty() && guard < 5000) {
        guard++
        val node = stack.removeLast()
        val text = node.text?.toString()
        if (!text.isNullOrBlank() && text.length <= 24 && !looksLikeTimestamp(text)) {
            val b = Rect(); node.getBoundsInScreen(b)
            if (b.bottom in 1 until actionBarMax && b.centerX() in minCenterX..maxCenterX) {
                if (b.top < bestTop) { bestTop = b.top; best = text }
            }
        }
        for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
    }
    return best
}

/**
 * Mobile QQ (com.tencent.mobileqq). Nodes are NOT obfuscated (verified on QQ
 * 9.3.50 / Xiaomi 14, 1200x2670): message bodies are plain TextViews carrying
 * `id/mjn`, so collecting only that id already excludes timestamps, sender
 * nicknames (`id/mjq`) and the full-width system notice strips.
 *
 * The whole app lives under one SplashActivity (fragment architecture), so
 * "are we in a chat window" can only be answered by the tree itself — here, by
 * the chat input box `id/input`. No input box → not a chat → null; input box
 * but no `id/mjn` bodies → empty snapshot (OCR fallback's cue).
 *
 * Sender side: QQ pins the avatar to the outer edge of its own side (others on
 * the left at x≈156/1200 ≈ 13% of width, me on the right at width−156). A long
 * incoming message can push its center past mid-screen, so we compare which
 * edge of the bubble hugs its avatar column instead of using the center point.
 */
class QQAdapter : ChatAppAdapter {
    override val pkg = "com.tencent.mobileqq"

    override fun extract(root: AccessibilityNodeInfo, res: Resources): ChatSnapshot? {
        val width = res.displayMetrics.widthPixels
        // top, left, right, text
        val bubbles = ArrayList<Bubble>()
        var firstBubbleTop = Int.MAX_VALUE
        // Top of the first message row, nickname included: the title fallback must
        // stay above it, or a group member's nickname right under the top bar gets
        // taken for the chat title while QQ re-lays out its list during a scroll.
        var firstContentTop = Int.MAX_VALUE
        var title: String? = null
        var hasInput = false

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var guard = 0
        while (stack.isNotEmpty() && guard < 5000) {
            guard++
            val node = stack.removeLast()
            val id = node.viewIdResourceName
            val text = node.text?.toString()
            if (id == BUBBLE_ID && !text.isNullOrBlank()) {
                val b = Rect(); node.getBoundsInScreen(b)
                bubbles.add(Bubble(b.top, b.left, b.right, text))
                if (b.top < firstBubbleTop) firstBubbleTop = b.top
            }
            if (id == NICK_ID) {
                val b = Rect(); node.getBoundsInScreen(b)
                if (b.top < firstContentTop) firstContentTop = b.top
            }
            if (!hasInput && id == INPUT_ID) hasInput = true
            if (id == TITLE_ID && title == null) text?.let { if (it.isNotBlank()) title = it }
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        if (bubbles.isEmpty() && !hasInput) return null

        if (title == null) title = findTitleInActionBar(root, minOf(firstBubbleTop, firstContentTop), width, res)
        if (bubbles.isEmpty()) return ChatSnapshot(title, emptyList())

        val avatarEdge = (width * 0.13).toInt()
        bubbles.sortBy { it.top }
        val msgs = bubbles.map { b ->
            val dl = kotlin.math.abs(b.left - avatarEdge)
            val dr = kotlin.math.abs((width - avatarEdge) - b.right)
            Msg(if (dr < dl) "me" else "other", b.text)
        }
        return ChatSnapshot(title, msgs)
    }

    private data class Bubble(val top: Int, val left: Int, val right: Int, val text: String)

    companion object {
        private const val BUBBLE_ID = "com.tencent.mobileqq:id/mjn"
        private const val TITLE_ID = "com.tencent.mobileqq:id/371"
        private const val NICK_ID = "com.tencent.mobileqq:id/mjq"
        private const val INPUT_ID = "com.tencent.mobileqq:id/input"
    }
}

/** Only my own Feishu bubbles carry the sent/read strip. */
private const val FEISHU_READ_STATE_ID = "time_read_state_container_align_bubble"

/** Does this bubble carry the "sent / read" strip that only mine have? */
private fun feishuHasReadState(bubble: AccessibilityNodeInfo): Boolean {
    val stack = ArrayDeque<AccessibilityNodeInfo>()
    stack.addLast(bubble)
    var guard = 0
    while (stack.isNotEmpty() && guard < 400) {
        guard++
        val node = stack.removeLast()
        val id = node.viewIdResourceName ?: ""
        if (id.endsWith(FEISHU_READ_STATE_ID)) return true
        for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
    }
    return false
}

/**
 * Feishu bubble rectangles in SCREEN coordinates, top to bottom, with the side
 * the read-receipt strip implies.
 *
 * Split out of [FeishuAdapter.extract] so the capture service can call it again
 * from inside the screenshot callback: several hundred ms pass between reading
 * the tree and the picture arriving (debounce + overlay hide + the shot itself),
 * and a list that scrolled in between would make us crop the wrong rows.
 */
internal fun collectFeishuBubbleRects(
    root: AccessibilityNodeInfo,
    res: Resources
): List<BubbleRect> {
    val height = res.displayMetrics.heightPixels
    val topBand = (height * 0.14).toInt()      // action bar + tab row
    val bottomBand = (height * 0.84).toInt()   // input box + keyboard
    val rects = ArrayList<BubbleRect>()
    val stack = ArrayDeque<AccessibilityNodeInfo>()
    stack.addLast(root)
    var guard = 0
    while (stack.isNotEmpty() && guard < 6000) {
        guard++
        val node = stack.removeLast()
        val id = node.viewIdResourceName ?: ""
        if (id.endsWith(":id/bubble_content_container")) {
            val b = Rect(); node.getBoundsInScreen(b)
            if (b.width() > 0 && b.height() > 0 && b.bottom > topBand && b.top < bottomBand) {
                rects.add(BubbleRect(Rect(b), if (feishuHasReadState(node)) "me" else "other"))
            }
        }
        for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
    }
    rects.sortBy { it.rect.top }
    return rects
}

/**
 * Feishu / Lark (com.ss.android.lark). Nodes are not obfuscated, but the message
 * text is DRAWN, not laid out as views (verified 2026-09-21): the tree gives us
 * bubble rectangles and chrome, and almost never a body. So this adapter is a
 * hybrid — it reports what it can read as messages (usually nothing) and always
 * reports the bubble geometry in [ChatSnapshot.bubbleRects] for the service to
 * OCR rect by rect.
 *
 * "In a chat window" = the tree has `id/message`, `id/bubble_content_container`
 * or the `id/kb_rich_text_content` input box.
 *
 * Side: Feishu left-aligns everyone, so geometry says nothing. What does say
 * something is the read-receipt strip (`…time_read_state_container_align_bubble`)
 * that only hangs off MY bubbles — present → "me", absent → "other". Unverified
 * on a real device (see the B-stage report's gaps).
 */
class FeishuAdapter : ChatAppAdapter {
    override val pkg = "com.ss.android.lark"

    override fun extract(root: AccessibilityNodeInfo, res: Resources): ChatSnapshot? {
        val width = res.displayMetrics.widthPixels
        val height = res.displayMetrics.heightPixels
        val topBand = (height * 0.14).toInt()      // action bar + tab row
        val bottomBand = (height * 0.84).toInt()   // input box + keyboard

        var isChat = false
        var title: String? = null
        val items = ArrayList<Triple<Int, Int, String>>() // top, centerX, text
        // Same collection the service re-runs inside the screenshot callback.
        val rects = collectFeishuBubbleRects(root, res)

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var guard = 0
        while (stack.isNotEmpty() && guard < 6000) {
            guard++
            val node = stack.removeLast()
            val id = node.viewIdResourceName ?: ""
            if (id.endsWith(":id/message") || id.endsWith(":id/bubble_content_container") ||
                id.endsWith(":id/kb_rich_text_content")) isChat = true
            if (id.endsWith(":id/group_name")) node.text?.toString()?.let { if (title == null) title = it }

            val text = node.text?.toString()
            val cls = node.className?.toString()
            if (!text.isNullOrBlank() && cls == "android.widget.TextView" && !isChrome(id) && !looksLikeTimestamp(text)) {
                val b = Rect(); node.getBoundsInScreen(b)
                if (b.top in (topBand + 1) until bottomBand) {
                    items.add(Triple(b.top, b.centerX(), text.trim()))
                }
            }
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        if (!isChat) return null

        if (items.isEmpty()) return ChatSnapshot(title, emptyList(), rects)

        items.sortBy { it.first }
        val msgs = items.map { (_, cx, text) ->
            Msg(if (cx > width / 2) "me" else "other", text)
        }
        return ChatSnapshot(title, msgs, rects)
    }

    /** Non-message UI text to skip: title, sender name, time, system notices,
     *  the input EditText. Bodies have no id (bare TextView) so they pass. */
    private fun isChrome(id: String): Boolean =
        id.endsWith(":id/group_name") ||
            id.endsWith(":id/name_tv") ||
            id.endsWith(":id/date_tv") ||
            id.endsWith(":id/system_label") ||
            id.endsWith(":id/kb_rich_text_content") ||
            id.endsWith(":id/thread_title_tv") ||
            id.endsWith(":id/thread_subtitle_tv")
}

/**
 * 这条 contentDescription 的形状像不像一条私信（"谁：正文"）。
 *
 * 只有分隔符还不够：帖子正文里也会出现冒号（"这件事的关键：协作方式"），
 * 拿它当消息行的话，帖子页会被读成私信，然后整段正文变成「发件人：正文」。
 * 私信的发送者标签是显示名或「你」——短，而且不会带句读。所以这里要求
 * 分隔符前那段是短标签，长句子里的冒号不算。
 */
internal fun looksLikeDmSender(sender: String): Boolean {
    val s = sender.trim()
    if (s.isEmpty() || s.length > 24) return false
    if (isGrokLabel(s)) return false
    return s.none { it in "。！？!?，,；;：:" }
}

/**
 * Grok 的入口标签（"Grok"、"问问 Grok"）。它跟私信的发送者标签长得一模一样，
 * 而且 Grok 的回答面板里每一条都是「Grok：回答」，不挡掉的话整块面板会被读成
 * 一段私信，写出来的回复就是在接 Grok 的话。
 */
private fun isGrokLabel(s: String): Boolean =
    s.equals("Grok", true) || s.equals("GROK", true) ||
        s.startsWith("Grok ", true) ||
        (s.startsWith("问问", true) && s.contains("Grok", true)) ||
        s.startsWith("Ask Grok", true)

/** Trailing "8:11 上午" / "10:29 下午" / "8:11 AM" stamp X glues onto a message. */
private val X_TAIL_TIME = Regex("""\d{1,2}[:：]\d{2}\s*(上午|下午|AM|PM|am|pm)?$""")

/** X uses "。" as a field separator, so a message can end with a run of them. */
private val X_TRAILING_DOTS = Regex("""。+$""")

/** 作者标识：@handle（推特用户名的统一形态）。 */
private val X_HANDLE = Regex("@[A-Za-z0-9_]{2,15}")

/** 互动栏的数字（"1.2万"、"234"、"12K"）。 */
private val X_PURE_NUMBER = Regex("""^[\d,.\s万kK]+$""")

/** 时间戳（"10:29"、"10:29 · 2026年1月1日"）。 */
private val X_TIME_ONLY = Regex("""^\d{1,2}[:：]\d{2}.*$""")

/**
 * 帖子页的工具条文案。帖子详情页里除正文之外还有一排按钮（回复 / 转推 /
 * 喜欢…）和标题栏，它们同样是短文本，靠这个表挡在正文之外。
 */
private val X_UI_WORDS = listOf(
    "回复", "Reply", "转推", "Repost", "引用", "Quote", "喜欢", "Like",
    "书签", "Bookmark", "分享", "Share", "查看", "View", "更多", "More",
    "关注", "Follow", "订阅", "Subscribe", "翻译", "Translate", "复制", "Copy",
    "举报", "Report", "隐藏", "Hide", "播放", "Play", "推广", "Promoted",
    "广告", "Ad", "帖子", "Post"
)

/** 一屏上读到的一条文本，带着它的屏幕纵坐标（用来判断在主贴区还是评论区）。 */
internal data class PostText(val top: Int, val text: String)

/** 帖子页挑出来的东西：作者（"名字 @handle"）和帖子正文。 */
internal data class PostPick(val author: String?, val body: String)

/**
 * 从帖子详情页的一屏文本里挑出「主贴」。
 *
 * 分界线是回复输入框的顶边 [replyBoxTop]：帖子正文和它的互动按钮在上，
 * 回复框和别人的回复在下。于是主贴区 = 上半屏、作者名之后、回复框之前。
 * 正文取该区间里最长的一条——推特的正文是单个节点（长推文带换行也在同一个
 * 节点里），而按钮、时间、计数都短。
 *
 * 作者名必须落在上半屏：滚到评论区时作者名已经滚出屏幕，屏幕上只剩下别人的
 * 回复，那些话不是要回的对象，这时返回 null 让球标成认不出，而不是拿某条
 * 回复当帖子去写评论。
 */
internal fun pickPost(items: List<PostText>, replyBoxTop: Int, screenHeight: Int): PostPick? {
    val sorted = items.sortedBy { it.top }
    val handle = sorted.firstOrNull {
        it.top < screenHeight * 0.5 && it.text.length <= 60 && X_HANDLE.containsMatchIn(it.text)
    } ?: return null
    val body = sorted
        .filter { it.top > handle.top && it.top < replyBoxTop }
        .filter { looksLikePostBody(it.text) }
        .maxByOrNull { it.text.length }?.text
        ?: return null
    return PostPick(handle.text.trim(), body.trim())
}

/** 像不像帖子正文：不是按钮文案、不是纯数字、不是时间戳、不是 Grok 面板。 */
private fun looksLikePostBody(text: String): Boolean {
    val s = text.trim()
    if (s.length < 2) return false
    if (X_PURE_NUMBER.matches(s) || X_TIME_ONLY.matches(s)) return false
    if (isGrokPanel(s)) return false
    if (s.length <= 16 && X_UI_WORDS.any { s == it || s.startsWith(it) }) return false
    return true
}

/** 主页 / 列表页在会话里的名字（只用于显示和身份，不参与白名单匹配）。 */
private const val X_FEED_TITLE = "主页"

/**
 * 这一屏像不像推特的主页 / 列表页。
 *
 * 判据是「至少两行作者行」：短、带 @handle、不是私信列表那种
 * 「名字, @handle, 预览…」的形状（那种带 ", @"，是消息列表不走这里）。
 * 主页一屏通常两到四条帖子，每条都有自己的作者行；帖子详情页和私信
 * 都不满足——详情页有底部的回复框，私信是「谁：正文」的行。
 */
internal fun looksLikeFeed(items: List<PostText>): Boolean {
    val authors = items.count {
        val t = it.text.trim()
        t.length <= 64 &&
            X_HANDLE.containsMatchIn(t) &&
            // 纯 @handle 不算作者行：私信列表如果把手柄单独放在一列，
            // 那一列不该让整屏被认成主页。作者行是「名字 @handle · 时间」。
            !X_HANDLE.matches(t) &&
            !t.contains(", @")
    }
    return authors >= 2
}

/**
 * 主页快照：认出来了，但没有可回的对象——回复框在帖子里面。
 * 返回 null = 这一屏连主页都不像，交回上层判「认不出」。
 */
private fun feedSnapshot(items: List<PostText>): ChatSnapshot? {
    if (!looksLikeFeed(items)) return null
    return ChatSnapshot(X_FEED_TITLE, emptyList(), kind = ChatKind.FEED)
}

/**
 * 推特自己的 Grok 面板文案（入口按钮、回答、加载中的提示）。
 *
 * 面板和帖子正文在节点树里长得一样：都是一段长文本，位置也落在作者名和回复框
 * 之间，所以正文挑选规则挑到它时，写出来的评论其实是在接 Grok 的话。这里按
 * 开头几个词挡掉——面板文案是固定的，帖子正文很少正好这么开头。
 */
private fun isGrokPanel(text: String): Boolean {
    val s = text.trim()
    if (s.equals("Grok", true) || s.equals("GROK", true)) return true
    return X_GROK_PANEL_WORDS.any { s.startsWith(it, ignoreCase = true) }
}

private val X_GROK_PANEL_WORDS = listOf(
    "Grok 正在", "Grok正在", "Grok 的回答", "Grok的回答", "Grok 说", "Grok说",
    "Grok 分析", "Grok分析", "Grok 搜索", "Grok搜索", "Grok 生成", "Grok生成",
    "Grok 总结", "Grok总结", "Grok 可以", "Grok 无法", "Grok 认为", "Grok认为",
    "问问 Grok", "问问Grok", "Ask Grok"
)

/**
 * Split one X DM row's contentDescription into (sender, body).
 *
 * "你：你这个说的就是那个虚拟人物，是吗？。8:11 上午。Read。"
 *      → ("你", "你这个说的就是那个虚拟人物，是吗？")
 * "你：他这个东西开源应该问题不大。。。Read。"
 *      → ("你", "他这个东西开源应该问题不大")
 * "All-In：附加的帖子。。"          → ("All-In", "附加的帖子")
 *
 * The sender is everything before the FIRST separator (full-width "：" in the
 * Chinese UI, ": " as a rough fallback elsewhere); the rest is the body plus
 * chrome — the read receipt, the timestamp, and the "。" gluing them on — which
 * is stripped from the tail in that order. Punctuation the user actually typed
 * ("是吗？") survives. Null when there is no separator or nothing is left.
 */
private fun parseXDesc(desc: String): Pair<String, String>? {
    val full = desc.indexOf('：')
    val half = desc.indexOf(": ")
    val cut: Int
    val skip: Int
    when {
        full >= 0 && (half < 0 || full <= half) -> { cut = full; skip = 1 }
        half >= 0 -> { cut = half; skip = 2 }
        else -> return null
    }
    val sender = desc.substring(0, cut).trim()
    var body = desc.substring(cut + skip).trim()
    for (tail in arrayOf("Read。", "Read", "已读。", "已读")) {
        if (body.endsWith(tail)) { body = body.removeSuffix(tail).trim(); break }
    }
    body = X_TRAILING_DOTS.replace(body, "").trim()
    X_TAIL_TIME.find(body)?.let { body = body.substring(0, it.range.first).trim() }
    body = X_TRAILING_DOTS.replace(body, "").trim()
    if (sender.isEmpty() || body.isEmpty()) return null
    return sender to body
}

/**
 * X / Twitter (com.twitter.android). Two screens share one activity, and they
 * are read by two different rules:
 *
 * **DM thread** (verified on X 12.25.2 / Xiaomi 14, 1200x2670, Chinese system
 * language). Compose UI: each message is a bare `android.view.View` with NO
 * resource-id, full screen width and empty text — the whole message lives in
 * contentDescription ("All-In：重新写了一个😂。10:29 下午。"). The date divider is a
 * TextView with no "：", so filtering on class + full width + a separator keeps
 * it out. An attachment row ("All-In：附加的帖子。。") nests the quoted post's own
 * TextViews; we only take the row View's own desc, never its children.
 *
 * **Post detail** (a tweet on top, other people's replies below). No
 * "sender：body" rows at all, so it is read by [extractPost]: only the post
 * itself — the author and the body above the reply box — and never the replies.
 * The user replies to the post, not to the comment section.
 *
 * **Feed** (主页 / profile lists): several posts — and other people's replies
 * mixed in — with NO reply box anywhere on screen. There is nothing to reply to
 * here: the reply box lives inside each post. It is still recognised, as a
 * [ChatKind.FEED] snapshot, so the ball can say "点进帖子再回" instead of
 * reporting the screen as unreadable.
 *
 * Every screen runs under the same MainActivity, so "which one is this" can
 * only be answered by the tree. A DM thread has "sender：body" rows; the DM list
 * has neither (its rows read "All-In, @all_in_2026, …", hence the ", @" guard);
 * a post has a reply EditText but no rows at all.
 *
 * Side comes from the sender label ("你" / "You"), not geometry — every row is
 * full width no matter who spoke.
 */
class XAdapter : ChatAppAdapter {
    override val pkg = "com.twitter.android"

    override fun extract(root: AccessibilityNodeInfo, res: Resources): ChatSnapshot? {
        val width = res.displayMetrics.widthPixels
        val rows = ArrayList<Row>()
        var firstRowTop = Int.MAX_VALUE
        var hasInput = false
        // A full-width View whose desc has a separator ("：" / ": ") — the shape
        // of a message row, whether or not parseXDesc could fully parse it.
        var hasMessageRowShape = false
        // A thread with zero messages still carries this placeholder text.
        var hasDmLabel = false
        // DM-list-only signals: the "compose new DM" affordance, or a "聊天/
        // Messages" heading with nothing under it (parsed as an actual row).
        var hasNewDmMarker = false
        var sawListHeading = false

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var guard = 0
        while (stack.isNotEmpty() && guard < 6000) {
            guard++
            val node = stack.removeLast()
            val cls = node.className?.toString()
            if (!hasInput && (node.isEditable || cls == "android.widget.EditText")) hasInput = true

            val desc = node.contentDescription?.toString()
            if (desc == "新私信" || desc == "New message") hasNewDmMarker = true
            if (cls == "android.view.View" && !desc.isNullOrBlank() && !desc.contains(", @")) {
                val b = Rect(); node.getBoundsInScreen(b)
                if (b.left == 0 && b.right == width) {
                    if (desc.contains('：') || desc.contains(": ")) hasMessageRowShape = true
                    val parsed = parseXDesc(desc)
                    // 发送者标签不像人名的行（长句子里带冒号的帖子正文）不算消息行，
                    // 否则帖子页会被读成私信。
                    if (parsed != null && looksLikeDmSender(parsed.first)) {
                        rows.add(Row(b.top, parsed.first, parsed.second))
                        if (b.top < firstRowTop) firstRowTop = b.top
                    }
                }
            }

            if (cls == "android.widget.TextView") {
                val text = node.text?.toString()?.trim()
                if (text == "私信" || text == "Message" || text == "发送私信") hasDmLabel = true
                if (text == "聊天" || text == "Messages") sawListHeading = true
            }
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        // Explicit "this is the DM list, not a thread" signals — checked before
        // the generic rule below so they win even if a search box's EditText
        // would otherwise have counted as "hasInput".
        if (hasNewDmMarker || (sawListHeading && rows.isEmpty())) return null

        // 私信线程：只要有「谁：正文」那种行，这一屏就是私信，先按私信返回。
        // 以前这里把整页先交给帖子页规则，私信的每一行都被当成「帖子 + 回复」，
        // 提示词里因此塞满「名字：内容」，我/对方的区分也丢了。
        if (rows.isNotEmpty()) {
            rows.sortBy { it.top }
            val title = findTitleInActionBar(root, firstRowTop, width, res, 0.15, 0.85)
            val msgs = rows.map {
                Msg(if (it.sender == "你" || it.sender == "You") "me" else "other", it.text)
            }
            return ChatSnapshot(title, msgs, kind = ChatKind.DM)
        }

        // 不是私信，再试帖子详情页 / 主页。新会话挂着「私信」占位也照样走一遍：
        // 那屏没有 @handle，帖子规则本来也认不出，会落到下面的空会话分支。
        // 以前这里用 hasDmLabel 挡住，是为了不让占位页被当成帖子；现在帖子规则
        // 还多了一条「主页」分支，这个门再留着，主页（底部导航也带「私信」）就进不去了。
        extractPost(root, res)?.let { return it }

        // A chat window needs BOTH an input box AND something that only a
        // thread has: an actual message-row shape, or the "私信" placeholder an
        // empty thread shows. A list screen's search box has an EditText too,
        // so hasInput alone used to misfire OCR fallback on the DM list.
        if (!hasInput || !(hasMessageRowShape || hasDmLabel)) return null

        // In a DM thread but no rows parsed → empty snapshot (OCR fallback cue).
        val title = findTitleInActionBar(root, firstRowTop, width, res, 0.15, 0.85)
        return ChatSnapshot(title, emptyList(), kind = ChatKind.DM)
    }

    /**
     * 帖子详情页：只读主贴正文和作者，评论区一概不读。
     *
     * 用户要的是「看这条帖子，写一条回复」：帖子是对象，下面的回复是别人的话，
     * 不该拿来做上下文，更不该混进去当正文。所以这里只挑主贴区（上半屏、作者名
     * 之后、回复框之前）最长的那一条，[pickPost] 里有完整规则。
     *
     * 返回 null = 这一屏不是「帖子 + 回复框」的样子（交回私信逻辑 / 认不出）。
     */
    private fun extractPost(root: AccessibilityNodeInfo, res: Resources): ChatSnapshot? {
        val height = res.displayMetrics.heightPixels
        val items = ArrayList<PostText>()
        // 同一条文本可能既挂 text 又挂 contentDescription，按坐标+文本去重。
        val seen = HashSet<String>()
        var hasReplyBox = false
        var replyBoxTop = Int.MAX_VALUE
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var guard = 0
        while (stack.isNotEmpty() && guard < 6000) {
            guard++
            val node = stack.removeLast()
            val cls = node.className?.toString()
            if (node.isEditable || cls == "android.widget.EditText") {
                hasReplyBox = true
                val b = Rect(); node.getBoundsInScreen(b)
                // 键盘弹起、滚到评论区时输入框可能不在屏上（bounds 全 0）：
                // 那种坐标不能当分界线，留着 MAX 让正文取到整屏。
                if (b.top > 0 && b.top < replyBoxTop) replyBoxTop = b.top
            }
            val label = (node.text?.toString() ?: node.contentDescription?.toString())?.trim()
            if (!label.isNullOrBlank()) {
                val b = Rect(); node.getBoundsInScreen(b)
                if (seen.add("${b.top}|$label")) items.add(PostText(b.top, label))
            }
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        // 没有回复框：要么是主页 / 列表页（一屏好几条帖子，混着别人的回复），
        // 要么是别的什么页。主页要认出来——它不生成回复，但不能被当成「读不到内容」
        // 报错，点球时说清「点进帖子再回」。
        if (!hasReplyBox) return feedSnapshot(items)
        val pick = pickPost(items, replyBoxTop, height)
        if (pick == null) {
            // 有输入框但贴着屏幕顶部：那是主页顶上的搜索框，不是帖子页的回复框，
            // 按主页再认一次（帖子页的回复框永远在底部）。
            if (replyBoxTop < height * 0.4) return feedSnapshot(items)
            return null
        }
        // 标题只留 @handle。作者名那一行通常还挂着相对时间（"All-In @all_in_2026 · 2小时"），
        // 那个会随时间变，拿整行当会话标题的话，同一条帖子每次读出来都像换了个人，
        // 会话令牌跟着作废，缓存也命中不了——表现就是「一直重新生成」。
        val handle = X_HANDLE.find(pick.author.orEmpty())?.value ?: pick.author
        // titleAlias 带作者整行（"All-In @all_in_2026 · 2小时"）：标题收成 @handle
        // 之后，用户按显示名写的白名单条目要还能匹配上。
        return ChatSnapshot(
            handle, listOf(Msg("other", pick.body)),
            kind = ChatKind.POST, titleAlias = pick.author
        )
    }

    private data class Row(val top: Int, val sender: String, val text: String)
}
