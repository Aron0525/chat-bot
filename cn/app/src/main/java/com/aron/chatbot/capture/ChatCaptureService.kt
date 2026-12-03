package com.aron.chatbot.capture

import android.accessibilityservice.AccessibilityService
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.aron.chatbot.capture.ocr.MlKitOcr
import com.aron.chatbot.capture.ocr.OcrLine
import com.aron.chatbot.capture.ocr.ScreenCapture
import com.aron.chatbot.core.BubbleRect
import com.aron.chatbot.core.ChatKind
import com.aron.chatbot.core.ChatSnapshot
import com.aron.chatbot.core.Msg
import com.aron.chatbot.core.Prefs
import com.aron.chatbot.core.QuickFillSession
import com.aron.chatbot.core.RankedReply
import com.aron.chatbot.core.X_PACKAGE
import com.aron.chatbot.core.isFromX
import com.aron.chatbot.core.xPageKey
import com.aron.chatbot.core.kb.ContextBuilder
import com.aron.chatbot.core.kb.KbStore
import com.aron.chatbot.jev.JevClient
import com.aron.chatbot.overlay.OverlayController
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The live capture service. It reads whichever
 * adapted chat app is in the foreground, detects a new incoming message from the
 * other person, runs Jev analysis off the main thread, and drives the floating
 * overlay.
 *
 * Per-app node rules live in [ChatAppAdapter] implementations; everything here
 * is app-agnostic.
 *
 * It never sends a message. The only write action is ACTION_SET_TEXT (or a
 * clipboard PASTE fallback) to fill the chat input box when the user taps
 * "填入"; the user still presses send.
 */
open class ChatCaptureService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2)

    /** Judge/reply HTTP runs here under a hard watchdog (see [withHardTimeout]).
     *  Cached so an abandoned request — interrupts do not break a wedged socket
     *  read — never blocks the next round's threads. */
    private val analysisPool = Executors.newCachedThreadPool { r ->
        Thread(r, "chatbot-http").apply { isDaemon = true }
    }

    /**
     * Run [body] on [analysisPool] but never wait longer than [ms].
     *
     * HttpURLConnection bounds connect/read per attempt yet NOT DNS resolution
     * (and some OEM stacks stall connects beyond both), so one wedged request
     * used to hold its round's callback forever: the panel stayed on 生成中 and
     * the round's [analyzing] flag never dropped, silently discarding every
     * later analysis. Past the ceiling we abandon the attempt and surface a
     * plain, retryable error instead.
     */
    private fun <T> withHardTimeout(ms: Long, what: String, body: () -> T): T {
        val f = analysisPool.submit(Callable { body() })
        return try {
            f.get(ms, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            f.cancel(true)
            throw java.io.IOException("$what 超时（${ms / 1000}秒），请检查网络后重试")
        }
    }

    /** Adapted chat apps, keyed by package name. Apps in [BLOCKED_PKGS] are
     *  never read at all (see [maybeCapture] / [onAccessibilityEvent]). */
    private val adapters = listOf(QQAdapter(), XAdapter(), FeishuAdapter(), WhatsAppAdapter()).associateBy { it.pkg }

    /** Submit to the worker, ignoring rejection after the service is torn down
     *  (a stale overlay callback must never crash the process). */
    private fun submit(task: () -> Unit) {
        try { worker.execute(task) } catch (_: RejectedExecutionException) { }
    }
    private lateinit var prefs: Prefs
    private var overlay: OverlayController? = null

    /** 直填模式下有一轮分析在飞：期间再点球只提示，不重复烧 token。 */
    private var quickAnalysisPending = false
    /** 这一轮直填是什么时候开始的（[SystemClock.elapsedRealtime]）：只用来判「卡住了没有」。 */
    private var quickRoundAt = 0L
    /** 最近一次认出来的会话标题，暂时读不到时用来保住卡片内容。 */
    private var lastKnownTitle: String? = null
    /** 读不到聊天页的重试计数：Compose 页面经常晚一两帧才有输入框。 */
    private var unreadableAttempts = 0
    private val unreadableRetry = Runnable { maybeCapture() }
    /** 白名单提示的节流，避免每条事件都弹一次 toast。 */
    private var whitelistNoticeShown = false

    /** 当前是不是「一键直填」模式。 */
    private val quickMode: Boolean
        get() = prefs.replyMode == Prefs.REPLY_MODE_QUICK

    private var lastSignature: String = ""
    private var activePkg: String? = null
    private var analyzing = false
    /** A "换一组" redraft is in flight (candidates only; the judgment stays). */
    private var regenerating = false
    /** 每轮分析一个号：旧轮迟到的收尾不能动新轮的 analyzing 旗子。 */
    private var roundSeq = 0
    private val session = ConversationSession()
    /** Tells new incoming messages apart from scrolling through history. */
    private val gate = NewMessageGate()
    /** The snapshot and knowledge context of the last analysis, reused by "换一组". */
    private var lastAnalyzed: ChatSnapshot? = null
    private var lastCtx: com.aron.chatbot.core.kb.ChatContext? = null
    private val analysisTasks = ArrayList<Future<*>>()
    private var destroyed = false
    private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "enabled" || key == "whitelist") {
            main.post {
                leaveConversation()
                overlay?.hide()
            }
        }
        // 切换填入方式：立刻按新方式收拾界面，不用等下一次事件。
        // 直填模式只留球：卡片收成球，球上进度字样清掉。
        if (key == Prefs.KEY_REPLY_MODE) {
            main.post {
                QuickFillSession.clear()
                syncBubble(activeRoot()?.packageName?.toString())
                if (quickMode) {
                    overlay?.showIdle(null)
                    overlay?.setBubbleLabel(null)
                }
            }
        }
    }

    /** Invalidate callbacks before cancelling workers; interruption alone is not a guard. */
    private fun cancelAnalysis() {
        session.invalidate()
        main.removeCallbacks(debounce)
        pendingSnapshot = null
        analyzing = false
        regenerating = false
        // 一轮没了，「直填分析中」的旗子必须一起放下：漏放的后果是球永远
        // 回应「正在分析，稍等一下」，看起来就是蓝球点了没反应（v1.1 真机）。
        quickAnalysisPending = false
        analysisTasks.forEach { it.cancel(true) }
        analysisTasks.clear()
        overlay?.resetForNewConversation()
    }

    /** Drop the round in flight (its result would be stale) but keep what the card shows. */
    private fun cancelInFlight() {
        session.invalidate()
        main.removeCallbacks(debounce)
        analyzing = false
        regenerating = false
        quickAnalysisPending = false
        analysisTasks.forEach { it.cancel(true) }
        analysisTasks.clear()
    }

    private fun observeTarget(target: ConversationSession.Target?) {
        if (session.observe(target)) {
            cancelAnalysis()
            currentSnapshot = null
            activePkg = null
            lastSignature = ""
            lastOcrSignature = ""
            gate.reset()
            lastAnalyzed = null
            lastCtx = null
        }
    }

    private fun leaveConversation() {
        observeTarget(null)
        cancelAnalysis()
        currentSnapshot = null
    }

    /**
     * 真正的「前台应用」根节点。
     *
     * rootInActiveWindow 在键盘弹出时可能落在输入法窗口上（部分输入法/机型），
     * 于是 targetFor 把输入法当前台，判定「离开了会话」——本轮分析被作废、
     * 点球永远得不到回音，看起来就是蓝球点了没反应。这里发现活动窗口是
     * 输入法时，换回窗口列表里真正的应用窗口。
     */
    private fun activeRoot(): AccessibilityNodeInfo? {
        val raw = rootInActiveWindow ?: return null
        val wins = windows ?: return raw
        val ime = wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (ime != null && raw.windowId == ime.id) {
            val app = wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (app != null) return app.root
        }
        return raw
    }

    /**
     * 键盘顶边在屏幕上的 y；键盘没出来返回 null。
     *
     * 球是悬浮窗，键盘是另一个窗口，键盘一出来就把屏幕下半截的触摸全吃掉：
     * 球停在那片区域时看着还在，点下去却全落在键盘上——这就是「有时候点不了」
     * 里最常见的一种。拿到这条界线，球会自己挪到键盘上面去。
     */
    private fun imeTopPx(): Int? {
        val wins = windows ?: return null
        val ime = wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        val b = Rect()
        return runCatching { ime.getBoundsInScreen(b) }.getOrNull()
            ?.let { if (b.height() > 0) b.top else null }
    }

    /** 前台是不是推特。键盘抢走 root 时退回上一次抓到的包名。 */
    private fun looksLikeX(): Boolean =
        (activeRoot()?.packageName?.toString() ?: activePkg ?: foregroundPkg) == X_PKG

    /** Read the live target, never the previous chat's cached/stabilized title. */
    private fun targetFor(root: AccessibilityNodeInfo): ConversationSession.Target? {
        val pkg = root.packageName?.toString() ?: return null
        if (isBlocked(pkg) || pkg == packageName || pkg == "com.android.systemui" ||
            pkg.contains("launcher", true) || pkg == "com.miui.home") return null
        val adapter = adapters[pkg]
        var messagesSignature: String? = null
        var pageKey: String? = null
        val title = if (adapter != null) {
            val snapshot = adapter.extract(root, resources) ?: return null
            messagesSignature = snapshot.takeIf { it.messages.isNotEmpty() }?.signature()
            // 推特认页靠这个：同一个 Activity 里换了一条帖子，标题可能完全一样。
            pageKey = xPageKey(pkg, snapshot)
            // A loading/unknown title cannot prove which conversation is open —
            // unless the SAME app+window already has a known one: animated
            // headers swap in skeleton/transient titles for a beat (#68), and
            // unbinding the session there killed in-flight analyses. Keep the
            // previously verified title (and page key) instead.
            val fresh = snapshot.title?.takeUnless { isTransientTitle(it) }
            if (fresh != null) fresh
            else {
                val known = session.target
                if (known != null && known.pkg == pkg && known.windowId == root.windowId &&
                    !known.title.isNullOrBlank()) {
                    pageKey = known.pageKey
                    known.title
                } else return null
            }
        } else {
            findTitleInActionBar(root, Int.MAX_VALUE, resources.displayMetrics.widthPixels,
                resources, 0.15, 0.85)
        }
        return ConversationSession.Target(pkg, root.windowId, title, messagesSignature, pageKey)
    }

    private fun isCurrent(token: ConversationSession.Token): Boolean {
        if (destroyed || !prefs.enabled || !session.accepts(token)) return false
        val live = activeRoot()?.let { targetFor(it) }
        // A null re-extract is a transient accessibility glitch (list animation,
        // node cache miss), NOT proof the chat was left — hiding there killed
        // freshly rendered candidates (seen on QQ). Identity checks apply
        // only when we actually got a reading.
        if (live != null && (!live.sameConversation(token.target) ||
            !prefs.isAllowed(currentSnapshot?.title ?: live.title, currentSnapshot?.titleAlias))) {
            leaveConversation()
            // 推特直填只有这一颗球：页面换了也不能把球收走，否则用户没东西可点，
            // 只能退出重进。球留着，标成「认得出」，下次点按新页面重新写。
            if (quickMode && live.pkg == X_PKG) overlay?.showIdle(null) else overlay?.hide()
            return false
        }
        return true
    }

    /** Only called on the main thread, including the context-completion callback. */
    private fun submitAnalysis(task: () -> Unit) {
        try { analysisTasks.add(worker.submit(task)) } catch (_: RejectedExecutionException) { }
    }

    private val debounce = Runnable { runAnalysis() }
    private var pendingSnapshot: ChatSnapshot? = null

    /**
     * #18: WINDOW_STATE_CHANGED blips — the notification shade, a permission
     * dialog, a split-screen handle — are transient, but the drop branch below
     * used to tear the bubble down the instant one arrived, and an open panel
     * was lost mid-read. Hide only if the screen is STILL a drop-zone after a
     * short grace period; any chat-app event in between cancels the hide.
     */
    private val confirmAwayHide = Runnable {
        val fg = activeRoot()?.packageName?.toString()
        val stillAway = fg == null || fg == packageName ||
            fg.contains("launcher", ignoreCase = true) ||
            fg == "com.miui.home" || fg == "com.android.systemui"
        if (stillAway) overlay?.hide()
    }
    @Volatile private var currentSnapshot: ChatSnapshot? = null
    private var foregroundPkg: String? = null

    // ---- OCR path (B stage). Everything here runs on the main thread: the
    // screenshot callback and the ML Kit callback are both posted back to it.
    private val screenCapture by lazy {
        ScreenCapture(this,
            hideOverlay = { overlay?.setHiddenForShot(true) },
            restoreOverlay = { overlay?.setHiddenForShot(false) })
    }
    private val ocr = MlKitOcr()
    private var ocrBusy = false

    /** What the screen looked like the last time we fired an automatic shot.
     *  See [ocrSignature]: this is the brake on the OCR path. */
    private var lastOcrSignature: String = ""

    /** Whether the "not supported" notice has been shown for the current visit
     *  to a blocked app. Reset whenever another foreground is seen, so it
     *  re-appears next visit but does not re-pop on every event. */
    private var blockedNoticeShown = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs(this)
        getSharedPreferences(Prefs.PREFS_MAIN, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(preferencesListener)
        overlay = OverlayController(this)
        // 只有一颗球了：绿球（一键直填）已停用，直填模式也走这颗球，见 quickTap()
        // 手动点面板：认得出就分析，认不出就把原因说清楚（不再静默短路）。
        overlay?.onManualAnalyze = { onBubbleTap() }
        overlay?.onRegenerate = { regenerateReplies() }
        // 直填模式下唯一会再请求一次模型的动作：长按球 → 换一条。（见 quickTap）
        overlay?.onRedraft = { redraftQuick() }
        overlay?.canRedraft = { quickMode && looksLikeX() }
        // 面板 40 秒放弃一轮时把「分析中」的旗子一起放下，否则卡片/球看着
        // 能点，点了却因 analyzing 卡在 true 而永远没反应。
        overlay?.onGiveUp = {
            analyzing = false
            quickAnalysisPending = false
        }
        // Bubble menu: file the open conversation as a knowledge-base contact.
        // Contacts are never created automatically — this is the one-tap way in.
        overlay?.onSaveContact = {
            val title = currentSnapshot?.title
            val pkg = activePkg ?: foregroundPkg ?: ""
            when {
                title.isNullOrBlank() -> overlay?.toast("当前会话没有标题，存不了")
                isTransientTitle(title) -> overlay?.toast("当前会话标题还没加载出来，稍后再试")
                else -> submit {
                    val msg = try {
                        KbStore.get(this).saveOrMergeContact(title, pkg)
                    } catch (e: Exception) { "保存失败：${e.javaClass.simpleName}" }
                    main.post { overlay?.toast(msg) }
                }
            }
        }
        // Bubble menu: one manual screenshot + OCR, for any app at all.
        overlay?.onOcrCapture = { ocrCaptureManual() }
        // Keep the process at foreground importance so MIUI does not freeze us.
        runCatching { KeepAliveService.start(this) }
        // Load the bundled OCR model now, off the main thread: the first
        // recognize() otherwise pays for it inside the screenshot callback.
        submit { MlKitOcr.warmUp() }
        // HyperOS may kill and restart us. On (re)connect, proactively re-show the
        // bubble for whatever chat is already open, so it comes back on its own
        // instead of waiting for the user to scroll.
        main.postDelayed({ if (prefs.enabled) runCatching { maybeCapture() } }, 900)
        Log.i(TAG, "capture service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!prefs.enabled) { leaveConversation(); overlay?.hide(); return }

        val type = event.eventType
        // #18-4: our own overlay redraws ("generating…" → judgment → candidates)
        // emit WINDOW_CONTENT_CHANGED / VIEW_SCROLLED carrying our package name.
        // Reacting to them woke the service in a loop: re-read → re-analyze →
        // redraw → …, which pinned the panel on "generating" forever. Window-state
        // events keep flowing: the fg == packageName branch above still hides the
        // bubble inside our own settings screens.
        if (event.packageName?.toString() == packageName &&
            (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
             type == AccessibilityEvent.TYPE_VIEW_SCROLLED)) return
        // Decide "did we leave the chat app" from the REAL active window, not the
        // event's package. The event package can be an IME (e.g. com.tencent.wetype)
        // or the status bar while the chat app is still foreground — keying off it
        // made the bubble flicker (hide → re-show → hide…). rootInActiveWindow
        // itself can ALSO land on the IME when the keyboard opens (v1.2 real
        // device), so activeRoot() swaps back to the application window there.
        //
        // An app with no adapter is NOT a reason to take the bubble away: the only
        // way into DingTalk / Telegram / anything else is the bubble menu's
        // "截屏识别一次", and a bubble that is gone cannot be tapped. So we park
        // the idle bubble there instead — still no automatic capture, no analysis.
        // The bubble does come off for places where it would only be in the way:
        // our own settings screens, the launcher, and the system UI.
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // 用 activeRoot() 判前台：输入法窗口弹出/收起也会发这个事件，
            // 拿 rootInActiveWindow 的包名会把输入法当前台、误判离开会话。
            val fg = activeRoot()?.packageName?.toString()
            // 直填球跟着前台走（离开推特就收走）
            syncBubble(fg)
            overlay?.setBottomLimit(imeTopPx())
            // Blocked apps: never read/screenshot/OCR/fill there, only show the
            // one-time "not supported" notice and stop. Checked before the
            // generic no-adapter branch.
            if (isBlocked(fg)) { foregroundPkg = fg; showBlocked(auto = true); return }
            if (fg != null && fg !in adapters) {
                val target = activeRoot()?.let { targetFor(it) }
                if (session.target != target) leaveConversation()
                foregroundPkg = fg
                blockedNoticeShown = false // left a blocked app → allow the notice again next visit
                val drop = fg == packageName ||
                    fg.contains("launcher", ignoreCase = true) ||
                    fg == "com.miui.home" ||
                    fg == "com.android.systemui"
                if (drop) {
                    // Grace period instead of an instant tear-down (see [confirmAwayHide]).
                    main.removeCallbacks(confirmAwayHide)
                    main.postDelayed(confirmAwayHide, FOREGROUND_CONFIRM_MS)
                } else {
                    main.removeCallbacks(confirmAwayHide)
                    // 未适配的应用：球留着（菜单还能进「截屏识别一次」），标成认不出
                    markReadable(false, currentUnreadableReason())
                    overlay?.showIdle(null)
                }
                return
            }
        }

        when (type) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> maybeCapture()
        }
    }

    private fun maybeCapture() {
        // The chat app is back (or never left): a pending hide confirmation is moot.
        main.removeCallbacks(confirmAwayHide)
        val root = activeRoot() ?: run { leaveConversation(); overlay?.hide(); return }
        val pkg = root.packageName?.toString()
        // 唯一那颗球跟着前台走：可用的第三方应用上都摆着，桌面/自己/屏蔽应用上不摆
        syncBubble(pkg)
        // 键盘弹出来会把球压在下面，那一片的触摸都归键盘，球就点不动了。
        overlay?.setBottomLimit(imeTopPx())
        // Blocked apps — no tree read, no screenshot, no OCR, no fill. A
        // content-changed / scrolled event there only re-shows the one-time
        // notice (deduped); it must never reach an adapter or the OCR path.
        if (isBlocked(pkg)) { showBlocked(auto = true); return }
        blockedNoticeShown = false // any other foreground → allow the notice again next visit
        // Apps with no adapter are never handled automatically (v1.3 revision):
        // the only way in for them is the bubble menu's "截屏识别一次".
        val adapter = adapters[pkg] ?: run {
            if (session.target != null && session.target != targetFor(root)) leaveConversation()
            markReadable(false, currentUnreadableReason())
            return
        }
        // Outside a chat window (the conversation list, a profile, settings…) the
        // adapter returns null. That is NOT a reason to show nothing: an adapted
        // app must behave at least as well as an unadapted one, which parks an idle
        // bubble so the menu stays reachable. Without this, opening QQ / Feishu on
        // their list screen produced no bubble at all.
        val rawSnapshot = adapter.extract(root, resources)
        if (rawSnapshot == null) { retryWhenUnreadable(); return }
        val target = targetFor(root)
        if (target == null) { retryWhenUnreadable(); return }
        unreadableAttempts = 0
        main.removeCallbacks(unreadableRetry)
        main.removeCallbacks(confirmLeave)
        observeTarget(target)
        overlay?.setApp(pkg)
        // 认出来了：球保持蓝色
        markReadable(true)
        // Use only this window's title; never inherit another conversation's title.
        // withSource 打上来源 App：推特/其他 App 的提示词分流全靠这个标记，
        // 连 pendingSnapshot（真正进分析的那份）也必须带着它。
        val snapshot = rawSnapshot.withSource(pkg)
        if (!snapshot.title.isNullOrBlank()) lastKnownTitle = snapshot.title
        // 推特主页 / 列表页：这一屏是认得出的，但这里没有可回的对象——
        // 回复框在帖子里面。不收球、不分析、不 OCR、不查白名单（标题是「主页」），
        // 点球时给一句「点进帖子再回」，而不是报「读不到内容」。
        if (snapshot.kind == ChatKind.FEED) {
            currentSnapshot = snapshot
            QuickFillSession.clear()
            markReadable(true)
            overlay?.showIdle(null)
            return
        }
        if (!prefs.isAllowed(snapshot.title, snapshot.titleAlias)) {
            // 以前这里是静默 hide()：面板凭空消失，用户只会以为 App 坏了。
            // 现在球留着并标成认不出，点一下就说清「不在白名单」。
            noWhitelistNotice()
            leaveConversation()
            markReadable(false, "这个会话不在白名单里，去设置里加上它的标题")
            overlay?.showIdle(null)
            return
        }
        // 直填模式：只在推特上生效——不自动分析、不显示卡片，只有用户点球才分析。
        // 其它 App（QQ/飞书/WhatsApp）照旧走卡片那套，两套互不干扰。
        // 注意这里是「卡片收成球」而不是 hide()——hide 会把唯一的球也收走。
        if (quickMode && pkg == X_PKG) {
            currentSnapshot = snapshot.withSource(pkg)
            if (QuickFillSession.size() > 0 &&
                !QuickFillSession.matches(QuickFillSession.signatureOf(snapshot))) {
                // 对方发了新消息 / 换了会话：这一轮的候选作废，别再拿旧回复去套
                QuickFillSession.clear()
                overlay?.setReadState(OverlayController.ReadState.READY)
            }
            overlay?.showIdle(null)
            return
        }
        // In a chat window but the tree holds no text (Feishu draws its bodies)
        // → screenshot + OCR, subject
        // to ScreenCapture's own >=1s throttle and failure backoff.
        if (snapshot.messages.isEmpty()) {
            // In a chat window, but the tree carries no text (Feishu draws its
            // message bodies). Park the bubble BEFORE attempting OCR, so the user
            // still has something to tap when OCR is off, deduped, or comes back
            // empty — previously all three cases left the screen with no bubble.
            if (overlay?.isShowing() != true) overlay?.showIdle(snapshot.title)
            if (prefs.ocrFallback && pkg !in NO_SCREENSHOT_PKGS) {
                // Gate BEFORE the shot, not after the OCR. Feishu's tree is empty
                // on every content-changed event, and a successful shot resets the
                // failure backoff — so without this the caret blinking or an
                // "online" badge flipping keeps a screenshot going out every
                // second forever. The picture can only differ if the bubbles moved
                // or the conversation changed, and that is exactly what the
                // signature measures.
                val sig = ocrSignature(pkg ?: "", snapshot.title, snapshot.bubbleRects)
                if (sig == lastOcrSignature && overlay?.isShowing() == true) return
                if (ocrBusy) return
                lastOcrSignature = sig
                ocrCapture(snapshot.title, snapshot.bubbleRects, pkg ?: "", manual = false)
            }
            return
        }

        // Switching to another adapted app resets the dedupe signature, so two apps
        // whose last few messages happen to match cannot swallow each other.
        if (pkg != activePkg) { activePkg = pkg; lastSignature = "" }

        currentSnapshot = snapshot
        val sig = snapshot.signature()
        val showing = overlay?.isShowing() == true
        // Same content and the card is already up → nothing to do.
        if (sig == lastSignature && showing) return
        lastSignature = sig
        // Scrolling through history changes what is on screen but brings nothing
        // new: keep the card exactly as it is (no clearing, no re-analysis). The
        // same goes for the user's own new message. Only a first look at a chat or
        // a new incoming message goes on to analysis.
        when (gate.observe(snapshot.messages)) {
            NewMessageGate.Verdict.NOTHING_NEW, NewMessageGate.Verdict.NEW_FROM_ME -> {
                overlay?.showIdle(snapshot.title); return
            }
            NewMessageGate.Verdict.FIRST_LOOK, NewMessageGate.Verdict.NEW_FROM_OTHER -> Unit
        }
        Log.d(TAG, "snapshot[$pkg] title=${snapshot.title} n=${snapshot.messages.size} " +
            snapshot.messages.takeLast(6).joinToString(" | ") { "${it.side}:${it.text.length}" }) // sides + lengths only, never content

        // Trigger only when the newest message is from the other person, and only
        // if auto-analyze is on. Otherwise show the idle bubble (tap to analyze).
        if (snapshot.latestFrom != "other" || !prefs.autoAnalyze) {
            overlay?.showIdle(snapshot.title); return
        }

        // A newer message makes any round in flight stale; the card keeps showing
        // the previous result until the new one lands.
        cancelInFlight()
        pendingSnapshot = snapshot
        main.removeCallbacks(debounce)
        main.postDelayed(debounce, 800) // debounce bursts of content-changed events
    }

    /**
     * A chat app's tree can briefly read as "not a chat" while its list re-lays
     * out (QQ while scrolling). Leave the conversation only if it still reads
     * that way after a short grace period; any good read in between cancels it.
     */
    private val confirmLeave = Runnable {
        val root = activeRoot()
        val adapter = root?.packageName?.toString()?.let { adapters[it] }
        val gone = root == null || adapter == null ||
            adapter.extract(root, resources) == null || targetFor(root) == null
        if (gone) {
            leaveConversation()
            markReadable(false, currentUnreadableReason())
            overlay?.showIdle(null)
        }
    }

    private fun scheduleLeave() {
        if (session.target == null) {
            leaveConversation()
            markReadable(false, currentUnreadableReason())
            overlay?.showIdle(null)
            return
        }
        main.removeCallbacks(confirmLeave)
        main.postDelayed(confirmLeave, LEAVE_CONFIRM_MS)
    }

    /**
     * 读不到「这个 App 的聊天页」时别第一帧就判死。推特是 Compose 画的，
     * 键盘收起、转场动画、刚点进私信的那一两帧里输入框可能还不在树里，
     * 一帧就 leaveConversation 会让面板塌成球、而且再也点不动。
     * 这里退让两次（300ms / 600ms）再判定离开。
     */
    private fun retryWhenUnreadable() {
        if (unreadableAttempts < 2) {
            unreadableAttempts++
            main.removeCallbacks(unreadableRetry)
            main.postDelayed(unreadableRetry, if (unreadableAttempts == 1) 300L else 600L)
            return
        }
        unreadableAttempts = 0
        // 判定为认不出：球变灰并在点击时说明原因
        markReadable(false, currentUnreadableReason())
        scheduleLeave()
    }

    /** 认不出时的一句话原因（[explainUnreadable] 的精简版，给球用）。 */
    private fun currentUnreadableReason(): String {
        val root = activeRoot()
        val pkgs = root?.packageName?.toString()
        return when {
            root == null -> "读不到当前窗口，请重新打开聊天界面"
            isBlocked(pkgs) -> "这个应用被主动屏蔽了"
            pkgs == packageName -> "你现在在 App 自己的界面里"
            pkgs !in adapters -> "「${appName(pkgs)}」还没适配，长按球选「截屏识别一次」试试"
            pkgs == X_PKG -> "这一屏读不到内容：帖子页滑回顶部，私信要点进具体对话"
            else -> "这一屏不像聊天窗口，进到具体对话里再点"
        }
    }

    /** 白名单挡掉时说明原因（节流），别让面板静悄悄消失。 */
    private fun noWhitelistNotice() {
        if (whitelistNoticeShown) return
        whitelistNoticeShown = true
        overlay?.toast("当前会话不在白名单里，去设置里把标题加进白名单才能用")
        main.postDelayed({ whitelistNoticeShown = false }, 5000)
    }

    /**
     * 只剩一颗球之后的显隐逻辑。
     *
     * 以前是两颗：蓝球（分析卡片入口）+ 绿球（一键直填），直填模式两颗同时在屏上，
     * 这就是用户看到的「一蓝一绿」。现在统一成一颗，绿球那条路彻底关掉。
     * 球只在「助手开着 + 第三方应用」上摆出来：桌面、系统界面、自己的设置页
     * 交给 [confirmAwayHide] 的宽限期收走，屏蔽应用交给 [showBlocked]，
     * 这里不抢着摆，免得先闪一下再消失。
     */
    private fun syncBubble(pkg: String?) {
        if (!prefs.enabled) { overlay?.hide(); return }
        val drop = pkg == null || isBlocked(pkg) || pkg == packageName ||
            pkg == "com.android.systemui" ||
            pkg.contains("launcher", ignoreCase = true) || pkg == "com.miui.home"
        if (drop) return
        if (overlay?.isShowing() != true) overlay?.showIdle(null)
    }

    /** 球上的状态：认得出就是蓝色，认不出是灰色 ?，点球会说原因。 */
    private fun markReadable(ok: Boolean, reason: String? = null) {
        val ov = overlay ?: return
        ov.setReadState(
            if (ok) OverlayController.ReadState.READY
            else OverlayController.ReadState.no(reason ?: "当前屏幕不是聊天界面，或读不到消息内容")
        )
    }

    /**
     * 一次性说明「为什么现在识别不了」。点灰球时调用。
     * 原因按优先级逐条判断，只回一句最贴切的话。
     */
    private fun explainUnreadable() {
        val root = activeRoot()
        val pkgs = root?.packageName?.toString()
        val why = when {
            !prefs.enabled -> "助手已关闭，去设置里重新打开"
            // 推特直填用不到判断接口，只要回复接口有密钥就算配好了。
            !canDraftReply() -> "还没填接口的密钥，去设置里填"
            root == null -> "读不到当前窗口，请重新打开聊天界面"
            isBlocked(pkgs) -> "这个应用被主动屏蔽了（微信、Soul 不在支持范围）"
            pkgs == packageName || pkgs == "com.android.systemui" ||
                pkgs?.contains("launcher", true) == true ->
                "你现在在桌面或系统界面，请先进到聊天里"
            pkgs !in adapters -> "「${appName(pkgs)}」还没适配，长按球选「截屏识别一次」"
            else -> {
                val adapter = adapters[pkgs]
                val snap = adapter?.extract(root!!, resources)
                when {
                    snap?.kind == ChatKind.FEED -> "这是推特主页，这里不写回复；点进一条帖子再点球"
                    snap == null -> if (pkgs == X_PKG) {
                        "这一屏读不到内容：帖子页把帖子滑回顶部，私信要点进具体对话再点"
                    } else {
                        "这一屏不像聊天窗口（可能是列表页、设置页），请进到具体对话里"
                    }
                    !prefs.isAllowed(snap.title, snap.titleAlias) -> "这个会话不在白名单里，去设置里加上它的标题"
                    snap.messages.isEmpty() -> "在聊天里，但读不到消息文字（可能要开 OCR 兜底）"
                    else -> "刚刚没读到，稍微动一下屏幕再试"
                }
            }
        }
        overlay?.toast(why)
    }

    /** 包名 → 用户认得的名字，说不认识时才不像报错。 */
    private fun appName(pkg: String?): String = when (pkg) {
        "com.tencent.mobileqq" -> "QQ"
        "com.ss.android.lark" -> "飞书"
        "com.twitter.android" -> "推特"
        "com.whatsapp" -> "WhatsApp"
        "com.tencent.mm" -> "微信"
        null -> "这个应用"
        else -> pkg
    }

    /**
     * 就地重抓一次当前窗口，成功就把它当作当前会话。
     * 这是「点了没反应」的解药：以前只有 maybeCapture 有机会刷新 currentSnapshot，
     * 一旦它被清空，手动点击就永远短路。
     */
    private fun captureNow(): ChatSnapshot? {
        val root = activeRoot() ?: return null
        val pkg = root.packageName?.toString() ?: return null
        if (isBlocked(pkg)) return null
        val adapter = adapters[pkg] ?: return null
        val snapshot = adapter.extract(root, resources) ?: return null
        val target = targetFor(root) ?: return null
        observeTarget(target)
        overlay?.setApp(pkg)
        // withSource 是 copy()：必须把打好标的那份返回出去。以前这里返回原始对象，
        // sourcePkg 是 null，下游「是不是推特」全判错——直填变卡片、提示词走聊天
        // 那套、密钥检查也走错分支，推特模式等于整体失效。
        val tagged = snapshot.withSource(pkg)
        currentSnapshot = tagged
        activePkg = pkg
        if (!tagged.title.isNullOrBlank()) lastKnownTitle = tagged.title
        return tagged
    }

    /** 手动入口：先抓，抓不到给人话；抓到就按当前模式走。 */
    private fun analyzeOnDemand(preset: ChatSnapshot? = null) {
        // 每次点击都现抓一次，抓不到再退回缓存：旧快照可能来自上一屏，
        // 点了会拿着别的会话去分析，或者被会话校验静默拦下（点了没反应）。
        val snapshot = preset ?: captureNow() ?: currentSnapshot
        if (snapshot == null) {
            // 认不出的时候不要只丢一句「没认出」——把具体原因说清楚
            markReadable(false, currentUnreadableReason())
            explainUnreadable()
            return
        }
        if (snapshot.kind == ChatKind.FEED) { notifyFeedPage(); return }
        markReadable(true)
        if (!prefs.isAllowed(snapshot.title, snapshot.titleAlias)) {
            markReadable(false, "这个会话不在白名单里，去设置里加上它的标题")
            noWhitelistNotice()
            return
        }
        pendingSnapshot = snapshot
        runAnalysis()
    }

    /** 手动点击后正在补读一帧：连点时只算一次，不叠加。 */
    private var tapRetryPending = false

    /**
     * 点球。先按这一屏抓一次，抓到什么就按什么走：推特直填，其它开分析卡片。
     *
     * 以前这里用 activeRoot() 的包名判断走哪条路，而键盘弹出时它可能落到输入法
     * 窗口上（windows 列表偶尔拿不到应用窗口），于是点球被当成「别的 App」，
     * 既没填也没卡片——用户看到的就是「有时候点不了」。
     * 现在判断依据是抓到的那一屏本身，跟前台窗口是谁无关。
     */
    private fun onBubbleTap() {
        val snapshot = captureNow() ?: currentSnapshot
        if (snapshot != null) { dispatchTap(snapshot); return }
        if (tapRetryPending) return
        // 刚切页的那一两帧里节点树常常还没铺好，读一次是空的。
        // 手动点击不该像自动路径那样立刻报「认不出」，补读一次再说。
        tapRetryPending = true
        main.postDelayed({
            tapRetryPending = false
            dispatchTap(captureNow() ?: currentSnapshot)
        }, 260)
    }

    private fun dispatchTap(snapshot: ChatSnapshot?) {
        // 主页 / 列表页：认得出，但没有可回的对象。写回复要进帖子，那里才有回复框。
        // 这里既不请求模型，也不要退成「读不到内容」——直接指路。
        if (snapshot?.kind == ChatKind.FEED) { notifyFeedPage(); return }
        if (quickMode && snapshot?.isFromX == true) quickTap(snapshot) else analyzeOnDemand(snapshot)
    }

    /** 主页 / 列表页点球（或点了菜单里的分析）：一句话说清往哪走，不请求模型。 */
    private fun notifyFeedPage() {
        markReadable(true)
        overlay?.toast("这是推特主页，这里不写回复；点进一条帖子再点球")
    }

    /**
     * 直填球被点。三条规则（只推特）：
     * 1. 这一屏已经有候选 → 直接填下一条，不再请求模型；
     * 2. 帖子页只有一条 → 再点填回同一条，不会为了「换一条」再打一次接口；
     *   真要换，长按球选「换一条回复」；
     * 3. 换了页面 / 第一次点 → 才发一次请求，回来直接填。
     */
    private fun quickTap(snapshotIn: ChatSnapshot?) {
        if (!prefs.enabled) { overlay?.toast("助手已关闭"); return }
        if (quickBusy()) { overlay?.toast("正在分析，稍等一下"); return }
        // 推特直填只走回复接口，判断那一路的密钥没填也该能用。
        if (!canDraftReply()) { overlay?.toast("还没填回复接口的密钥，去设置里填"); return }
        val snapshot = snapshotIn ?: captureNow()
        if (snapshot == null) {
            // 认不出：球标灰，再把原因说清楚（和卡片模式点灰球同一套话）
            markReadable(false, currentUnreadableReason())
            explainUnreadable()
            return
        }
        if (snapshot.kind == ChatKind.FEED) { notifyFeedPage(); return }
        if (!prefs.isAllowed(snapshot.title, snapshot.titleAlias)) {
            markReadable(false, "这个会话不在白名单里，去设置里加上它的标题")
            noWhitelistNotice()
            return
        }
        markReadable(true)
        val sig = QuickFillSession.signatureOf(snapshot)
        if (QuickFillSession.matches(sig)) {
            val token = session.token()
            if (token == null) { overlay?.toast("会话状态丢了，再点一次试试"); return }
            val next = QuickFillSession.next() ?: return
            val (text, i, total) = next
            // 输入框里已经是这一条：不再写一遍，也不去请求模型。
            if (inputFor(token)?.text?.toString() == text) {
                overlay?.toast(
                    if (total <= 1) "输入框里已经是这条了，长按球可以换一条"
                    else "已经是第 $i/$total 条了，再点换下一条"
                )
                return
            }
            overlay?.setBubbleLabel(label(i, total))
            fillInput(
                token, text,
                if (total <= 1) "已填入，发送是你点" else "已填入第 $i/$total 条，发送还是你点"
            )
            return
        }
        // 这一屏还没有候选（第一次点，或者刚换了一页）：发一次请求，回来直接填。
        // 期间别让用户连点烧 token。
        QuickFillSession.clear()
        pendingSnapshot = snapshot
        quickAnalysisPending = true
        quickRoundAt = SystemClock.elapsedRealtime()
        runAnalysis(quick = sig)
    }

    /**
     * 长按球菜单的「换一条回复」和球旁的「↻」小钮都走这里。同一个页面重写一条，
     * 旧的那条作为「别重复」的参考。
     *
     * 这是推特直填里会为「同一页」再请求一次模型的动作：点球本身永远不重写，
     * 所以模型不会自己一直写下去，想换一条得用户主动点。
     */
    private fun redraftQuick() {
        if (!prefs.enabled) { overlay?.toast("助手已关闭"); return }
        if (!quickMode) { overlay?.toast("先在设置里切到「一键直填」再用"); return }
        if (quickBusy()) { overlay?.toast("正在分析，稍等一下"); return }
        if (!canDraftReply()) { overlay?.toast("还没填回复接口的密钥，去设置里填"); return }
        val snapshot = captureNow()
        if (snapshot == null) {
            markReadable(false, currentUnreadableReason())
            explainUnreadable()
            return
        }
        if (!snapshot.isFromX) { overlay?.toast("换一条只在推特上生效"); return }
        // 主页没有回复对象，「换一条」在这里没有意义——指回帖子页去。
        if (snapshot.kind == ChatKind.FEED) { notifyFeedPage(); return }
        val avoid = QuickFillSession.all()
        QuickFillSession.clear()
        pendingSnapshot = snapshot
        quickAnalysisPending = true
        quickRoundAt = SystemClock.elapsedRealtime()
        runAnalysis(quick = QuickFillSession.signatureOf(snapshot), avoid = avoid)
    }

    /**
     * 有一轮在飞，而且没卡住。超过 [QUICK_STUCK_MS] 就自己把旗子放下——
     * 旗子漏放的后果是球永远回「正在分析，稍等一下」，看起来就是点了没反应。
     */
    private fun quickBusy(): Boolean {
        if (!analyzing && !quickAnalysisPending) return false
        val age = SystemClock.elapsedRealtime() - quickRoundAt
        if (age < QUICK_STUCK_MS) return true
        Log.w(TAG, "quick round stuck ${age}ms, releasing flags")
        analyzing = false
        quickAnalysisPending = false
        analysisTasks.forEach { it.cancel(true) }
        analysisTasks.clear()
        return false
    }

    /** 回复接口配了就能写（判断接口是卡片那一路的，直填用不到）。 */
    private fun canDraftReply(): Boolean = prefs.effectiveReplyKey().isNotBlank()

    /** 球上的极简状态：`①/③`；只有一条时不占地方，回到 CB。 */
    private fun label(i: Int, total: Int): String? = if (total <= 1) null else "$i/$total"

    /** 直填模式分析完成：把候选存成这一轮，直接把第 1 条填进去。 */
    private fun quickFillStart(
        token: ConversationSession.Token,
        ranked: List<RankedReply>,
        error: String?,
        sig: String
    ) {
        quickAnalysisPending = false
        quickRoundAt = 0L
        if (error != null || ranked.isEmpty()) {
            // 没烧出候选：进度字样清掉，球回到认得出的蓝色
            overlay?.setReadState(OverlayController.ReadState.READY)
            overlay?.toast(error ?: "没生成出候选回复")
            return
        }
        QuickFillSession.reset(sig, ranked.map { it.text })
        val next = QuickFillSession.next() ?: return
        val (text, i, total) = next
        overlay?.setBubbleLabel(label(i, total))
        fillInput(
            token, text,
            if (total <= 1) "已填入，发送是你点；要换一条点球旁的 ↻"
            else "已填入第 $i/$total 条，发送还是你点"
        )
    }

    /** "换一组" / 重试: redraft the candidates only; the judgment on the card stays. */
    private fun regenerateReplies() {
        if (analyzing || regenerating || destroyed || !prefs.enabled) return
        val snapshot = lastAnalyzed ?: currentSnapshot ?: return
        val token = session.token() ?: return
        if (!isCurrent(token)) return
        if (!prefs.hasKey()) { overlay?.showError("未设置判断接口密钥，去设置里填"); return }
        regenerating = true
        val avoid = overlay?.currentReplyTexts().orEmpty()
        overlay?.beginRegenerate()
        val client = JevClient(prefs)
        val rel = prefs.relationship
        val ctx = lastCtx
        // 帖子页只有一条，重生成也还是一条。
        val count = if (snapshot.kind == ChatKind.POST) 1 else prefs.candidateCount
        submitAnalysis {
            var replyError: String? = null
            val ranked = try {
                withHardTimeout(REPLY_TIMEOUT_MS, "回复接口") {
                    client.draftAndRank(snapshot, rel, ctx, count, avoid)
                }
            } catch (e: Exception) {
                replyError = replyErrorText(e)
                Log.w(TAG, "redraft failed: $replyError")
                emptyList()
            }
            main.post {
                regenerating = false
                if (isCurrent(token)) overlay?.showReplies(ranked, replyError) { text -> fillInput(token, text) }
            }
        }
    }

    private fun replyErrorText(e: Exception): String {
        val m = e.message ?: e.javaClass.simpleName
        return if (m.contains("超时")) "生成超时" else m
    }

    private fun isBlocked(pkg: String?): Boolean = pkg != null && pkg in BLOCKED_PKGS

    /**
     * Foreground is a blocked app: no node-tree read, no screenshot, no OCR, no
     * fill. We only surface a one-time "not supported" notice. [auto] events
     * (accessibility callbacks) show it once per visit — [blockedNoticeShown]
     * dedupes them; a manual bubble tap ([auto] = false) always shows it. Never
     * gated by the user's whitelist (it is an info notice, not a read).
     */
    private fun showBlocked(auto: Boolean) {
        leaveConversation()
        if (auto && blockedNoticeShown) return
        blockedNoticeShown = true
        // No popup panel there — take the overlay off entirely and show the
        // reason once as a small transient toast.
        overlay?.hide()
        overlay?.toast(BLOCKED_MSG)
    }

    /** A placeholder title an app shows only for a moment (e.g. X's "连接中…"
     *  right after opening a DM thread) — never a real conversation title.
     *  Blank/null counts too, so a caller can always fall back the same way. */
    private fun isTransientTitle(t: String?): Boolean {
        val trimmed = t?.trim()?.removeSuffix("…")?.removeSuffix("...")?.trim()
        if (trimmed.isNullOrEmpty()) return true
        val lower = trimmed.lowercase()
        return TRANSIENT_TITLE_WORDS.any { lower.contains(it.lowercase()) }
    }

    /**
     * [quick] 非空 = 「一键直填」那一套发起的分析：不碰卡片、不弹候选，
     * 写好一条直接填（见 [quickFillStart]）。null = 原来的卡片流程。
     *
     * 推特直填只打一次接口：判断/排序那一轮是给卡片用的，直填既不显示卡片、
     * 帖子页也只有一条候选，多打一次只是多花钱、多一次超时提示。
     * [avoid] 只在「换一条回复」时带一条，防止换出来还是同一句。
     */
    private fun runAnalysis(quick: String? = null, avoid: List<String> = emptyList()) {
        val snapshot = pendingSnapshot ?: return
        if (analyzing || destroyed || !prefs.enabled) {
            // A lost round used to strand analyzing=true here forever, with
            // nothing in logcat saying why updates stopped — never again.
            if (analyzing) Log.w(TAG, "round skipped: previous round still in flight")
            quickAnalysisPending = false
            return
        }
        val fromX = snapshot.isFromX
        val quickX = quick != null && fromX
        val previous = session.token() ?: run {
            quickAnalysisPending = false
            if (quick == null) overlay?.showError("会话状态丢了，再点一次试试")
            else overlay?.toast("会话状态丢了，再点一次试试")
            return
        }
        if (!isCurrent(previous)) {
            quickAnalysisPending = false
            if (quick == null) overlay?.showError("页面刚换过，再点一次试试")
            else overlay?.toast("页面刚换过，再点一次试试")
            return
        }
        if (!(if (quickX) canDraftReply() else prefs.hasKey())) {
            quickAnalysisPending = false
            if (quick == null) overlay?.showError("未设置判断接口密钥，去设置里填")
            else overlay?.toast("还没填接口的密钥，去设置里填")
            return
        }
        val token = session.begin() ?: run { quickAnalysisPending = false; return }
        analyzing = true
        if (quickRoundAt == 0L) quickRoundAt = SystemClock.elapsedRealtime()
        val round = ++roundSeq
        if (quick == null) {
            overlay?.beginRound()
            overlay?.setNote(snapshot.note)
        }
        val count = if (snapshot.kind == ChatKind.POST) 1 else prefs.candidateCount
        val client = JevClient(prefs)
        val rel = prefs.relationship
        submitAnalysis {
            // 知识库组装也压一个上限：它卡死的话整轮永远不会结束，
            // 球就一直「正在分析」。
            //
            // 推特一律不拼知识库：帖子互不相干，私信也只是当场这一屏的内容，
            // 没有「记住上一次」这回事；而且它会把这一屏写进历史，
            // 下一轮回复就跟着上一轮走——那正是「回复是连续的」的来源。
            val ctx = if (fromX || snapshot.kind == ChatKind.POST) null else try {
                withHardTimeout(CTX_TIMEOUT_MS, "知识库上下文") {
                    ContextBuilder.build(this, snapshot, token.target.pkg, prefs)
                }
            } catch (e: Exception) {
                Log.w(TAG, "context build failed: ${e.javaClass.simpleName}"); null
            }
            main.post {
                if (!isCurrent(token)) {
                    // 本轮作废也要把「直填分析中」的旗子放下，否则球永远
                    // 回应「正在分析，稍等一下」——蓝球点了没反应的元凶之一。
                    quickAnalysisPending = false
                    return@post
                }
                lastAnalyzed = snapshot
                lastCtx = ctx
                if (quick == null) overlay?.setContextInfo(ctx?.notes?.size ?: 0, ctx?.history?.size ?: 0)
                // 推特直填没有判断这一路：只等回复那一份回来。
                var remaining = if (quickX) 1 else 2
                fun completed() {
                    remaining--
                    // 只有「当前这轮」的收尾才能放旗子：旧轮迟到的 completed
                    // 把新轮的 analyzing 清掉，会让用户在一轮中间又起一轮。
                    if (remaining == 0 && round == roundSeq) {
                        analyzing = false
                        analysisTasks.clear()
                    }
                }
                if (!quickX) submitAnalysis {
                    val judgment = try {
                        withHardTimeout(JUDGE_TIMEOUT_MS, "判断接口") { client.judge(snapshot, rel, ctx) }
                    } catch (e: Exception) {
                        Log.w(TAG, "judge round failed: ${e.message}")
                        null
                    }
                    main.post {
                        if (isCurrent(token)) {
                            if (quick != null) {
                                // 直填模式下不弹卡片：判断出问题就一句话说清楚，球继续留着
                                when {
                                    judgment == null -> overlay?.toast("判断接口超时，再点一次重试")
                                    judgment.error != null -> overlay?.toast(judgment.error)
                                }
                            } else {
                                when {
                                    judgment == null -> overlay?.showError("判断接口超时，请重试")
                                    judgment.error != null -> overlay?.showError(judgment.error)
                                    else -> overlay?.showJudgment(judgment)
                                }
                            }
                        }
                        // Outside the guard: a stale session must never strand
                        // analyzing=true — that bricked every later round.
                        completed()
                    }
                }
                submitAnalysis {
                    var replyError: String? = null
                    val t0 = SystemClock.elapsedRealtime()
                    val ranked = try {
                        withHardTimeout(REPLY_TIMEOUT_MS, "回复接口") {
                            // 推特直填：不排序（排序要再打一次判断接口）。
                            if (quickX) client.draftOnly(snapshot, rel, null, count, avoid)
                            else client.draftAndRank(snapshot, rel, ctx, count, avoid)
                        }
                    } catch (e: Exception) {
                        replyError = replyErrorText(e)
                        Log.w(TAG, "reply failed after ${SystemClock.elapsedRealtime() - t0}ms: $replyError")
                        emptyList()
                    }
                    if (replyError == null) {
                        Log.i(TAG, "reply ok after ${SystemClock.elapsedRealtime() - t0}ms ranked=${ranked.size}")
                    }
                    main.post {
                        if (isCurrent(token)) {
                            if (quick != null) {
                                // 直填：不弹候选，直接填第 1 条
                                quickFillStart(token, ranked, replyError, quick)
                            } else {
                                overlay?.showReplies(ranked, replyError) { text -> fillInput(token, text) }
                            }
                        } else if (quick != null) {
                            quickAnalysisPending = false
                        }
                        completed() // outside the guard: see the judge round
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ OCR

    /**
     * Bubble menu → "截屏识别一次". Works on ANY app, adapted or not: one whole
     * screen shot, every line OCR'd, lines grouped into pseudo-bubbles by line
     * spacing. Nobody can tell who said what this way, so everything is filed as
     * the other person and the panel says so.
     */
    private fun ocrCaptureManual() {
        val root = activeRoot()
        val pkg = root?.packageName?.toString() ?: foregroundPkg ?: activePkg ?: ""
        // Blocked apps: a manual "截屏识别一次" must NOT take a screenshot there —
        // just show the notice (a manual tap always shows it).
        if (isBlocked(pkg)) { showBlocked(auto = false); return }
        if (pkg in NO_SCREENSHOT_PKGS) { overlay?.showError("这个应用里不使用截屏识别"); return }
        // Top bar text, if this app has one we can read; else the first OCR line.
        val title = root?.let {
            findTitleInActionBar(it, Int.MAX_VALUE, resources.displayMetrics.widthPixels, resources, 0.15, 0.85)
        }
        val target = root?.let { targetFor(it) } ?: run {
            overlay?.toast("无法确认当前会话，请等待标题加载后重试")
            return
        }
        observeTarget(target)
        ocrCapture(title, emptyList(), pkg, manual = true)
    }

    /**
     * What the screen would look like to a camera, as far as the tree can tell.
     *
     * Feishu: the conversation title plus every bubble rectangle and its side —
     * the bubbles move whenever the list scrolls or a message arrives, and stay
     * put when only chrome (caret, presence dot, timestamp) redraws. Apps that
     * give us no rectangles fall back to package + title, which at least stops a
     * burst of events on one screen from becoming a burst of screenshots.
     */
    private fun ocrSignature(pkg: String, title: String?, rects: List<BubbleRect>): String {
        if (rects.isEmpty()) return pkg + "|" + (title ?: "")
        return (title ?: "") + "|" + rects.joinToString(";") { br ->
            val r = br.rect
            "${r.left},${r.top},${r.right},${r.bottom},${br.side}"
        }
    }

    /**
     * Screenshot, then either OCR each known bubble rect (Feishu: the tree knows
     * where the bubbles are and who sent them, just not what they say) or OCR
     * the whole screen (everything else).
     */
    private fun ocrCapture(treeTitle: String?, rects: List<BubbleRect>, pkg: String, manual: Boolean) {
        if (ocrBusy || destroyed || !prefs.enabled) return
        val token = session.token() ?: return
        if (!isCurrent(token)) return
        ocrBusy = true
        screenCapture.capture(shouldCapture = { isCurrent(token) }) { res ->
            if (!isCurrent(token)) {
                if (res is ScreenCapture.Result.Ok) res.bitmap.recycle()
                ocrBusy = false
                return@capture
            }
            when (res) {
                is ScreenCapture.Result.Failed -> {
                    ocrBusy = false
                    Log.i(TAG, "ocr: screenshot failed code=${res.code}")
                    // Nothing was read, so the signature must not claim this
                    // screen is done — the next event may retry, still held
                    // back by ScreenCapture's own throttle and failure backoff.
                    if (!manual) lastOcrSignature = ""
                    // Throttle/interval codes are transient timing, not
                    // something the user can act on — nagging would be constant.
                    val transient = res.code == ScreenCapture.CODE_THROTTLED || res.code == 3
                    if (manual || !transient) overlay?.showError(res.humanMessage)
                }
                is ScreenCapture.Result.Ok -> {
                    ocr.scaleX = res.scaleX; ocr.scaleY = res.scaleY
                    ocr.originX = res.originX; ocr.originY = res.originY
                    if (rects.isNotEmpty() && !manual) {
                        // Re-measure inside the callback. The rects handed in were
                        // read before the 120ms overlay-hide wait and the shot
                        // itself; one scroll tick in between and we would crop the
                        // rows next to the ones in the picture. Fall back to the
                        // old rects only if the tree gives us nothing now.
                        val fresh = activeRoot()?.let { collectFeishuBubbleRects(it, resources) }
                        ocrByRects(res.bitmap, if (fresh.isNullOrEmpty()) rects else fresh, treeTitle, pkg, token)
                    } else ocrWholeScreen(res.bitmap, treeTitle, pkg, manual, token)
                }
            }
        }
    }

    /** One OCR pass per bubble rectangle; each rect becomes exactly one message. */
    private fun ocrByRects(bmp: Bitmap, rects: List<BubbleRect>, title: String?, pkg: String, token: ConversationSession.Token) {
        val sx = ocr.scaleX; val sy = ocr.scaleY
        // Screen -> bitmap: drop the window origin first. A window shot does not
        // start at (0,0) in split screen or when it excludes the status bar.
        val ox = ocr.originX; val oy = ocr.originY
        val out = arrayOfNulls<Msg>(rects.size)
        var remaining = rects.size
        rects.forEachIndexed { i, br ->
            val region = Rect(
                ((br.rect.left - ox) * sx).toInt(), ((br.rect.top - oy) * sy).toInt(),
                ((br.rect.right - ox) * sx).toInt(), ((br.rect.bottom - oy) * sy).toInt())
            ocr.recognize(bmp, region) { lines ->
                val text = cleanBubbleText(lines.joinToString(" ") { it.text })
                if (text.isNotEmpty()) out[i] = Msg(br.side, text)
                remaining--
                if (remaining == 0) {
                    runCatching { bmp.recycle() }
                    finishOcrSnapshot(ChatSnapshot(title, out.filterNotNull()), pkg, manual = false, token = token)
                }
            }
        }
    }

    /** Whole screen minus the top bar and the input area, grouped by line gaps. */
    private fun ocrWholeScreen(bmp: Bitmap, treeTitle: String?, pkg: String, manual: Boolean, token: ConversationSession.Token) {
        val region = Rect(0, (bmp.height * TOP_CROP).toInt(), bmp.width, (bmp.height * BOTTOM_CROP).toInt())
        ocr.recognize(bmp, region) { lines ->
            runCatching { bmp.recycle() }
            val msgs = groupOcrLines(lines)
            val title = treeTitle?.takeIf { it.isNotBlank() }
                ?: lines.firstOrNull()?.text?.trim()?.take(24)
            finishOcrSnapshot(ChatSnapshot(title, msgs, note = OCR_NOTE), pkg, manual, token)
        }
    }

    /**
     * OCR lines → "bubbles": a gap larger than 1.2x the previous line's height
     * starts a new one. Side is unknowable from a flat screen read, so every
     * group is filed as the other person (and [OCR_NOTE] says so on the panel).
     */
    private fun groupOcrLines(lines: List<OcrLine>): List<Msg> {
        val usable = lines
            .filter { it.text.isNotBlank() && !PURE_TIME.matches(it.text.trim()) }
            .sortedBy { it.bounds.top }
        val out = ArrayList<Msg>()
        val buf = StringBuilder()
        var prev: OcrLine? = null
        for (l in usable) {
            val p = prev
            if (p != null) {
                val gap = l.bounds.top - p.bounds.bottom
                val lineHeight = maxOf(p.bounds.height(), 1)
                if (gap > lineHeight * 1.2f) {
                    if (buf.isNotEmpty()) { out.add(Msg("other", buf.toString())); buf.setLength(0) }
                }
            }
            if (buf.isNotEmpty()) buf.append(' ')
            buf.append(l.text.trim())
            prev = l
        }
        if (buf.isNotEmpty()) out.add(Msg("other", buf.toString()))
        return out
    }

    /** Strip the read receipt and the timestamp Feishu glues onto a bubble. */
    private fun cleanBubbleText(raw: String): String {
        var t = raw.trim()
        var changed = true
        while (changed && t.isNotEmpty()) {
            changed = false
            for (tail in arrayOf("已读", "未读")) {
                if (t.endsWith(tail)) { t = t.removeSuffix(tail).trim(); changed = true }
            }
            TAIL_TIME.find(t)?.let { t = t.substring(0, it.range.first).trim(); changed = true }
        }
        return t
    }

    /** Shared tail of both OCR paths: dedupe, then analyze or park the bubble. */
    private fun finishOcrSnapshot(snapshot: ChatSnapshot, pkg: String, manual: Boolean, token: ConversationSession.Token) {
        ocrBusy = false
        if (!isCurrent(token)) return
        // Counts only — OCR'd chat text never goes to logcat.
        Log.i(TAG, "ocr[$pkg] msgs=${snapshot.messages.size} manual=$manual")
        if (snapshot.messages.isEmpty()) {
            if (manual) overlay?.showError("这一屏没认出文字")
            return
        }
        if (!prefs.isAllowed(snapshot.title, snapshot.titleAlias)) {
            leaveConversation()
            markReadable(false, "这个会话不在白名单里，去设置里加上它的标题")
            overlay?.showIdle(null)
            return
        }

        if (pkg.isNotEmpty() && pkg != activePkg) { activePkg = pkg; lastSignature = "" }
        currentSnapshot = snapshot.withSource(pkg)
        overlay?.setApp(pkg.ifEmpty { null })
        val sig = snapshot.signature()
        // Manual taps always re-run; the automatic path dedupes like the tree path.
        if (!manual && sig == lastSignature) {
            if (overlay?.isShowing() != true) overlay?.showIdle(snapshot.title)
            return
        }
        lastSignature = sig
        // Same rule as the tree path: only a first look or a new incoming message
        // starts an automatic round; scrolling keeps the card as it is.
        val verdict = gate.observe(snapshot.messages)
        val fresh = verdict == NewMessageGate.Verdict.FIRST_LOOK || verdict == NewMessageGate.Verdict.NEW_FROM_OTHER
        val auto = fresh && prefs.ocrAutoAnalyze && prefs.autoAnalyze && snapshot.latestFrom == "other"
        if (manual || auto) {
            cancelInFlight()
            // 和树路径同款：进分析的这份也要带来源标记，推特走推特的提示词。
            pendingSnapshot = snapshot.withSource(pkg)
            main.removeCallbacks(debounce)
            runAnalysis()
        } else {
            overlay?.setNote(snapshot.note)
            overlay?.showIdle(snapshot.title)
        }
    }

    /** Resolve only the originating chat's input, never an arbitrary foreground editor. */
    private fun inputFor(token: ConversationSession.Token): AccessibilityNodeInfo? {
        if (!isCurrent(token)) return null
        // 填输入框时键盘往往开着——rootInActiveWindow 可能落在输入法上，
        // 会把「目标输入框不存在」误判成找不到输入框（走了剪贴板兜底）。
        val root = activeRoot() ?: return null
        // 比「是不是同一页」，不是数据类全等：Target 里还挂着消息指纹，
        // 屏幕上多一条消息它就不相等了，输入框明明在也会被判成找不到，
        // 每次都退到剪贴板——看起来就是「点了填不进去」。
        val live = targetFor(root) ?: return null
        if (!live.sameConversation(token.target)) return null
        val input = when (token.target.pkg) {
            "com.tencent.mobileqq" -> root.findAccessibilityNodeInfosByViewId("com.tencent.mobileqq:id/input").firstOrNull()
            "com.ss.android.lark" -> root.findAccessibilityNodeInfosByViewId("com.ss.android.lark:id/kb_rich_text_content").firstOrNull()
            "com.twitter.android" -> findEditable(root)
            else -> null // Unknown apps support explicit clipboard copy, not unverified writes.
        }
        // Re-read the node after SET_TEXT: the accessibility cache may still
        // contain the previous draft even though the write already succeeded.
        input ?: return null
        if (!input.refresh()) return null
        return input.takeIf { it.isVisibleToUser && it.isEnabled && !it.isPassword }
    }

    /**
     * Fill without blocking the main thread; all retries re-resolve the original target.
     *
     * [okMsg] 是成功后的提示。直填模式会带上「第 2/3 条」这种信息，卡片模式用默认那句。
     * 注意 ACTION_SET_TEXT 本身就是整段替换：先清空上一条再写新的，是同一个动作，
     * 不需要额外一次清空（多写一次反而容易把输入框弄没收）。
     */
    private fun fillInput(
        token: ConversationSession.Token,
        text: String,
        okMsg: String = "已填入，确认后自己发送"
    ) {
        fun finish(ok: Boolean) {
            if (!isCurrent(token)) {
                // 没填上而且页面已经换了：说清是页面换了，别让人以为是没点到。
                if (!ok) {
                    overlay?.toast("页面已经换了，这条没有填入")
                    QuickFillSession.clear()
                }
                return
            }
            if (ok) overlay?.toast(okMsg)
            else { copyToClipboard(text); overlay?.toast("已复制，长按输入框粘贴") }
        }
        if (!isCurrent(token)) {
            QuickFillSession.clear()
            overlay?.toast("页面已经换了，再点一次球按当前页面写")
            return
        }
        if (inputFor(token) == null) { finish(false); return }
        GuardedInputWriter(
            resolve = {
                inputFor(token)?.let { node ->
                    object : GuardedInputWriter.Input {
                        override val text: String? get() = node.text?.toString()
                        override fun setText(text: String) = setTextRaw(node, text)
                        override fun focus() { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                        override fun paste() { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
                    }
                }
            },
            later = { delay, action -> main.postDelayed({ action() }, delay) },
            copy = { copyToClipboard(it) },
            complete = { finish(it) }
        ).fill(text)
    }

    private fun setTextRaw(edit: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var guard = 0
        var found: AccessibilityNodeInfo? = null
        while (stack.isNotEmpty() && guard < 5000) {
            guard++
            val node = stack.removeLast()
            if (node.isEditable && node.isVisibleToUser && node.isEnabled && !node.isPassword) {
                if (found != null) return null // Ambiguous editor: clipboard only.
                found = node
            }
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        return if (stack.isEmpty()) found else null
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("chatbot_reply", text))
    }

    override fun onInterrupt() {
        leaveConversation()
        overlay?.hide()
    }

    override fun onDestroy() {
        destroyed = true
        getSharedPreferences(Prefs.PREFS_MAIN, MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(preferencesListener)
        leaveConversation()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
        // Tear the overlay down and cut its callback so a stale button tap can
        // never call back into this dead instance.
        overlay?.onManualAnalyze = null
        overlay?.onSaveContact = null
        overlay?.onOcrCapture = null
        overlay?.onGiveUp = null
        overlay?.onRedraft = null
        overlay?.canRedraft = null
        overlay?.hide()
        overlay = null
        QuickFillSession.clear()
        worker.shutdownNow()
    }

    companion object {
        private const val TAG = "CHATBOT"

        /** 推特包名：「一键直填」只对这一个 App 生效。 */
        private const val X_PKG = X_PACKAGE

        /** 一轮直填最多占着旗子多久。一轮里最慢的接口是 30 秒硬上限，
         *  留出余量后还没收尾，说明这轮已经丢了——旗子自己放下，
         *  否则球永远回「正在分析，稍等一下」，用户以为点不动。 */
        private const val QUICK_STUCK_MS = 45_000L

        /** Hard ceiling on one round's judge/reply HTTP. HttpURLConnection bounds
         *  connect/read per attempt but NOT DNS resolution, so a wedged lookup
         *  could hold a round's callback forever (panel stuck on 生成中, every
         *  later round silently dropped). Deliberately shorter than HttpJson's
         *  own worst retry tail (~165s). 30s each: past that the user would rather
         *  see "生成超时" with a retry than keep waiting. */
        private const val JUDGE_TIMEOUT_MS = 30_000L
        private const val REPLY_TIMEOUT_MS = 30_000L

        /** 知识库组装的上限。正常是本地 SQLite 毫秒级；卡死也要有个头，
         *  否则整轮悬着，球永远「正在分析」。 */
        private const val CTX_TIMEOUT_MS = 15_000L

        /** Grace period before a "not a chat" read really leaves the conversation. */
        private const val LEAVE_CONFIRM_MS = 1200L

        /** Apps that are never read: they protect their content against screen
         *  reading or screenshots, so any capture attempt there is off-limits.
         *  No adapter, no capture, only a one-time "not supported" notice. */
        /** Supported apps that are read through the node tree only and never
         *  screenshotted: no OCR fallback, no manual "截屏识别一次". */
        private val NO_SCREENSHOT_PKGS = setOf(WhatsAppRules.PACKAGE)

        private val BLOCKED_PKGS = setOf("com.tencent.mm", "cn.soulapp.android")

        /** Shown once per visit to a blocked app. Plain words, full-width
         *  punctuation; steers the user to a supported app. */
        private const val BLOCKED_MSG =
            "这个应用暂不支持，请在别的软件上使用"

        /** How long a transient non-chat foreground must persist before the
         *  bubble is taken away (#18). */
        private const val FOREGROUND_CONFIRM_MS = 1500L

        /** Whole-screen OCR keeps the middle: no action bar, no input area. */
        private const val TOP_CROP = 0.12f
        private const val BOTTOM_CROP = 0.84f

        /** Said on the panel whenever a snapshot came from flat-screen OCR. */
        private const val OCR_NOTE = "OCR 未分边，把全部消息当作对方所说"

        private val PURE_TIME = Regex("""\d{1,2}[:：]\d{2}""")
        private val TAIL_TIME = Regex("""\d{1,2}[:：]\d{2}$""")

        /** Transient placeholder titles apps show while a chat page is still
         *  connecting/loading — see [isTransientTitle]. Matched as a substring,
         *  case-insensitive, after trimming a trailing ellipsis. */
        private val TRANSIENT_TITLE_WORDS = listOf(
            "连接中", "正在连接", "未连接", "Connecting",
            "加载中", "Loading", "同步中", "Syncing"
        )
    }
}
