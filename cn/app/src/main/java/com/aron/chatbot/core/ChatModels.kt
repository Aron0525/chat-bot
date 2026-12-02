package com.aron.chatbot.core

import android.graphics.Rect

/** 推特包名。提示词分流、直填、页面身份都以它为准。 */
const val X_PACKAGE = "com.twitter.android"

/** One captured chat bubble. side is "me" (right) or "other" (left). */
data class Msg(val side: String, val text: String)

/**
 * 这一屏是什么形态，决定回复怎么写。
 *
 * [CHAT] 和 [DM] 是对话：回复要接住对方的话，看最近几条。
 * [POST] 是推特的帖子详情页：上面一条帖子，下面是别人的回复——回复只依据
 * 帖子正文写一条，评论区不看（那是别人的话，不是要回的对象）。
 * [FEED] 是推特的主页 / 列表页（一屏好几条帖子、混着别人的回复，没有回复框）。
 * 这里不生成回复：用户点进某条帖子才有回复框，那才是要回的地方。
 * 认出来是主页，是为了不把它当「读不到内容」报错，点球时说清往哪走。
 */
enum class ChatKind {
    CHAT,
    DM,
    POST,
    FEED
}

/**
 * A bubble the node tree can locate but not read (Feishu draws its message text
 * itself). [rect] is in screen coordinates; [side] is what the tree could infer
 * around the bubble. The service OCRs each rect to get the words.
 */
data class BubbleRect(val rect: Rect, val side: String)

/**
 * A snapshot of the currently-open conversation in whichever chat app is
 * foreground (see ChatAppAdapter).
 *
 * Adapter contract: `extract` returning null means "not in a chat window".
 * Returning a snapshot whose [messages] is empty means "in a chat window, but
 * the tree holds no text" — that is the OCR fallback's cue, and the one case
 * where [bubbleRects] may be populated.
 *
 * [note] is a caveat about how this snapshot was produced, shown verbatim in
 * the analysis panel (OCR captures cannot tell who said what).
 */
data class ChatSnapshot(
    val title: String?,
    val messages: List<Msg>,
    val bubbleRects: List<BubbleRect> = emptyList(),
    val note: String? = null,
    /** 这份快照从哪个 App 读来的；提示词要按 App 分流时用（推特走评论那套）。 */
    val sourcePkg: String? = null,
    /** 这一屏的形态：对话 / 推特私信 / 推特帖子页。默认按对话处理。 */
    val kind: ChatKind = ChatKind.CHAT,
    /** 标题的别名（帖子页 = 作者整行）。只给白名单匹配用，不参与会话身份。 */
    val titleAlias: String? = null
) {
    val latestFrom: String? get() = messages.lastOrNull()?.side

    /** A stable signature of the last few messages, to detect real changes. */
    fun signature(): String =
        messages.takeLast(6).joinToString("|") { "${it.side}:${it.text}" }

    /** 这个快照来自哪个 App；提示词按 App 分流时用。 */
    fun withSource(pkg: String?): ChatSnapshot = copy(sourcePkg = pkg)
}

/**
 * 这份快照是不是推特的（帖子页 / 私信）。推特那套提示词、直填、无记忆的规则
 * 都以它为界——「推特」和「其他」两个模式的分界线就是这里。
 *
 * 判据有两条，满足一条就算：来源包名是推特（正常路径 [withSource] 打的标），
 * 或者形态不是普通对话（只有推特适配器会产出 POST / DM）。第二条是兜底：
 * 任何路径忘了打 sourcePkg，推特也不会整个退化成聊天那套。
 */
val ChatSnapshot.isFromX: Boolean
    get() = sourcePkg == X_PACKAGE || kind != ChatKind.CHAT

/**
 * 「这一屏是推特的哪一页」，只推特需要，其他 App 返回 null。
 *
 * 推特所有页面都跑在同一个 Activity、同一个 window 里，光靠「包名 + 窗口 + 标题」
 * 认不出换页：同一个作者的两条帖子标题一模一样（都是 @handle），从 A 帖翻到 B 帖，
 * 会话身份没变，缓存和令牌就都沿用上一帖的——回复是给上一条帖子写的，或者在填的
 * 时候才发现不对，回一句「页面变了」。
 *
 * 所以帖子页把正文开头也算进身份里，私信页用标题（私信标题就是对方名字）。
 * 只取正文开头的非空白字符：换行、缩进、后面的尾巴（翻译、引用、平台补的
 * 「显示更多」）变了都不该算换了一页——算错换页的代价是白花一次接口。
 */
fun xPageKey(pkg: String?, snapshot: ChatSnapshot): String? {
    if (pkg != X_PACKAGE) return null
    // 主页 / 列表页自己就是一个身份：它没有回复框，也不生成回复。
    // 单独给它一个 key，是为了从主页点进帖子时页面身份一定会变，
    // 不会沿用主页那一轮的令牌和候选。
    if (snapshot.kind == ChatKind.FEED) return "feed"
    if (snapshot.kind != ChatKind.POST) return "dm|" + (snapshot.title ?: "")
    val head = snapshot.messages.firstOrNull()?.text.orEmpty()
        .filterNot { it.isWhitespace() }
        .take(POST_KEY_CHARS)
    return "post|" + (snapshot.title ?: "") + "|" + head
}

/** 正文取多少个字符当身份：够区分两条帖子，又不被展开/截断影响。 */
private const val POST_KEY_CHARS = 48

/** Jev's judgment result for one snapshot, plus the ranked candidate replies. */
data class Analysis(
    val trueIntent: Choice?,
    val dangerLevel: Score?,
    val sheNeeds: Choice?,
    val shouldReplyNow: Double?,
    val bestAction: Choice?,
    val tensionResolved: Double?,
    val literalQuestion: Double?,
    val rankedReplies: List<RankedReply>,
    val latencyMs: Long,
    val error: String? = null
)

data class Choice(val choice: String, val confidence: Double, val probabilities: Map<String, Double>)
data class Score(val score: Double, val confidence: Double, val maxLevel: Int)
data class RankedReply(val text: String, val prob: Double)
