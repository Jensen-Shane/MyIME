package com.liteime.input

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.widget.LinearLayout
import android.widget.Toast
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 「轻输入」IME 服务。
 *
 * Phase 1：外接硬件键盘中文拼音输入。Phase 2.2 起空闲悬浮小标签与输入中候选条彻底分离：
 *  - 空闲：可拖动的悬浮小标签（FloatingCandidateBar）
 *  - 输入中（外接键盘）：候选条独立悬浮窗（CaretCandidateWindow）跟随输入框/组字起点
 *  - 软键盘显示时：候选条嵌入输入视图顶部
 * 候选计算在后台 HandlerThread 上做（带缓存与代次校验），主线程只负责把最新结果渲染出来。
 *
 * Phase 2：大屏软键盘（合并 / 分体，设置里切换，默认合并）。
 */
class LiteImeService : InputMethodService() {

    companion object {
        private const val TAG = "LiteIme"
        private const val PREFS = "liteime"
        private const val KEY_CHINESE = "chinese_mode"
        private const val KEY_SOFT_LAYOUT = "soft_layout"
        private const val KEY_CLIPBOARD_ENABLED = "clipboard_enabled"
        private const val KEY_CHINESE_PUNCT = "chinese_punct"
        private const val KEY_FULL_WIDTH = "full_width"
        private const val LAYOUT_MERGED = "merged"
        private const val LAYOUT_SPLIT = "split"
        private const val LAYER_LETTERS = 0
        private const val LAYER_SYMBOLS = 1
        private const val PAGE_SIZE = 7
        private const val MAX_RAW = 64
        private const val STRIP_HEIGHT_DP = 54
        private const val ANCHOR_WAIT_TIMEOUT_MS = 90L
        private const val ANCHOR_RETRY_MS = 24L
        private const val ANCHOR_POLL_MS = 120L
        /** 下一词建议自动收起时间：约 6 秒无操作即消失，不常驻。 */
        private const val NEXT_WORD_HIDE_MS = 6000L

        private val MODIFIER_KEYCODES = setOf(
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT,
            KeyEvent.KEYCODE_CAPS_LOCK
        )

        /** 当前存活的 IME 实例（仅同进程的 MainActivity 测试呼出软键盘用）。 */
        @Volatile
        var active: LiteImeService? = null
    }

    private var prefs: SharedPreferences? = null
    @Volatile
    private var dict: PinyinDict? = null
    private var userDict: UserDict? = null
    @Volatile
    private var engine: PinyinEngine? = null

    // ---- Phase 6：本地上下文搭配学习（轻量 bigram） ----
    private var contextModel: ContextModel? = null
    /** 上一个已上屏候选的尾 1~2 字（仅纯中文、且开启上下文联想时）。 */
    private var lastContextKey: String? = null

    // ---- Phase 3：扩展词库 / 剪贴板 ----
    private var extDict: ExtDict? = null
    private var extStore: ExtPackStore? = null
    private var clipStore: ClipboardStore? = null
    private var clipManager: ClipboardManager? = null
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    @Volatile
    private var clipboardListenerRegistered = false

    private var chineseMode = true
    private var inputActive = false
    private var forceShowSoft = false
    /** 正在走「先隐藏清状态、再延后显示」的显式呼出流程。 */
    private var pendingSoftShow = false

    // ---- 组字状态 ----
    private val raw = StringBuilder()
    private var composing = false
    private var candidates: List<PinyinEngine.Candidate> = emptyList()
    /** candidates 对应的输入串，用于判断结果是否落后于当前 raw（防止快打时误上屏旧候选）。 */
    private var candidatesRaw = ""
    private var page = 0
    /** >=0 时当前页内该下标候选处于管理态（长按/右键打开：置顶/删除/复制/取消）。 */
    private var manageCandidate = -1
    /** 当前页内焦点候选下标（0..PAGE_SIZE-1），空格/回车等上屏焦点候选；↑/↓ 只改它并重绘。 */
    private var focusIndex = 0
    /** 组字拼音内的光标位置（0..raw.length），仅编辑时用；纯 ←/→ 移动不重算候选。 */
    private var rawCursor = 0
    /** 宿主最近上报的选区 / 组合区绝对位置（仅 Int，无分配）；用于把组字内光标换算成 setSelection 绝对位置。 */
    private var hostSelStart = -1
    private var hostSelEnd = -1
    private var hostCompStart = -1
    private var hostCompEnd = -1
    /** 刚请求宿主把光标放进组合区内部的目标绝对位置；用于过滤事务里迟到的“光标在末尾”回调。 */
    private var pendingHostCursorAbs = -1
    private var pendingHostCursorAt = 0L

    // ---- 宿主兼容档案 & 输入事务（0.9.8：从底层避免拼音丢失 / 候选窗闪烁 / 宽度乱跳） ----
    private var hostCompat: HostCompat? = null
    private var hostKey: String = "unknown|0"
    private var hostInputType = 0
    private var hostImeOptions = 0
    private var hostProfile = HostCompat.Profile()
    // ---- 0.9.14：应用输入法白名单（只在宿主切换 / 设置变化时更新，按键与候选路径只读布尔） ----
    private var whitelistSnapshot = WhitelistSnapshot()
    private var hostPkg: String = ""
    private var whitelistHost = false
    private var whitelistRawKeyboard = false
    private val whitelistPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        if (key == null || key == AppWhitelistStore.KEY_ENABLED ||
            key == AppWhitelistStore.KEY_PACKAGES || key == AppWhitelistStore.KEY_RAW_OFF
        ) {
            whitelistSnapshot = AppWhitelistStore.snapshot(sp)
            onWhitelistSettingsChanged()
        }
    }
    /** 本次输入会话内已确认宿主不上报 CursorAnchorInfo：后续按键直接稳定兜底，不再等 90ms。 */
    private var hostAnchorAbsentThisInput = false
    /** 同一次组字内只增不减的候选条宽度（px），换新组字时清零。 */
    private var compositionMaxWidth = 0
    /** 无锚点兜底显示时锁定的左缘，避免候选条随宽度变化左右乱跳。 */
    private var compositionLeftLocked: Int? = null
    /** 嵌套 InputConnection 批量编辑深度：>0 时忽略宿主同步回调引发的重排/隐藏。 */
    private var hostMutationDepth = 0
    /** 新组字时最多做两次“宿主是否真的接收 composing text”的探测。 */
    private var probeBudget = 0
    private var caretLayoutScheduled = false
    private var caretLayoutForce = false

    // ---- 候选异步计算 ----
    private val uiHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var candidateHandler: Handler? = null
    private var candidateGen = 0
    @Volatile
    private var pendingRaw = ""
    @Volatile
    private var pendingGen = 0
    @Volatile
    private var pendingContext: String? = null

    // 自造词会话
    private var sessionInput: String? = null
    private val sessionParts = StringBuilder()
    private var sessionSteps = 0

    // Shift 单独按下判定 / 引号开合 / 全角模式
    private var shiftDownAlone = false
    private var openDoubleQuote = true
    private var openSingleQuote = true
    private var fullWidth = false

    // ---- 候选条 ----
    private var stripView: CandidateStripView? = null
    /** 空闲小标签悬浮窗（可拖动）。 */
    private var floatingBar: FloatingCandidateBar? = null
    /** 输入中候选条悬浮窗（跟随输入区域，不可拖动）。 */
    private var caretWindow: CaretCandidateWindow? = null
    private var usingOverlay = false
    private var overlayFailed = false
    private var barWindowShown = false
    private var panelWindow: FloatingPanelWindow? = null
    private var panelExpanded = false
    private var panelPage = ExpandedPanelView.Page.MAIN
    /** 「候选」分页当前页码（0 起；随候选变化夹紧，新组字/收起时归零）。 */
    private var panelCandPage = 0
    private var panelClipItems: List<String> = emptyList()
    private var phraseStore: PhraseStore? = null
    private var panelPhrases: List<String> = emptyList()
    /** 从面板插入符号/表情/剪贴板时，避免组字结束那一刻自动把面板收起（常用页仍自动收）。 */
    private var suppressPanelAutoCollapse = false
    /** 上一次渲染时是否有组字/候选：用于在组字结束（上屏/取消）瞬间自动收起面板，
     *  同时允许空闲状态（小标签）也能手动展开面板。 */
    private var panelHadContent = false
    // ---- 0.9.17 轻量下一词联想（复用上下文搭配 bigram，不新增模型/文件/窗口/线程） ----
    private var nextSuggestions: List<NextWordPolicy.Suggestion> = emptyList()
    /** 生成当前下一词建议时使用的前词 key；点击后据此强化原始 bigram。 */
    private var nextWordPrev: String? = null
    /** 刚上屏后宿主可能异步回调选区变化，这个短暂窗口内不撤销刚算出的下一词。 */
    private var nextWordSelectionGuardUntil = 0L
    private val inst: Int get() = System.identityHashCode(this)

    // ---- 光标锚点与候选窗位置（屏幕坐标） ----
    private class TextAnchor(
        val caretX: Float,
        /** 组字起点的 x（打字过程中保持不动，候选框不会逐键右移）。 */
        val anchorX: Float,
        val lineTop: Float,
        val lineBottom: Float,
        val editor: RectF?
    )

    private var textAnchor: TextAnchor? = null
    /** 光标移动 / 上屏 / 切换输入框后旧锚点需要刷新；保留上一有效锚点继续定位，绝不因暂时没有新锚点就把候选窗丢到底部。 */
    private var textAnchorDirty = true
    private var caretHasPos = false
    private var caretUsedAnchor = false
    /** 上次真正用于给候选窗定位的锚点：滚动时逐帧锚点变化很小，必须和它累计比较才能触发跟随。 */
    private var caretAnchor: TextAnchor? = null
    /** 候选框当前放在光标行上方还是下方：一次组字过程中加滞回，避免滚动/行高微小变化导致上下反复翻转。 */
    private var caretAboveLocked: Boolean? = null
    private var caretX = 0
    private var caretY = 0
    private var caretW = 0
    private var caretH = 0
    private var cursorMonitorRequested = false
    /** 无锚点时最多等这么久（约 5 帧），之后才兜底显示，避免候选窗先闪到底部再跳。 */
    private var anchorWaitSince = 0L
    /** 本次输入会话内是否收到过任何有效锚点；没收到过说明宿主可能不支持，后续直接兜底。 */
    private var receivedAnchorThisInput = false
    private val anchorRetryRunnable = Runnable {
        val cw = caretWindow ?: return@Runnable
        if (hasCaretContent() && usingOverlay && !softShown && !isInputViewShown) {
            layoutCaretWindow(cw, force = true)
        }
    }
    /** 同一帧内多次锚点回调合并成一次窗口更新，避免滚动/输入时频繁 updateViewLayout 造成抖动。 */
    private val caretLayoutRunnable = Runnable {
        caretLayoutScheduled = false
        val forceNow = caretLayoutForce
        caretLayoutForce = false
        val cw = caretWindow ?: return@Runnable
        if (hasCaretContent() && usingOverlay && !softShown && !isInputViewShown && inputActive) {
            layoutCaretWindow(cw, force = forceNow)
        }
    }
    /**
     * 组字期间低频向宿主请求一次立即锚点：有的输入框在页面/父容器滚动时不会主动上报
     * CursorAnchorInfo，候选窗会停在旧位置。只在候选窗可见且正在组字时运行，开销极小。
     */
    private val anchorPollRunnable = object : Runnable {
        override fun run() {
            if (!inputActive || !hasCaretContent() || !usingOverlay || softShown || isInputViewShown) return
            if (!hostProfile.cursorAnchor || hostAnchorAbsentThisInput) return
            val cw = caretWindow
            if (cw == null || !cw.isShown()) return
            try {
                currentInputConnection?.requestCursorUpdates(
                    InputConnection.CURSOR_UPDATE_IMMEDIATE or InputConnection.CURSOR_UPDATE_MONITOR
                )
            } catch (_: Throwable) {
            }
            uiHandler.postDelayed(this, ANCHOR_POLL_MS)
        }
    }

    private val nextWordHideRunnable = Runnable {
        if (nextSuggestions.isEmpty()) return@Runnable
        clearNextWords()
        if (!whitelistHost) renderBar()
    }
    private val candidateTask = Runnable {
        val r = pendingRaw
        val gen = pendingGen
        val ctx = pendingContext
        val eng = engine ?: return@Runnable
        val t0 = SystemClock.uptimeMillis()
        val list = try {
            eng.candidates(r, PinyinEngine.CANDIDATE_LIMIT, ctx)
        } catch (t: Throwable) {
            Log.w(TAG, "candidates failed", t)
            emptyList()
        }
        val dt = SystemClock.uptimeMillis() - t0
        Log.d(TAG, "cand '$r' ${dt}ms ctx=${ctx ?: "-"} n=${list.size} top=${list.take(3).joinToString("/") { it.text }}")
        uiHandler.post {
            if (gen != candidateGen) return@post
            if (r != raw.toString()) return@post
            manageCandidate = -1
            candidates = list
            candidatesRaw = r
            val maxPage = if (list.isEmpty()) 0 else (list.size - 1) / PAGE_SIZE
            if (page > maxPage) {
                page = maxPage
                focusIndex = 0
            }
            focusIndex = InteractionPolicy.clampFocus(focusIndex, InteractionPolicy.slotCount(page, PAGE_SIZE, list.size))
            renderBar()
        }
    }

    private val stripListener = object : CandidateStripView.Listener {
        override fun onSelect(indexInPage: Int) {
            ensureFreshSync()
            selectCandidate(page * PAGE_SIZE + indexInPage)
        }

        override fun onPrevPage() {
            changePage(-1)
        }

        override fun onNextPage() {
            changePage(1)
        }

        override fun onToggleMode() {
            toggleMode()
        }

        override fun onHeart() {
            favoriteFirstCandidate()
        }

        override fun onToggleExpand() {
            if (manageCandidate >= 0) manageCandidate = -1
            dismissNextWords()
            setPanelExpanded(!panelExpanded)
        }

        override fun onCandidateLongPress(indexInPage: Int) {
            openCandidateManage(indexInPage)
        }

        override fun onManagePin(indexInPage: Int) {
            pinCandidateAt(indexInPage)
        }

        override fun onManageDelete(indexInPage: Int) {
            deleteCandidateAt(indexInPage)
        }

        override fun onManageCopy(indexInPage: Int) {
            copyCandidateAt(indexInPage)
        }

        override fun onManageCancel() {
            cancelCandidateManage()
        }

        override fun onPickNextWord(index: Int) {
            pickNextWord(index)
        }
    }

    private val panelListener = object : ExpandedPanelView.Listener {
        override fun onToggleMode() {
            toggleMode()
        }

        override fun onToggleSoftKeyboard() {
            val showing = softShown || isInputViewShown
            collapsePanel()
            if (showing) hideSoftKeyboard() else toggleSoftKeyboard()
        }

        override fun onSetLayout(merged: Boolean) {
            prefs?.edit()?.putString(KEY_SOFT_LAYOUT, if (merged) LAYOUT_MERGED else LAYOUT_SPLIT)?.apply()
            refreshSoftKeyboard()
            renderBar()
        }

        override fun onOpenSettings() {
            collapsePanel()
            try {
                val i = Intent(this@LiteImeService, MainActivity::class.java)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(i)
            } catch (t: Throwable) {
                Log.w(TAG, "open settings failed", t)
            }
        }

        override fun onSelectPage(page: ExpandedPanelView.Page) {
            panelPage = page
            if (page == ExpandedPanelView.Page.CLIP) {
                // 打开剪贴板页时顺手同步一次系统剪贴板，避免后台监听被系统限流时漏掉最新一条
                syncClipboardFromSystem()
            }
            if (page == ExpandedPanelView.Page.PHRASE) {
                panelPhrases = phraseStore?.load() ?: emptyList()
            }
            if (page == ExpandedPanelView.Page.CANDIDATE) {
                panelCandPage = CandidateGridPolicy.clampPage(panelCandPage, candidates.size)
            }
            if (panelExpanded) {
                updatePanelState()
                repositionPanel()
            }
        }

        override fun onPickPhrase(index: Int) {
            val text = panelPhrases.getOrNull(index) ?: return
            insertPanelText(text, collapseAfter = true)
        }

        override fun onPickClipboard(index: Int) {
            val text = panelClipItems.getOrNull(index) ?: return
            insertPanelText(text, collapseAfter = true)
        }

        override fun onClearClipboard() {
            clipStore?.clear()
            panelClipItems = emptyList()
            if (panelExpanded) {
                updatePanelState()
                repositionPanel()
            }
        }

        override fun onInsertText(text: String) {
            insertPanelText(text, collapseAfter = false)
        }

        override fun onPickCandidate(index: Int) {
            ensureFreshSync()
            if (index !in candidates.indices) {
                updatePanelState()
                return
            }
            selectCandidate(index)
        }

        override fun onCandidatePage(delta: Int) {
            val total = candidates.size
            if (CandidateGridPolicy.pageCount(total) <= 1) return
            val next = CandidateGridPolicy.clampPage(panelCandPage + delta, total)
            if (next == panelCandPage) return
            panelCandPage = next
            if (panelExpanded) updatePanelState()
        }
    }

    // ---- Phase 2 软键盘状态 ----
    private var softShown = false
    private var inputViewRoot: LinearLayout? = null
    private var keyboardStrip: CandidateStripView? = null
    private var keyboardView: SoftKeyboardView? = null
    private var keyboardLayer = LAYER_LETTERS
    private var shiftOn = false
    private var capsLock = false
    private var lastShiftTapAt = 0L

    private val keyListener = object : SoftKeyboardView.Listener {
        override fun onLetter(c: Char) {
            if (rawKeyboardActive()) {
                sendRawLetter(c)
                return
            }
            collapsePanel()
            softLetter(c)
        }
        override fun onShiftTap() = softShiftTap()
        override fun onShiftLong() = softShiftLong()
        override fun onBackspace() {
            if (rawKeyboardActive()) {
                sendRawKey(KeyEvent.KEYCODE_DEL)
                return
            }
            collapsePanel()
            softBackspace()
        }
        override fun onEnter() {
            if (rawKeyboardActive()) {
                sendRawKey(KeyEvent.KEYCODE_ENTER)
                return
            }
            collapsePanel()
            softEnter()
        }
        override fun onSpace() {
            if (rawKeyboardActive()) {
                sendRawKey(KeyEvent.KEYCODE_SPACE)
                return
            }
            collapsePanel()
            softSpace()
        }
        override fun onMode() {
            if (rawKeyboardActive()) return
            collapsePanel()
            toggleMode()
        }
        override fun onOpenSymbols() {
            if (rawKeyboardActive()) return
            collapsePanel()
            dismissNextWords()
            keyboardLayer = LAYER_SYMBOLS
            shiftOn = false
            refreshSoftKeyboard()
        }
        override fun onBackToLetters() {
            if (rawKeyboardActive()) return
            collapsePanel()
            dismissNextWords()
            keyboardLayer = LAYER_LETTERS
            refreshSoftKeyboard()
        }
        override fun onHide() {
            collapsePanel()
            hideSoftKeyboard()
        }
        override fun onPunct(kind: Int) {
            if (rawKeyboardActive()) return
            collapsePanel()
            softPunct(kind)
        }
        override fun onSymbol(text: String) {
            if (rawKeyboardActive()) {
                sendRawSymbol(text)
                return
            }
            collapsePanel()
            softSymbol(text)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ---------------- 生命周期 ----------------

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate inst=$inst")
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        hostCompat = HostCompat(prefs!!)
        whitelistSnapshot = AppWhitelistStore.snapshot(prefs!!)
        prefs?.registerOnSharedPreferenceChangeListener(whitelistPrefListener)
        chineseMode = prefs?.getBoolean(KEY_CHINESE, true) ?: true
        fullWidth = prefs?.getBoolean(KEY_FULL_WIDTH, false) ?: false
        active = this
        val wt = HandlerThread("LiteImeCand").also { it.start() }
        workerThread = wt
        candidateHandler = Handler(wt.looper)
        userDict = UserDict(File(filesDir, "user_dict.tsv")).also { it.load() }
        extDict = ExtDict()
        extStore = ExtPackStore(File(filesDir, "ext_packs"), prefs!!)
        clipStore = ClipboardStore(File(filesDir, "clip_history.txt")).also { it.load() }
        phraseStore = PhraseStore(File(filesDir, "phrases.tsv")).also { it.load() }
        contextModel = ContextModel(File(filesDir, "context.tsv")).also { it.load() }
        registerClipboardListener()
        Thread {
            try {
                val t0 = SystemClock.uptimeMillis()
                val bytes = assets.open("pinyin_dict.bin").use { it.readBytes() }
                val d = PinyinDict(bytes)
                val ud = userDict!!
                val ed = extDict!!
                val extEntries = try {
                    extStore?.loadEnabledEntries() ?: emptyList()
                } catch (_: Throwable) {
                    emptyList()
                }
                ed.load(extEntries)
                val e = PinyinEngine(d, ud, ed, contextModel)
                e.setFuzzy(loadFuzzyConfig())
                // 预热：类加载、JIT、常用串缓存，避免第一下按键才冷启动
                try {
                    e.candidates("n")
                    e.candidates("ni")
                    e.candidates("nihao")
                    e.candidates("zhongguo")
                } catch (_: Throwable) {
                }
                dict = d
                engine = e
                Log.i(TAG, "dict loaded: entries=${d.entryCount} keys=${d.keyCount} bytes=${d.sizeBytes} extKeys=${ed.keyCount()} in ${SystemClock.uptimeMillis() - t0}ms")
                uiHandler.post {
                    if (raw.isNotEmpty()) recompute(resetPage = true) else renderBar()
                    if (panelExpanded) {
                        updatePanelState()
                        repositionPanel()
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "dict load failed", t)
            }
        }.start()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy inst=$inst")
        if (active === this) active = null
        // 服务销毁前把防抖中的学习记录同步落盘
        flushLearningData()
        hidingOverlays = true
        uiHandler.removeCallbacks(caretLayoutRunnable)
        caretLayoutScheduled = false
        floatingBar?.hide()
        caretWindow?.release()
        panelWindow?.hide()
        unregisterClipboardListener()
        try {
            prefs?.unregisterOnSharedPreferenceChangeListener(whitelistPrefListener)
        } catch (_: Throwable) {
        }
        workerThread?.quitSafely()
        workerThread = null
        candidateHandler = null
        super.onDestroy()
    }

    private var hidingOverlays = false

    // ---------------- 窗口与视图 ----------------

    override fun onCreateCandidatesView(): View {
        // 旋转屏幕等配置变化后框架会重新调用本方法；旧视图可能还挂在旧容器上，
        // 所以每次返回一个全新的候选条实例，避免 "child already has a parent" 崩溃
        val v = CandidateStripView(this, stripListener, draggable = false)
        stripView = v
        applyAppearance()
        Log.i(TAG, "onCreateCandidatesView")
        renderBar()
        return v
    }

    override fun onCreateInputView(): View {
        Log.i(TAG, "onCreateInputView inst=$inst")
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = keyboardRootBackground()
            clipChildren = false
        }
        val strip = CandidateStripView(this, stripListener, draggable = false)
        root.addView(
            strip,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (STRIP_HEIGHT_DP * d + 0.5f).toInt()
            )
        )
        val kb = SoftKeyboardView(this, keyListener)
        root.addView(
            kb,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(SoftKeyboardView.contentHeightDp(4))
            )
        )
        inputViewRoot = root
        keyboardStrip = strip
        keyboardView = kb
        applyAppearance()
        refreshSoftKeyboard()
        return root
    }

    private fun resolveSplitLayout(): Boolean {
        // 每次现读偏好，MainActivity 里改完布局立即生效，不用重启输入法服务
        // 默认合并（整块键盘，按键连在一起）；只有明确选了「分体」才左右分开
        return (prefs?.getString(KEY_SOFT_LAYOUT, LAYOUT_MERGED) ?: LAYOUT_MERGED) == LAYOUT_SPLIT
    }

    /** MainActivity 切换布局设置后调用：键盘正显示时立即重排。 */
    fun onSoftLayoutChanged() {
        refreshSoftKeyboard()
        renderBar()
    }

    // ---------------- Phase 3：扩展词库 / 模糊音 / 剪贴板 / 配色 ----------------

    private fun loadFuzzyConfig(): FuzzyConfig {
        val p = prefs ?: return FuzzyConfig()
        return FuzzyConfig(
            pingqiao = p.getBoolean(FuzzyConfig.KEY_PINGQIAO, false),
            nasal = p.getBoolean(FuzzyConfig.KEY_NASAL, false)
        )
    }

    private fun isClipboardEnabled(): Boolean =
        prefs?.getBoolean(KEY_CLIPBOARD_ENABLED, true) ?: true

    private fun isChinesePunctuationEnabled(): Boolean =
        prefs?.getBoolean(KEY_CHINESE_PUNCT, true) ?: true

    private fun isSmartContextEnabled(): Boolean =
        prefs?.getBoolean(ContextModel.KEY_SMART_CONTEXT, true) ?: true

    private fun hasCaretContent(): Boolean = raw.isNotEmpty() || nextSuggestions.isNotEmpty()

    /** 清空临时下一词联想（不主动渲染）；返回清空前是否持有可见/待用状态。 */
    private fun clearNextWords(): Boolean {
        val had = nextSuggestions.isNotEmpty() || nextWordPrev != null
        uiHandler.removeCallbacks(nextWordHideRunnable)
        nextSuggestions = emptyList()
        nextWordPrev = null
        nextWordSelectionGuardUntil = 0L
        return had
    }

    /** 用户开始新的输入动作时收起下一词条；仅当确实有下一词显示时才重绘。 */
    private fun dismissNextWords() {
        if (!clearNextWords()) return
        renderBar()
    }

    /** 计算下一轮下一词建议；只有完整上屏后空闲、开启开关、非密码/无痕时才会返回非空。 */
    private fun computeNextSuggestions(currentWord: String?): List<NextWordPolicy.Suggestion> {
        nextWordPrev = null
        if (whitelistHost || !inputActive || composing || raw.isNotEmpty() ||
            !isSmartContextEnabled() || learningSuspended()
        ) {
            return emptyList()
        }
        val prev = lastContextKey ?: return emptyList()
        val list = contextModel?.nextSuggestions(prev, currentWord, NextWordPolicy.MAX_SUGGESTIONS) ?: emptyList()
        if (list.isNotEmpty()) nextWordPrev = prev
        return list
    }

    /** 完整选词/点击下一词上屏后统一走这里：更新建议列表、定时自动收起并刷新对应宿主条。 */
    private fun showNextWordsAfterCommit(currentWord: String?) {
        uiHandler.removeCallbacks(nextWordHideRunnable)
        val list = computeNextSuggestions(currentWord)
        nextSuggestions = list
        if (list.isNotEmpty()) {
            uiHandler.postDelayed(nextWordHideRunnable, NEXT_WORD_HIDE_MS)
            nextWordSelectionGuardUntil = SystemClock.uptimeMillis() + 260L
            if (usingOverlay && !softShown && !isInputViewShown) {
                // 连续点选下一词时旧窗口先收起，等新光标锚点到达再按新建议宽度显示，避免旧卡片闪现/被裁切。
                stopAnchorPoll()
                caretWindow?.hide()
                caretHasPos = false
                caretUsedAnchor = false
                caretAnchor = null
                caretAboveLocked = null
                // 光标已移到新上屏词之后：标脏并请求新锚点，下一词条等新锚点到达再定位，不闪到旧位置。
                invalidateAnchor(true)
            }
        } else {
            nextWordSelectionGuardUntil = 0L
        }
        renderBar()
    }

    /** 点击/鼠标点选下一词建议：提交建议词、只强化原始 bigram，不写 user_dict，再尝试续接下一轮。 */
    private fun pickNextWord(index: Int) {
        if (whitelistHost || !inputActive || composing || raw.isNotEmpty()) return
        val s = nextSuggestions.getOrNull(index) ?: return
        val prev = nextWordPrev
        uiHandler.removeCallbacks(nextWordHideRunnable)
        commitTextToHost(s.display)
        if (isSmartContextEnabled() && !learningSuspended() && !prev.isNullOrEmpty()) {
            contextModel?.addPair(prev, s.learnedNext)
            lastContextKey = ContextModel.tailKey(s.display)
        } else {
            lastContextKey = null
        }
        Log.i(TAG, "next word pick prev=$prev learned=${s.learnedNext} shown=${s.display}")
        nextSuggestions = emptyList()
        nextWordPrev = null
        showNextWordsAfterCommit(s.display)
    }

    /** 当前输入框是否要求暂停学习（密码/无痕/IME_FLAG_NO_PERSONALIZED_LEARNING）。 */
    private fun learningSuspended(): Boolean =
        LearningPolicy.suspendsLearning(hostInputType, hostImeOptions)

    private fun showLearningPausedToast() {
        try {
            Toast.makeText(this, "当前为密码/无痕输入，已暂停学习", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    /** 设置页切换模糊音 / 上下文联想开关后调用：立刻生效并重算当前组字。 */
    fun onInputOptionsChanged() {
        val cfg = loadFuzzyConfig()
        engine?.setFuzzy(cfg)
        if (!isSmartContextEnabled()) {
            lastContextKey = null
            clearNextWords()
        }
        Log.i(TAG, "input options -> fuzzy=${cfg.signature} smartCtx=${isSmartContextEnabled()}")
        if (raw.isNotEmpty()) recompute(resetPage = true) else renderBar()
    }

    // ---------------- 0.9.14：应用白名单（直通模式） ----------------

    private fun rawKeyboardActive(): Boolean = whitelistHost && whitelistRawKeyboard

    /** 清掉可能残留的组字/候选/悬浮窗，白名单应用内不显示轻输入的任何输入界面。 */
    private fun releaseWhitelistState() {
        collapsePanel()
        clearNextWords()
        if (raw.isNotEmpty() || candidates.isNotEmpty() || composing) clearState()
        hideAllOverlays()
        usingOverlay = false
        barWindowShown = false
        try {
            setCandidatesViewShown(false)
        } catch (_: Throwable) {
        }
    }

    /** 设置页改白名单后由 SharedPreferences 监听触发：只在主线程重算当前宿主的直通状态。 */
    private fun onWhitelistSettingsChanged() {
        val newHost = whitelistSnapshot.isWhitelisted(hostPkg)
        val newRaw = whitelistSnapshot.showRawKeyboard(hostPkg)
        if (newHost == whitelistHost && newRaw == whitelistRawKeyboard) return
        whitelistHost = newHost
        whitelistRawKeyboard = newRaw
        Log.i(TAG, "whitelist setting changed -> pkg=$hostPkg host=$newHost rawKb=$newRaw")
        if (newHost) {
            releaseWhitelistState()
        } else if (inputActive) {
            requestCursorMonitor()
        }
        refreshSoftKeyboard()
        if (inputActive) updateBarVisibility()
        if (newHost && !newRaw && (softShown || isInputViewShown || forceShowSoft)) {
            hideSoftKeyboard()
        }
    }

    private fun sendRawKeyEvent(action: Int, keyCode: Int, metaState: Int = 0) {
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        try {
            ic.sendKeyEvent(KeyEvent(now, now, action, keyCode, 0, metaState))
        } catch (_: Throwable) {
        }
    }

    /** 白名单英文按键键盘：只发原始 Android 键码，不走 commitText / 组字。 */
    private fun sendRawKey(keyCode: Int, upper: Boolean = false) {
        if (upper) {
            val meta = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            sendRawKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, meta)
            sendRawKeyEvent(KeyEvent.ACTION_DOWN, keyCode, meta)
            sendRawKeyEvent(KeyEvent.ACTION_UP, keyCode, meta)
            sendRawKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0)
        } else {
            sendRawKeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            sendRawKeyEvent(KeyEvent.ACTION_UP, keyCode)
        }
    }

    private fun sendRawLetter(c: Char) {
        val lower = c.lowercaseChar()
        if (lower !in 'a'..'z') return
        val upper = shiftOn || capsLock
        sendRawKey(KeyEvent.KEYCODE_A + (lower - 'a'), upper)
        if (shiftOn && !capsLock) {
            shiftOn = false
            refreshSoftKeyboard()
        }
    }

    private fun sendRawSymbol(text: String) {
        val code = when {
            text.length == 1 && text[0] in '0'..'9' -> KeyEvent.KEYCODE_0 + (text[0] - '0')
            text == "," -> KeyEvent.KEYCODE_COMMA
            text == "." -> KeyEvent.KEYCODE_PERIOD
            text == "/" -> KeyEvent.KEYCODE_SLASH
            else -> -1
        }
        if (code >= 0) sendRawKey(code)
    }

    /** 设置页调整悬浮窗位置 / 不透明度后调用。 */
    fun onOverlaySettingsChanged() {
        floatingBar?.applyOverlaySettings()
        caretWindow?.applyOverlayOpacity()
    }

    /**
     * 立即把输入法内存里尚未落盘的学习记录（用户词库 + 上下文搭配）写入磁盘。
     * 供设置页查看/清空、导出备份、恢复备份前以及服务销毁时调用。
     */
    fun flushLearningData() {
        try {
            userDict?.flush()
        } catch (_: Throwable) {
        }
        try {
            contextModel?.flush()
        } catch (_: Throwable) {
        }
    }

    /** 设置页查看 / 删除 / 清空用户词库后调用：重新从磁盘加载，缓存自动失效。 */
    fun onUserDictChanged() {
        userDict?.load()
        contextModel?.load()
        lastContextKey = null
        clearNextWords()
        if (raw.isNotEmpty()) recompute(resetPage = true) else renderBar()
    }

    /** 设置页恢复备份后调用：从磁盘重新读取所有数据并刷新界面。 */
    fun onBackupRestored() {
        chineseMode = prefs?.getBoolean(KEY_CHINESE, true) ?: true
        fullWidth = prefs?.getBoolean(KEY_FULL_WIDTH, false) ?: false
        engine?.setFuzzy(loadFuzzyConfig())
        clipStore?.load()
        panelClipItems = if (isClipboardEnabled()) (clipStore?.all() ?: emptyList()) else emptyList()
        panelPhrases = phraseStore?.load() ?: emptyList()
        userDict?.load()
        contextModel?.load()
        lastContextKey = null
        clearNextWords()
        refreshSoftKeyboard()
        applyAppearance()
        floatingBar?.applyOverlaySettings()
        caretWindow?.applyOverlayOpacity()
        onExtChanged()
        renderBar()
        if (panelExpanded) {
            updatePanelState()
            repositionPanel()
        }
    }

    /** 设置页导入 / 启停 / 删除扩展词包后调用：后台重新加载已启用词包，候选缓存自动失效。 */
    fun onExtChanged() {
        val store = extStore ?: return
        val ed = extDict ?: return
        Thread {
            try {
                val entries = store.loadEnabledEntries()
                ed.load(entries)
                Log.i(TAG, "ext packs reloaded: entries=${entries.size} keys=${ed.keyCount()} ver=${ed.version}")
                uiHandler.post {
                    clearNextWords()
                    if (raw.isNotEmpty()) recompute(resetPage = true) else renderBar()
                    if (panelExpanded) {
                        updatePanelState()
                        repositionPanel()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "reload ext packs failed", t)
            }
        }.start()
    }

    /** 设置页修改常用语后调用。 */
    fun onPhrasesChanged() {
        // 设置页写的是同一个文件，服务里重新从磁盘加载，避免两边内存副本不同步
        panelPhrases = phraseStore?.load() ?: emptyList()
        if (panelExpanded) {
            updatePanelState()
            repositionPanel()
        }
    }

    /** 设置页切换主题/强调色后调用：候选条、软键盘、扩展面板同步换色。 */
    fun onAppearanceChanged() {
        applyAppearance()
        renderBar()
        if (panelExpanded) {
            updatePanelState()
            repositionPanel()
        }
    }

    /** 设置页开关剪贴板历史 / 清空历史后调用。 */
    fun onClipboardSettingChanged() {
        panelClipItems = if (isClipboardEnabled()) (clipStore?.all() ?: emptyList()) else emptyList()
        if (panelExpanded) {
            updatePanelState()
            repositionPanel()
        }
    }

    /** 设置页「清空剪贴板历史」：同时清空服务内存里的历史列表。 */
    fun clearClipboardHistory() {
        clipStore?.clear()
        panelClipItems = emptyList()
        if (panelExpanded) {
            updatePanelState()
            repositionPanel()
        }
    }

    private fun keyboardRootBackground(): GradientDrawable {
        val d = resources.displayMetrics.density
        val radius = 22f * d
        val dark = LiteTheme.isDark(this)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
            setColor(Color.parseColor(if (dark) "#15191F" else "#EDF0F5"))
        }
    }

    private fun applyAppearance() {
        val dark = LiteTheme.isDark(this)
        val base = LiteTheme.current(this)
        val accent = base.themed(dark)
        stripView?.applyTheme(accent.primary, dark)
        keyboardStrip?.applyTheme(accent.primary, dark)
        floatingBar?.view?.applyTheme(accent.primary, dark)
        caretWindow?.view?.applyTheme(accent.primary, dark)
        keyboardView?.applyTheme(base, dark)
        inputViewRoot?.background = keyboardRootBackground()
    }

    private fun registerClipboardListener() {
        try {
            val cm = getSystemService(ClipboardManager::class.java)
            if (cm == null || clipboardListenerRegistered) return
            val l = ClipboardManager.OnPrimaryClipChangedListener {
                uiHandler.post {
                    val text = readSystemClipboardText()
                    if (recordClipboardText(text) && panelExpanded) {
                        updatePanelState()
                        repositionPanel()
                    }
                }
            }
            cm.addPrimaryClipChangedListener(l)
            clipManager = cm
            clipListener = l
            clipboardListenerRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "clipboard listener register failed", t)
        }
    }

    private fun unregisterClipboardListener() {
        if (!clipboardListenerRegistered) return
        try {
            clipListener?.let { clipManager?.removePrimaryClipChangedListener(it) }
        } catch (_: Throwable) {
        }
        clipboardListenerRegistered = false
        clipListener = null
    }

    /** 读取系统剪贴板中的纯文本（仅当前输入法可用；无文本或异常返回 null）。 */
    private fun readSystemClipboardText(): String? {
        return try {
            val cm = clipManager ?: getSystemService(ClipboardManager::class.java)?.also { clipManager = it }
            val clip = cm?.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            val item = clip.getItemAt(0) ?: return null
            val text = item.coerceToText(this)?.toString()
            if (text.isNullOrEmpty()) null else text
        } catch (t: Throwable) {
            null
        }
    }

    /** 记录到本地剪贴板历史；关闭历史开关时不记录。返回历史是否有变化。 */
    private fun recordClipboardText(text: String?): Boolean {
        if (text.isNullOrEmpty() || !isClipboardEnabled()) return false
        val changed = clipStore?.record(text) ?: false
        if (changed) {
            panelClipItems = clipStore?.all() ?: emptyList()
            Log.i(TAG, "clip recorded len=${text.length} total=${panelClipItems.size}")
        }
        return changed
    }

    private fun syncClipboardFromSystem() {
        val text = readSystemClipboardText()
        recordClipboardText(text)
        panelClipItems = if (isClipboardEnabled()) (clipStore?.all() ?: emptyList()) else emptyList()
    }

    /** 从扩展面板插入文本：先结束正在进行的组字（上屏焦点候选），再插入；按需收起面板。 */
    private fun insertPanelText(text: String, collapseAfter: Boolean) {
        if (!inputActive) return
        suppressPanelAutoCollapse = true
        try {
            clearNextWords()
            commitFocusedAndFlush()
            commitTextToHost(text)
            lastContextKey = null
        } finally {
            suppressPanelAutoCollapse = false
        }
        Log.i(TAG, "panel insert len=${text.length} collapse=$collapseAfter")
        if (collapseAfter) {
            setPanelExpanded(false)
        } else {
            renderBar()
            if (panelExpanded) {
                updatePanelState()
                repositionPanel()
            }
        }
    }

    /** 把服务里的键盘状态同步给 SoftKeyboardView；符号层/白名单英文键盘多一行，同步调整输入视图高度。 */
    private fun refreshSoftKeyboard() {
        val kb = keyboardView ?: return
        // 白名单内不显示候选条；未开启「英文按键键盘」时整个英文键盘也隐藏，不占位。
        keyboardStrip?.let { strip ->
            val vis = if (whitelistHost) View.GONE else View.VISIBLE
            if (strip.visibility != vis) strip.visibility = vis
        }
        val kbVis = if (whitelistHost && !whitelistRawKeyboard) View.GONE else View.VISIBLE
        if (kb.visibility != kbVis) kb.visibility = kbVis
        kb.setState(
            SoftKeyboardView.State(
                chineseMode = chineseMode,
                shift = shiftOn || capsLock,
                capsLock = capsLock,
                symbols = keyboardLayer == LAYER_SYMBOLS,
                split = resolveSplitLayout(),
                chinesePunct = isChinesePunctuationEnabled(),
                rawMode = whitelistHost
            )
        )
        val rows = if (whitelistHost || keyboardLayer == LAYER_SYMBOLS) 5 else 4
        val targetH = dp(SoftKeyboardView.contentHeightDp(rows))
        val lp = kb.layoutParams
        if (lp != null && lp.height != targetH) {
            lp.height = targetH
            kb.layoutParams = lp
            inputViewRoot?.requestLayout()
        }
    }

    override fun onEvaluateInputViewShown(): Boolean {
        // 白名单应用关闭「英文按键键盘」时不主动显示任何软键盘，让容器/应用自己的键盘接管。
        if (whitelistHost && !whitelistRawKeyboard) return false
        return forceShowSoft || super.onEvaluateInputViewShown()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        // 只显示候选条、不显示软键盘时：向应用声明「没有可见/占用区域」，
        // 只保留窗口自身可点（TOUCHABLE_INSETS_FRAME），避免应用被顶起或布局抖动。
        val softShown = isShowInputRequested && onEvaluateInputViewShown()
        if (!softShown) {
            val decor = window?.window?.decorView
            val h = max(1, decor?.height ?: 0)
            outInsets.contentTopInsets = h
            outInsets.visibleTopInsets = h
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_FRAME
        }
    }

    private fun isHardwareKeyboardActive(): Boolean {
        val cfg = resources.configuration
        return cfg.keyboard != Configuration.KEYBOARD_NOKEYS &&
            cfg.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES
    }

    private var updatingBar = false

    private fun updateBarVisibility() {
        // 防止在 onFinishInputView 等框架回调里同步调用 setCandidatesViewShown 被重入
        if (updatingBar) return
        updatingBar = true
        try {
            updateBarVisibilityInner()
        } finally {
            updatingBar = false
        }
    }

    private fun hideAllOverlays() {
        hidingOverlays = true
        try {
            clearNextWords()
            uiHandler.removeCallbacks(caretLayoutRunnable)
            caretLayoutScheduled = false
            caretLayoutForce = false
            floatingBar?.hide()
            caretWindow?.release()
            compositionMaxWidth = 0
            compositionLeftLocked = null
            caretWindow?.view?.minActiveWidth = 0f
        } finally {
            hidingOverlays = false
        }
        caretHasPos = false
        caretUsedAnchor = false
        cancelAnchorWait()
        stopAnchorPoll()
        textAnchorDirty = true
    }

    private fun scheduleCaretLayout(force: Boolean) {
        if (hostMutationDepth > 0) return
        caretLayoutForce = caretLayoutForce || force
        if (caretLayoutScheduled) return
        caretLayoutScheduled = true
        uiHandler.post(caretLayoutRunnable)
    }

    private fun cancelScheduledCaretLayout() {
        uiHandler.removeCallbacks(caretLayoutRunnable)
        caretLayoutScheduled = false
        caretLayoutForce = false
    }

    private fun updateBarVisibilityInner() {
        // 白名单应用：不显示任何轻输入悬浮窗/候选条，软键盘只可能是无候选的英文按键键盘。
        if (whitelistHost) {
            collapsePanel()
            usingOverlay = false
            barWindowShown = false
            hideAllOverlays()
            try {
                setCandidatesViewShown(false)
            } catch (_: Throwable) {
            }
            if (softShown || isInputViewShown) refreshSoftKeyboard()
            return
        }
        // 软键盘正在显示：候选条嵌在键盘顶部，隐藏悬浮标签/候选窗和框架 candidates view
        if (softShown || isInputViewShown) {
            collapsePanel()
            usingOverlay = false
            barWindowShown = false
            hideAllOverlays()
            try {
                setCandidatesViewShown(false)
            } catch (_: Throwable) {
            }
            refreshSoftKeyboard()
            renderBar()
            return
        }
        val want = inputActive && isHardwareKeyboardActive()
        Log.i(TAG, "updateBarVisibility inst=$inst want=$want soft=$softShown overlayPerm=${Settings.canDrawOverlays(this)} usingOverlay=$usingOverlay barWindowShown=$barWindowShown")
        if (want && !overlayFailed && Settings.canDrawOverlays(this)) {
            if (floatingBar == null) floatingBar = FloatingCandidateBar(this, stripListener)
            if (caretWindow == null) caretWindow = CaretCandidateWindow(this, stripListener)
            usingOverlay = true
            barWindowShown = true
            try {
                setCandidatesViewShown(false)
            } catch (_: Throwable) {
            }
            renderBar()
            return
        }
        usingOverlay = false
        collapsePanel()
        hideAllOverlays()
        if (want) {
            if (stripView == null || stripView?.parent == null) {
                val nv = CandidateStripView(this, stripListener, draggable = false)
                stripView = nv
                setCandidatesView(nv)
            }
            setCandidatesViewShown(true)
            barWindowShown = true
        } else {
            try {
                setCandidatesViewShown(false)
            } catch (_: Throwable) {
            }
            barWindowShown = false
        }
        renderBar()
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        Log.i(TAG, "onWindowHidden inst=$inst usingOverlay=$usingOverlay")
        if (!usingOverlay) barWindowShown = false
    }

    private fun buildStripState(): CandidateStripView.State {
        val slice = if (candidates.isEmpty()) {
            emptyList()
        } else {
            val from = page * PAGE_SIZE
            val to = minOf(candidates.size, from + PAGE_SIZE)
            if (from >= to) emptyList() else candidates.subList(from, to).map { it.text }
        }
        val pageCount = if (candidates.isEmpty()) 1 else (candidates.size + PAGE_SIZE - 1) / PAGE_SIZE
        val manage = if (manageCandidate in slice.indices) manageCandidate else -1
        val nextWords = if (raw.isEmpty() && candidates.isEmpty() && nextSuggestions.isNotEmpty()) {
            nextSuggestions.map { it.display }
        } else {
            emptyList()
        }
        return CandidateStripView.State(
            chineseMode = chineseMode,
            composing = raw.toString(),
            candidates = slice,
            page = page,
            pageCount = pageCount,
            total = candidates.size,
            expanded = panelExpanded,
            capsLock = capsLock,
            showPreedit = !hostProfile.preeditInHost && !(softShown || isInputViewShown),
            composingCursor = rawCursor,
            focus = focusIndex.coerceIn(0, PAGE_SIZE - 1),
            manageIndex = manage,
            nextWords = nextWords
        )
    }

    /**
     * 把所有可见宿主刷新一次：
     *  - 软键盘显示：只更新键盘顶部候选条（隐藏两个悬浮窗）
     *  - 外接键盘输入中：隐藏空闲小标签，更新并定位输入框附近的候选窗
     *  - 外接键盘空闲：隐藏候选窗，显示（或保留）可拖动小标签
     *  - 无悬浮窗权限：回退框架 candidates view
     */
    private fun renderBar() {
        // 白名单内没有候选/预编辑可画，直接跳过整条渲染路径，避免任何悬浮窗被重新显示。
        if (whitelistHost) {
            keyboardStrip?.visibility = View.GONE
            return
        }
        val r = raw.toString()
        // 状态机守卫：候选还没对上当前 raw 时保持上一帧完整候选条，绝不先渲染旧候选/空候选再刷新，
        // 避免每键出现「旧宽度/旧候选 → 新宽度/新候选」两阶段变化和窗口闪烁。
        // 只有 raw 为空（取消/上屏/清空）才允许立即进入空闲态。
        if (r.isNotEmpty() && candidatesRaw != r) return
        val activeNow = r.isNotEmpty() || candidates.isNotEmpty() || nextSuggestions.isNotEmpty()
        val wasActive = panelHadContent
        // 组字结束后（上屏 / 取消 / 清空）自动收起扩展面板；空闲时手动展开的面板保持打开
        if (panelExpanded && panelHadContent && !activeNow && !suppressPanelAutoCollapse) collapsePanel()
        panelHadContent = activeNow
        // 这一段组字刚结束（上屏/取消/退格清空）：旧锚点可能还停在上一处光标，标脏并重新向宿主请求
        if (wasActive && !activeNow) invalidateAnchor(true)
        if (!activeNow) {
            compositionMaxWidth = 0
            compositionLeftLocked = null
            probeBudget = 0
        }
        val st = buildStripState()
        val soft = softShown || isInputViewShown
        if (soft) {
            keyboardStrip?.setState(st)
        } else if (usingOverlay) {
            if (activeNow) {
                if (floatingBar?.isShown() == true) floatingBar?.hide()
                val cw = caretWindow
                if (cw != null) {
                    cw.view.setState(st)
                    if (inputActive) {
                        layoutCaretWindow(cw, force = false)
                    } else {
                        cw.hide()
                    }
                }
            } else {
                stopAnchorPoll()
                uiHandler.removeCallbacks(caretLayoutRunnable)
                caretLayoutScheduled = false
                caretWindow?.view?.minActiveWidth = 0f
                caretWindow?.hide()
                caretHasPos = false
                caretUsedAnchor = false
                caretAnchor = null
                caretAboveLocked = null
                val fb = floatingBar
                if (fb != null) {
                    if (!fb.isShown() && inputActive) fb.show()
                    fb.view.setState(st)
                    fb.onStateChanged()
                }
            }
        } else {
            stripView?.setState(st)
        }
        if (panelExpanded) {
            if (panelWindow?.isShown() == true) {
                updatePanelState()
                repositionPanel()
            }
        } else {
            panelWindow?.hide()
        }
    }

    // ---------------- 光标锚点 → 候选窗位置 ----------------

    private fun requestCursorMonitor() {
        if (whitelistHost) return
        try {
            currentInputConnection?.requestCursorUpdates(InputConnection.CURSOR_UPDATE_MONITOR)
            cursorMonitorRequested = true
        } catch (_: Throwable) {
        }
    }

    private fun cancelAnchorWait() {
        anchorWaitSince = 0L
        uiHandler.removeCallbacks(anchorRetryRunnable)
    }

    private fun startAnchorPoll() {
        uiHandler.removeCallbacks(anchorPollRunnable)
        if (!hostProfile.cursorAnchor || hostAnchorAbsentThisInput) return
        uiHandler.postDelayed(anchorPollRunnable, ANCHOR_POLL_MS)
    }

    private fun stopAnchorPoll() {
        uiHandler.removeCallbacks(anchorPollRunnable)
    }

    /** 光标/选区/上屏位置变化后调用：标记锚点需要刷新，但保留上一有效锚点继续定位。 */
    private fun invalidateAnchor(requestUpdate: Boolean) {
        textAnchorDirty = true
        cancelAnchorWait()
        if (requestUpdate) requestCursorMonitor()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        // 先记录宿主真实选区/组合区（只写几个 Int，无分配/无日志），
        // 批量事务内也记录，事务结束后可立即用于把组字光标放进组合区内部。
        hostSelStart = newSelStart
        hostSelEnd = newSelEnd
        hostCompStart = candidatesStart
        hostCompEnd = candidatesEnd
        if (whitelistHost) return
        // 我们在批量编辑事务内部（setComposingText / commitText / endBatchEdit）触发的同步回调：
        // 统一等事务结束后的状态机渲染，避免宿主中途回调把旧 raw/旧候选重新显示出来。
        if (hostMutationDepth > 0) return
        val changed = newSelStart != oldSelStart || newSelEnd != oldSelEnd ||
            candidatesStart != candidatesEnd
        // 组字期间宿主会随 setComposingText / 重绘频繁回调选区，且不同输入框上报的 composing 区间并不一致。
        // 此时只同步合法选区内的光标并请求刷新光标锚点，绝不标脏或丢弃上一有效锚点
        // （避免短暂空窗把候选窗丢到屏幕底部）。
        if (composing && raw.isNotEmpty()) {
            syncRawCursorFromHost(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
            if (changed || textAnchorDirty) requestCursorMonitor()
            return
        }
        if (!changed) return
        // 刚上屏后宿主可能异步补发一次选区回调：短暂窗口内不撤销刚算出的下一词。
        if (nextSuggestions.isNotEmpty() && SystemClock.uptimeMillis() < nextWordSelectionGuardUntil) {
            Log.d(TAG, "selection changed after commit -> keep next words")
            return
        }
        // 空闲态移动光标 / 切换输入框：旧上下文搭配不再可信
        lastContextKey = null
        val hadNext = clearNextWords()
        invalidateAnchor(true)
        if (hadNext) renderBar()
        Log.d(TAG, "selection changed -> anchor refresh sel=$newSelStart..$newSelEnd cmp=$candidatesStart..$candidatesEnd raw=${raw.length}")
    }

    override fun onUpdateCursorAnchorInfo(cursorAnchorInfo: CursorAnchorInfo?) {
        super.onUpdateCursorAnchorInfo(cursorAnchorInfo)
        if (whitelistHost) return
        if (cursorAnchorInfo == null) return
        val ta = parseTextAnchor(cursorAnchorInfo) ?: return
        val old = textAnchor
        val wasDirty = textAnchorDirty
        textAnchor = ta
        textAnchorDirty = false
        receivedAnchorThisInput = true
        hostAnchorAbsentThisInput = false
        val hc = hostCompat
        if (hc != null) {
            val np = hc.recordAnchorReceived(hostKey, hostProfile)
            if (np != hostProfile) {
                hostProfile = np
                Log.i(TAG, "host compat anchor received -> key=$hostKey anchor=${np.cursorAnchor} preedit=${np.preeditInHost}")
            }
        }
        cancelAnchorWait()
        if (hostMutationDepth > 0) return
        if (usingOverlay && !softShown && !isInputViewShown && hasCaretContent()) {
            val cw = caretWindow ?: return
            val needAnchor = wasDirty || !caretUsedAnchor || old == null
            // 和「上次定位用的锚点」比较而不是上一帧锚点：滚动/惯性滚动时每帧只移动几像素，
            // 逐帧比较永远达不到阈值；和定位锚点累计比较才能持续跟随页面。
            val ref = caretAnchor
            val moved = ref != null && anchorMovedSignificantly(ref, ta)
            if (!cw.isShown() || !caretHasPos || needAnchor || moved) {
                // 锚点回调可能一帧内来多次：合并到下一帧只做一次窗口更新
                scheduleCaretLayout(force = true)
            }
        }
    }

    private fun parseTextAnchor(info: CursorAnchorInfo): TextAnchor? {
        return try {
            val m = info.matrix
            val ih = info.insertionMarkerHorizontal
            val it = info.insertionMarkerTop
            val ib = info.insertionMarkerBottom
            var caretXv = Float.NaN
            var lineTop = Float.NaN
            var lineBottom = Float.NaN
            if (!ih.isNaN() && !it.isNaN() && !ib.isNaN()) {
                val pts = floatArrayOf(ih, it, ih, ib)
                m.mapPoints(pts)
                caretXv = pts[0]
                lineTop = pts[1]
                lineBottom = pts[3]
            }
            // 组字起点：同一段拼音输入过程中位置固定，候选框不会跟着光标逐字右移
            var compLeft = Float.NaN
            val cs = info.composingTextStart
            if (cs >= 0) {
                val cb = info.getCharacterBounds(cs)
                if (cb != null && cb.width() >= 0f) {
                    val rr = RectF(cb)
                    m.mapRect(rr)
                    compLeft = rr.left
                }
            }
            if (caretXv.isNaN()) {
                val ss = info.selectionStart
                if (ss >= 0) {
                    val cb = info.getCharacterBounds(ss)
                    if (cb != null) {
                        val pts = floatArrayOf(cb.left, cb.top, cb.left, cb.bottom)
                        m.mapPoints(pts)
                        caretXv = pts[0]
                        lineTop = pts[1]
                        lineBottom = pts[3]
                    }
                }
            }
            if (caretXv.isNaN()) return null
            var ed: RectF? = null
            try {
                val eb = info.editorBoundsInfo?.editorBounds
                if (eb != null && eb.width() > 0f && eb.height() > 0f) {
                    val rr = RectF(eb)
                    m.mapRect(rr)
                    ed = rr
                }
            } catch (_: Throwable) {
            }
            TextAnchor(
                caretX = caretXv,
                anchorX = if (!compLeft.isNaN()) compLeft else caretXv,
                lineTop = lineTop,
                lineBottom = lineBottom,
                editor = ed
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun anchorMovedSignificantly(a: TextAnchor, b: TextAnchor): Boolean {
        // 大编辑框（整页文档/笔记）边界可能完全不变，但光标行会移动：优先比较光标行坐标
        if (!a.lineTop.isNaN() && !a.lineBottom.isNaN() && !b.lineTop.isNaN() && !b.lineBottom.isNaN()) {
            if (abs(a.lineTop - b.lineTop) > dp(8) || abs(a.lineBottom - b.lineBottom) > dp(8)) return true
        } else if (!a.lineBottom.isNaN() && !b.lineBottom.isNaN()) {
            if (abs(a.lineBottom - b.lineBottom) > dp(8)) return true
        }
        val ea = a.editor
        val eb = b.editor
        return if (ea != null && eb != null) {
            abs(ea.top - eb.top) > dp(8) || abs(ea.bottom - eb.bottom) > dp(8) || abs(ea.left - eb.left) > dp(8)
        } else {
            false
        }
    }

    private fun screenMetrics(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(WindowManager::class.java)
            val b = wm.currentWindowMetrics.bounds
            Pair(b.width(), b.height())
        } catch (_: Throwable) {
            val dm = resources.displayMetrics
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun screenInsets(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(WindowManager::class.java)
            val ins = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            Pair(ins.top, ins.bottom)
        } catch (_: Throwable) {
            Pair(0, 0)
        }
    }

    /** 返回 [x, y, usedAnchor(0/1), above(0/1)]。anchor 为 null 时只能使用底部兜底位置。 */
    private fun computeCaretGeometry(
        w: Int,
        h: Int,
        screenW: Int,
        screenH: Int,
        anchor: TextAnchor?
    ): IntArray {
        val insets = screenInsets()
        val margin = dp(8)
        val gap = dp(10)
        val topLimit = insets.first + dp(6)
        val bottomLimit = screenH - insets.second - dp(6)
        val a = anchor
        if (a == null) {
            return intArrayOf(
                ((screenW - w) / 2).coerceAtLeast(margin),
                (screenH - insets.second - h - dp(12)).coerceAtLeast(topLimit),
                0,
                0
            )
        }
        // 水平：候选框左缘对齐组字起点（留一点内缩），并限制在屏幕安全区内
        var x = (a.anchorX - dp(10)).toInt()
        x = x.coerceIn(margin, max(margin, screenW - w - margin))
        // 垂直：默认放在光标行下方，放不下才放上方；同一次组字记录上下侧并加滞回，
        // 滚动/行高微小变化时不会因为几像素反复在上下两侧翻转。
        var y = -1
        var usedAbove = false
        if (!a.lineTop.isNaN() && !a.lineBottom.isNaN()) {
            val below = a.lineBottom.toInt() + gap
            val above = a.lineTop.toInt() - gap - h
            val belowFits = below + h <= bottomLimit
            val aboveFits = above >= topLimit
            val locked = caretAboveLocked
            val preferAbove = when {
                !belowFits && aboveFits -> true
                belowFits && !aboveFits -> false
                belowFits && aboveFits -> locked ?: false
                else -> locked ?: (a.lineTop > screenH * 0.5f)
            }
            y = if (preferAbove) above else below
            usedAbove = preferAbove
        }
        if (y < 0) {
            val ed = a.editor
            if (ed != null && ed.width() > 0f && ed.height() > 0f) {
                val below = ed.bottom.toInt() + gap
                if (below + h <= bottomLimit) {
                    y = below
                    usedAbove = false
                } else {
                    val above = ed.top.toInt() - gap - h
                    if (above >= topLimit) {
                        y = above
                        usedAbove = true
                    }
                }
            }
        }
        if (y < 0) {
            y = (screenH - insets.second - h - dp(12)).coerceAtLeast(topLimit)
            usedAbove = false
        }
        y = y.coerceIn(topLimit, max(topLimit, bottomLimit - h))
        return intArrayOf(x, y, 1, if (usedAbove) 1 else 0)
    }

    /**
     * 还没有任何锚点时短等新锚点（通常 1~2 帧内随 onUpdateCursorAnchorInfo 到达），
     * 到达即定位；超时才允许底部兜底，避免候选窗先闪到底部再跳回输入区域。
     */
    private fun waitForAnchor() {
        val now = SystemClock.uptimeMillis()
        if (anchorWaitSince == 0L) anchorWaitSince = now
        val elapsed = now - anchorWaitSince
        if (elapsed >= ANCHOR_WAIT_TIMEOUT_MS) {
            anchorWaitSince = 0L
            // 宿主确实不报锚点：本次输入后续按键直接走稳定兜底，连续两次输入确认后持久化到兼容档案
            hostAnchorAbsentThisInput = true
            val hc = hostCompat
            if (hc != null) {
                val np = hc.recordAnchorTimeout(hostKey, hostProfile)
                if (np != hostProfile) {
                    hostProfile = np
                    Log.i(TAG, "host compat anchor timeout -> key=$hostKey anchor=${np.cursorAnchor}")
                }
            }
            Log.i(TAG, "cursor anchor timeout ${elapsed}ms received=$receivedAnchorThisInput -> stable fallback")
            if (textAnchor == null) {
                val cw = caretWindow
                if (cw != null && hasCaretContent() && usingOverlay && !softShown && !isInputViewShown) {
                    layoutCaretWindow(cw, force = true, allowFallback = true)
                }
            }
            return
        }
        requestCursorMonitor()
        uiHandler.removeCallbacks(anchorRetryRunnable)
        uiHandler.postDelayed(anchorRetryRunnable, ANCHOR_RETRY_MS)
    }

    /**
     * 定位并显示候选窗。
     *  - 一段组字期间左缘锚点锁在组字起点 / 输入框上，不会跟着光标逐字右移；
     *  - 卡片宽度按候选内容自然宽度紧凑排布，同一次组字内只增不减，不逐键左右伸缩；
     *  - 宿主没有锚点等待期间绝不隐藏已显示的候选窗；已知不支持锚点的宿主（WPS）直接稳定兜底；
     *  - 只有尺寸/位置/锚点实际变化或 force=true 时才触发 WindowManager 更新。
     */
    private fun layoutCaretWindow(cw: CaretCandidateWindow, force: Boolean, allowFallback: Boolean = false) {
        if (!usingOverlay || !hasCaretContent()) return
        if (raw.isEmpty()) {
            layoutNextWordWindow(cw, force)
            return
        }
        if (candidatesRaw != raw.toString()) return
        val anchor = textAnchor
        val fallbackImmediate = allowFallback || !hostProfile.cursorAnchor || hostAnchorAbsentThisInput
        if (anchor == null && !fallbackImmediate) {
            // 关键：这里不再把已显示的候选窗 hide() 掉再等 90ms 重显（旧版闪烁根因）。
            waitForAnchor()
            return
        }
        if (anchor != null) cancelAnchorWait()
        val screen = screenMetrics()
        val maxW = screen.first - dp(12)
        cw.view.minActiveWidth = compositionMaxWidth.toFloat()
        val desiredW = cw.desiredWidth(maxW)
        if (desiredW > compositionMaxWidth) compositionMaxWidth = desiredW
        cw.view.minActiveWidth = compositionMaxWidth.toFloat()
        val w = compositionMaxWidth.coerceAtLeast(1)
        val h = cw.desiredHeight()
        if (w <= 0 || h <= 0) return
        val geo = computeCaretGeometry(w, h, screen.first, screen.second, anchor)
        var x = geo[0]
        val y = geo[1]
        val usedAnchor = geo[2] == 1
        val above = geo[3] == 1
        if (anchor == null) {
            // 兜底态锁定左缘：同一段组字里宽度增长只向右延伸，不再因为重新居中而左右乱跳
            val margin = dp(8)
            val maxX = max(margin, screen.first - w - margin)
            val locked = compositionLeftLocked
            x = if (locked != null) locked.coerceIn(margin, maxX) else {
                val init = x.coerceIn(margin, maxX)
                compositionLeftLocked = init
                init
            }
        }
        if (caretHasPos && !force && caretUsedAnchor && !usedAnchor) return
        if (caretHasPos && cw.isShown() && caretX == x && caretY == y && caretW == w && caretH == h) {
            caretUsedAnchor = usedAnchor
            caretAnchor = if (usedAnchor) anchor else null
            caretAboveLocked = if (usedAnchor) above else null
            return
        }
        val ok = if (cw.isShown()) {
            cw.moveTo(x, y, w, h)
            true
        } else {
            cw.show(x, y, w, h)
        }
        if (ok) {
            caretHasPos = true
            caretUsedAnchor = usedAnchor
            caretAnchor = if (usedAnchor) anchor else null
            caretAboveLocked = if (usedAnchor) above else null
            caretX = x
            caretY = y
            caretW = w
            caretH = h
            startAnchorPoll()
            Log.d(TAG, "caret layout x=$x y=$y w=$w h=$h anchor=$usedAnchor above=$above force=$force raw=${raw.length}")
        } else {
            stopAnchorPoll()
            overlayFailed = true
            caretHasPos = false
            caretAnchor = null
            uiHandler.post {
                if (inputActive) updateBarVisibility()
            }
        }
    }

    /**
     * 下一词联想条定位：不沿用组字期间只增不减的宽度锁，按当前建议自然宽度紧凑显示；
     * 上屏后必须等新光标锚点到达（textAnchorDirty=false）再显示，不在旧位置闪烁。
     */
    private fun layoutNextWordWindow(cw: CaretCandidateWindow, force: Boolean) {
        if (nextSuggestions.isEmpty() || textAnchorDirty) return
        val anchor = textAnchor ?: return
        val screen = screenMetrics()
        val maxW = screen.first - dp(12)
        cw.view.minActiveWidth = 0f
        val w = cw.desiredWidth(maxW).coerceAtLeast(1)
        val h = cw.desiredHeight()
        if (h <= 0) return
        val geo = computeCaretGeometry(w, h, screen.first, screen.second, anchor)
        val x = geo[0]
        val y = geo[1]
        val usedAnchor = geo[2] == 1
        val above = geo[3] == 1
        if (caretHasPos && cw.isShown() && caretX == x && caretY == y && caretW == w && caretH == h) {
            caretUsedAnchor = usedAnchor
            caretAnchor = if (usedAnchor) anchor else null
            caretAboveLocked = if (usedAnchor) above else null
            return
        }
        val ok = if (cw.isShown()) {
            cw.moveTo(x, y, w, h)
            true
        } else {
            cw.show(x, y, w, h)
        }
        if (ok) {
            caretHasPos = true
            caretUsedAnchor = usedAnchor
            caretAnchor = if (usedAnchor) anchor else null
            caretAboveLocked = if (usedAnchor) above else null
            caretX = x
            caretY = y
            caretW = w
            caretH = h
            startAnchorPoll()
            Log.d(TAG, "next word layout x=$x y=$y w=$w h=$h anchor=$usedAnchor above=$above force=$force")
        } else {
            stopAnchorPoll()
            overlayFailed = true
            caretHasPos = false
            caretAnchor = null
            uiHandler.post {
                if (inputActive) updateBarVisibility()
            }
        }
    }

    // ---------------- 扩展面板 ----------------

    private class PanelAnchor(
        val centerX: Int, val top: Int, val bottom: Int, val width: Int, val preferAbove: Boolean
    )

    private fun collapsePanel() {
        if (!panelExpanded) return
        panelExpanded = false
        panelPage = ExpandedPanelView.Page.MAIN
        panelCandPage = 0
        panelWindow?.hide()
    }

    private fun setPanelExpanded(expand: Boolean) {
        if (!inputActive) return
        if (expand) {
            if (!Settings.canDrawOverlays(this) || overlayFailed) return
            panelExpanded = true
            panelCandPage = 0
            // 组字中（或刚打字、候选即将返回）展开时默认进入「候选」网格；空闲时默认「常用」页。
            panelPage = if (composing || raw.isNotEmpty()) {
                ExpandedPanelView.Page.CANDIDATE
            } else {
                ExpandedPanelView.Page.MAIN
            }
            panelClipItems = if (isClipboardEnabled()) (clipStore?.all() ?: emptyList()) else emptyList()
            panelPhrases = phraseStore?.load() ?: emptyList()
            renderBar()
            val a = panelAnchor()
            if (a == null) {
                panelExpanded = false
                renderBar()
                return
            }
            if (panelWindow == null) panelWindow = FloatingPanelWindow(this, panelListener)
            updatePanelState()
            panelWindow?.show(a.centerX, a.top, a.bottom, a.width, a.preferAbove)
            Log.i(TAG, "panel expanded at cx=${a.centerX} top=${a.top} bottom=${a.bottom} w=${a.width} page=$panelPage")
        } else {
            panelExpanded = false
            panelPage = ExpandedPanelView.Page.MAIN
            panelCandPage = 0
            panelWindow?.hide()
            renderBar()
        }
    }

    private fun updatePanelState() {
        val soft = softShown || isInputViewShown
        val dark = LiteTheme.isDark(this)
        val accent = LiteTheme.current(this).themed(dark)
        val showCandidates = panelPage == ExpandedPanelView.Page.CANDIDATE
        val gridCandidates = if (showCandidates) {
            val list = ArrayList<String>(candidates.size)
            for (c in candidates) list.add(c.text)
            list
        } else {
            emptyList()
        }
        if (showCandidates) panelCandPage = CandidateGridPolicy.clampPage(panelCandPage, gridCandidates.size)
        panelWindow?.setState(
            ExpandedPanelView.State(
                chineseMode = chineseMode,
                mergedLayout = !resolveSplitLayout(),
                softShowing = soft,
                page = panelPage,
                phrases = panelPhrases,
                clipboard = panelClipItems,
                clipboardEnabled = isClipboardEnabled(),
                candidates = gridCandidates,
                candidatePage = panelCandPage,
                accent = accent.primary,
                dark = dark
            )
        )
    }

    private fun panelAnchor(): PanelAnchor? {
        if (softShown || isInputViewShown) {
            val v = keyboardStrip ?: return null
            val a = v.anchor() ?: return null
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            return PanelAnchor(
                centerX = loc[0] + ((a.left + a.right) / 2f).toInt(),
                top = loc[1] + a.top.toInt(),
                bottom = loc[1] + a.bottom.toInt(),
                width = (a.right - a.left).toInt(),
                preferAbove = true
            )
        }
        if (usingOverlay) {
            val activeNow = raw.isNotEmpty() || candidates.isNotEmpty() || nextSuggestions.isNotEmpty()
            if (activeNow) {
                val a = caretWindow?.anchor() ?: return null
                return PanelAnchor(a.centerX, a.top, a.bottom, a.width, a.preferAbove)
            }
            val a = floatingBar?.anchor() ?: return null
            return PanelAnchor(a.centerX, a.top, a.bottom, a.width, a.preferAbove)
        }
        return null
    }

    private fun repositionPanel() {
        if (!panelExpanded) return
        val a = panelAnchor() ?: return
        val pw = panelWindow ?: return
        if (!pw.isShown()) {
            updatePanelState()
            pw.show(a.centerX, a.top, a.bottom, a.width, a.preferAbove)
        } else {
            pw.reposition(a.centerX, a.top, a.bottom, a.width, a.preferAbove)
        }
    }

    // ---------------- 候选管理（长按 / 鼠标右键：置顶、删除、复制） ----------------

    private fun openCandidateManage(indexInPage: Int) {
        if (!composing || candidates.isEmpty()) return
        val idx = page * PAGE_SIZE + indexInPage
        if (indexInPage !in 0 until PAGE_SIZE || idx !in candidates.indices) return
        if (manageCandidate == indexInPage) return
        manageCandidate = indexInPage
        renderBar()
    }

    private fun managedCandidate(local: Int): PinyinEngine.Candidate? {
        if (local !in 0 until PAGE_SIZE) return null
        return candidates.getOrNull(page * PAGE_SIZE + local)
    }

    private fun cancelCandidateManage() {
        if (manageCandidate < 0) return
        manageCandidate = -1
        renderBar()
    }

    /** 置顶：写为该拼音的优先候选（同时写完整拼音 key），并计一次用户词频。 */
    private fun pinCandidateAt(local: Int) {
        val c = managedCandidate(local)
        if (c == null) {
            cancelCandidateManage()
            return
        }
        manageCandidate = -1
        if (learningSuspended()) {
            showLearningPausedToast()
            renderBar()
            return
        }
        val rawKey = raw.toString()
        val key = c.key.ifEmpty { rawKey }
        val ud = userDict
        if (ud != null && rawKey.isNotEmpty() && key.isNotEmpty()) {
            ud.setPreferred(rawKey, c.text)
            if (key != rawKey) ud.setPreferred(key, c.text)
            ud.addOrIncrement(c.text, key)
            ud.removeBlocked(c.text, key)
            if (rawKey != key) ud.removeBlocked(c.text, rawKey)
        }
        try {
            Toast.makeText(this, "已置顶：${c.text}", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "pin candidate '${c.text}' raw='$rawKey' key='$key'")
        recompute(resetPage = true)
    }

    /**
     * 删除（屏蔽）候选：记录到用户词库的 B 行，候选引擎最终出口过滤；
     * 同时清掉指向它的首选记忆与用户词频，之后不再主动冒出来，可在设置页恢复。
     */
    private fun deleteCandidateAt(local: Int) {
        val c = managedCandidate(local)
        if (c == null) {
            cancelCandidateManage()
            return
        }
        val rawKey = raw.toString()
        val key = c.key.ifEmpty { rawKey }
        manageCandidate = -1
        val ud = userDict
        if (ud != null && key.isNotEmpty()) {
            ud.addBlocked(c.text, key)
            if (ud.preferred(rawKey) == c.text) ud.removePreferred(rawKey)
            if (key != rawKey && ud.preferred(key) == c.text) ud.removePreferred(key)
            ud.removeWord(c.text, key)
        }
        try {
            Toast.makeText(this, "已删除候选：${c.text}", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "delete candidate '${c.text}' raw='$rawKey' key='$key'")
        recompute(resetPage = true)
    }

    /** 复制候选文字到系统剪贴板。 */
    private fun copyCandidateAt(local: Int) {
        val c = managedCandidate(local)
        if (c == null) {
            cancelCandidateManage()
            return
        }
        manageCandidate = -1
        var ok = false
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("候选词", c.text))
                ok = true
            }
        } catch (_: Throwable) {
        }
        // 复制不改变组字/候选，只恢复正常候选条
        renderBar()
        try {
            Toast.makeText(this, if (ok) "已复制：${c.text}" else "复制失败", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "copy candidate '${c.text}' ok=$ok")
    }

    /** 收藏当前首选词：写入本地用户词库并设为该拼音的优先候选。 */
    private fun favoriteFirstCandidate() {
        ensureFreshSync()
        if (!composing || candidates.isEmpty()) return
        if (learningSuspended()) {
            showLearningPausedToast()
            return
        }
        // 收藏「当前页」的第一个候选（翻到第 2 页时收藏的就是第 2 页的首选词）
        val idx = page * PAGE_SIZE
        val c = candidates.getOrNull(idx) ?: return
        val key = raw.toString()
        userDict?.addOrIncrement(c.text, key, 5)
        userDict?.setPreferred(key, c.text)
        try {
            Toast.makeText(this, "已收藏：${c.text}", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "favorite '$key' -> ${c.text}")
        recompute(resetPage = true)
    }

    // ---------------- 输入会话回调 ----------------

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        val info = attribute ?: currentInputEditorInfo
        val pkg = info?.packageName
        val itype = info?.inputType ?: 0
        hostImeOptions = info?.imeOptions ?: 0
        val newKey = hostCompat?.keyOf(pkg, itype) ?: "$pkg|$itype"
        val sameHost = inputActive && newKey == hostKey
        // 宿主变化时才查一次包名（读缓存快照，不查 PackageManager），之后按键/候选路径只读布尔。
        hostPkg = pkg.orEmpty()
        whitelistHost = whitelistSnapshot.isWhitelisted(pkg)
        whitelistRawKeyboard = whitelistSnapshot.showRawKeyboard(pkg)
        if (sameHost) {
            if (whitelistHost) {
                releaseWhitelistState()
                keyboardLayer = LAYER_LETTERS
                shiftOn = false
                capsLock = false
                refreshSoftKeyboard()
                updateBarVisibility()
                Log.i(TAG, "onStartInput same-host whitelist restarting=$restarting pkg=$pkg")
                return
            }
            // 同一输入框 restart（部分宿主每次提交/重绘都会触发）：保留候选窗、锚点与宿主兼容档案，
            // 只清掉已经失效的组字草稿；绝不在这里 hide/remove/re-add 悬浮窗，避免输入时反复闪烁。
            if (learningSuspended() && clearNextWords()) renderBar()
            collapsePanel()
            val hadComposition = raw.isNotEmpty() || candidates.isNotEmpty()
            if (hadComposition) {
                resetHostSelection()
                raw.setLength(0)
                rawCursor = 0
                focusIndex = 0
                composing = false
                candidates = emptyList()
                candidatesRaw = ""
                page = 0
                candidateGen++
                resetSession()
                shiftDownAlone = false
                compositionMaxWidth = 0
                compositionLeftLocked = null
                probeBudget = 0
                caretHasPos = false
                caretUsedAnchor = false
                caretAnchor = null
                caretAboveLocked = null
                cancelAnchorWait()
                stopAnchorPoll()
                cancelScheduledCaretLayout()
                caretWindow?.view?.minActiveWidth = 0f
                renderBar()
            }
            lastContextKey = null
            keyboardLayer = LAYER_LETTERS
            shiftOn = false
            capsLock = false
            refreshSoftKeyboard()
            requestCursorMonitor()
            Log.i(TAG, "onStartInput same-host restarting=$restarting pkg=$pkg type=0x${itype.toString(16)} hadComp=$hadComposition")
            return
        }
        collapsePanel()
        inputActive = true
        keyboardLayer = LAYER_LETTERS
        shiftOn = false
        capsLock = false
        textAnchor = null
        textAnchorDirty = true
        receivedAnchorThisInput = false
        hostAnchorAbsentThisInput = false
        caretAnchor = null
        caretAboveLocked = null
        cancelAnchorWait()
        cancelScheduledCaretLayout()
        cursorMonitorRequested = false
        hostKey = newKey
        hostInputType = itype
        hostProfile = hostCompat?.resolve(pkg, itype) ?: HostCompat.Profile()
        compositionMaxWidth = 0
        compositionLeftLocked = null
        probeBudget = 0
        clearState()
        openDoubleQuote = true
        openSingleQuote = true
        if (whitelistHost) releaseWhitelistState()
        refreshSoftKeyboard()
        updateBarVisibility()
        if (!whitelistHost) requestCursorMonitor()
        Log.i(TAG, "onStartInput inst=$inst pkg=$pkg type=0x${itype.toString(16)} restarting=$restarting hw=${isHardwareKeyboardActive()} hostKey=$hostKey whitelist=$whitelistHost rawKb=$whitelistRawKeyboard preeditInHost=${hostProfile.preeditInHost} anchor=${hostProfile.cursorAnchor} known=${hostProfile.known}")
    }

    override fun onFinishInput() {
        super.onFinishInput()
        collapsePanel()
        whitelistHost = false
        whitelistRawKeyboard = false
        hostPkg = ""
        hostImeOptions = 0
        inputActive = false
        pendingSoftShow = false
        forceShowSoft = false
        softShown = false
        barWindowShown = false
        keyboardLayer = LAYER_LETTERS
        shiftOn = false
        capsLock = false
        textAnchor = null
        textAnchorDirty = true
        receivedAnchorThisInput = false
        hostAnchorAbsentThisInput = false
        caretAnchor = null
        caretAboveLocked = null
        cancelAnchorWait()
        cancelScheduledCaretLayout()
        cursorMonitorRequested = false
        compositionMaxWidth = 0
        compositionLeftLocked = null
        clearState()
        usingOverlay = false
        hideAllOverlays()
        try {
            setCandidatesViewShown(false)
        } catch (_: Throwable) {
        }
        Log.i(TAG, "onFinishInput inst=$inst")
    }

    override fun onStartCandidatesView(info: EditorInfo?, restarting: Boolean) {
        super.onStartCandidatesView(info, restarting)
        renderBar()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (info != null) hostImeOptions = info.imeOptions
        clearNextWords()
        softShown = true
        keyboardLayer = LAYER_LETTERS
        shiftOn = false
        capsLock = false
        textAnchor = null
        textAnchorDirty = true
        receivedAnchorThisInput = false
        hostAnchorAbsentThisInput = false
        caretAnchor = null
        caretAboveLocked = null
        cancelAnchorWait()
        cancelScheduledCaretLayout()
        caretHasPos = false
        caretUsedAnchor = false
        refreshSoftKeyboard()
        updateBarVisibility()
        Log.i(TAG, "onStartInputView inst=$inst restarting=$restarting")
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        collapsePanel()
        stopAnchorPoll()
        clearNextWords()
        softShown = false
        if (!pendingSoftShow) forceShowSoft = false
        keyboardLayer = LAYER_LETTERS
        shiftOn = false
        capsLock = false
        if (inputActive && !finishingInput) {
            // 延后到下一帧再恢复悬浮候选条：回调里同步调用框架窗口方法可能导致 onFinishInputView 重入
            Handler(Looper.getMainLooper()).post {
                if (inputActive && !pendingSoftShow && !forceShowSoft && !softShown && !isInputViewShown) {
                    invalidateAnchor(false)
                    requestCursorMonitor()
                    updateBarVisibility()
                }
            }
        }
        Log.i(TAG, "onFinishInputView inst=$inst finishing=$finishingInput")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        collapsePanel()
        clearNextWords()
        floatingBar?.resetPosition()
        cancelScheduledCaretLayout()
        caretWindow?.release()
        stopAnchorPoll()
        caretHasPos = false
        caretUsedAnchor = false
        textAnchor = null
        textAnchorDirty = true
        receivedAnchorThisInput = false
        hostAnchorAbsentThisInput = false
        caretAnchor = null
        caretAboveLocked = null
        cancelAnchorWait()
        cursorMonitorRequested = false
        compositionMaxWidth = 0
        compositionLeftLocked = null
        caretWindow?.view?.minActiveWidth = 0f
        // 深色/浅色切换或旋转后重新套用主题
        applyAppearance()
        refreshSoftKeyboard()
        if (inputActive) {
            updateBarVisibility()
            requestCursorMonitor()
        }
    }

    // ---------------- 状态工具 ----------------

    private fun resetHostSelection() {
        hostSelStart = -1
        hostSelEnd = -1
        hostCompStart = -1
        hostCompEnd = -1
        pendingHostCursorAbs = -1
        pendingHostCursorAt = 0L
    }

    /**
     * 非本输入法批量事务引起的宿主选区变化（组合区内点选/宿主自行移动光标）时，
     * 跟随宿主真实光标更新 rawCursor，后续插删与退格保持在同一位置。
     */
    private fun syncRawCursorFromHost(selStart: Int, selEnd: Int, compStart: Int, compEnd: Int) {
        if (raw.isEmpty() || selStart != selEnd) return
        val pending = pendingHostCursorAbs
        if (pending >= 0) {
            if (selStart == pending) {
                pendingHostCursorAbs = -1
                return
            }
            val fresh = SystemClock.uptimeMillis() - pendingHostCursorAt < 200L
            // 事务里 setComposingText(text, 1) 产生的“光标在组字末尾”回调可能晚于 setSelection 到达：
            // 这是本次移动请求的中间态，不是用户拖动光标，忽略并继续等待目标选区回调。
            if (fresh && rawCursor < raw.length && compEnd - compStart == raw.length &&
                selStart == compEnd
            ) {
                return
            }
            pendingHostCursorAbs = -1
        }
        val abs = InteractionPolicy.absoluteCursor(compStart, compEnd, raw.length, selStart - compStart)
            ?: return
        val pos = abs - compStart
        if (pos != rawCursor) {
            rawCursor = pos
            refreshPreeditCursorOnly()
        }
    }

    private fun clearState() {
        resetHostSelection()
        raw.setLength(0)
        rawCursor = 0
        focusIndex = 0
        manageCandidate = -1
        composing = false
        candidates = emptyList()
        candidatesRaw = ""
        page = 0
        candidateGen++
        lastContextKey = null
        clearNextWords()
        resetSession()
        shiftDownAlone = false
        compositionMaxWidth = 0
        compositionLeftLocked = null
        probeBudget = 0
        caretHasPos = false
        caretUsedAnchor = false
        caretAnchor = null
        caretAboveLocked = null
        textAnchorDirty = true
        cancelAnchorWait()
        stopAnchorPoll()
        cancelScheduledCaretLayout()
        caretWindow?.view?.minActiveWidth = 0f
        renderBar()
    }

    private fun resetSession() {
        sessionInput = null
        sessionParts.setLength(0)
        sessionSteps = 0
    }

    /**
     * 所有 InputConnection 写操作统一走批量编辑事务：
     * beginBatchEdit → 写入 → endBatchEdit。事务期间宿主同步回调的 onUpdateSelection /
     * onUpdateCursorAnchorInfo 只记录锚点，不触发渲染/隐藏/重排，由调用方在事务后一次性收敛状态。
     */
    private fun <T> hostBatch(block: () -> T): T {
        val ic = currentInputConnection
        val primary = hostMutationDepth == 0
        if (primary && ic != null) {
            try {
                ic.beginBatchEdit()
            } catch (_: Throwable) {
            }
        }
        hostMutationDepth++
        try {
            return block()
        } finally {
            if (primary && ic != null) {
                try {
                    ic.endBatchEdit()
                } catch (_: Throwable) {
                }
            }
            hostMutationDepth--
        }
    }

    /**
     * cursor 是组字拼音内的光标偏移（0..text.length，默认末尾）。
     * InputConnection.setComposingText 的正数 newCursorPosition 只能相对“文本末尾”定位，
     * 不能把宿主光标放进组合文本内部；因此始终用 1 定位到末尾，仅当光标在组字中间时
     * 在同一批量事务里再调用 setSelection(绝对位置, 绝对位置)。
     * probe=false 用于纯光标移动，避免再触发宿主探测查询。
     * @return true 表示组合文本已更新且光标已处于目标位置（末尾或成功进入组字内部）。
     */
    private fun setComposingText(text: String, cursor: Int = text.length, probe: Boolean = true): Boolean {
        val ic = currentInputConnection ?: return false
        val pos = cursor.coerceIn(0, text.length)
        var ok = false
        var placed = pos == text.length
        hostBatch {
            try {
                ok = ic.setComposingText(text, 1)
            } catch (_: Throwable) {
            }
            if (ok && pos < text.length) {
                placed = placeHostCursorInComposition(ic, text.length, pos)
            }
        }
        if (probe && pos == text.length) {
            probeComposingHost(text, ok)
            if (!ok && hostProfile.preeditInHost && !hostProfile.known) {
                hostProfile = hostProfile.copy(preeditInHost = false)
                Log.i(TAG, "host rejects setComposingText -> enable preedit capsule key=$hostKey")
            }
        }
        return ok && placed
    }

    /**
     * 把宿主光标放进组合文本内部。优先用宿主上报的组合区（零额外查询）；
     * 仅当组合区不可信时走低频 getExtractedText 兜底（只发生在方向键/中间插删）。
     */
    private fun placeHostCursorInComposition(ic: InputConnection, textLen: Int, cursor: Int): Boolean {
        var abs = InteractionPolicy.absoluteCursor(hostCompStart, hostCompEnd, textLen, cursor)
        if (abs == null) {
            abs = try {
                val req = ExtractedTextRequest()
                req.hintMaxChars = textLen + 32
                req.flags = 0
                val et = ic.getExtractedText(req, 0)
                if (et != null) {
                    InteractionPolicy.cursorFromExtracted(
                        et.startOffset + et.selectionStart,
                        et.startOffset + et.selectionEnd,
                        textLen,
                        cursor
                    )
                } else null
            } catch (_: Throwable) {
                null
            }
        }
        if (abs == null) return false
        val applied = try {
            ic.setSelection(abs, abs)
        } catch (_: Throwable) {
            false
        }
        if (applied) {
            pendingHostCursorAbs = abs
            pendingHostCursorAt = SystemClock.uptimeMillis()
        }
        return applied
    }

    /** 仅在新组字前两次按键探测宿主是否真的接收/显示 composing text，避免每键额外 binder 查询。 */
    private fun probeComposingHost(text: String, returned: Boolean) {
        val hc = hostCompat ?: return
        if (hostProfile.known || probeBudget <= 0 || text.isEmpty()) return
        probeBudget--
        val before = try {
            currentInputConnection?.getTextBeforeCursor(text.length, 0)?.toString()
        } catch (_: Throwable) {
            null
        }
        val np = hc.recordComposingProbe(
            hostKey, hostProfile, returned, before, text, HostCompat.isPassword(hostInputType)
        )
        if (np != hostProfile) {
            hostProfile = np
            probeBudget = 0
            Log.i(TAG, "host compat probe -> key=$hostKey preeditInHost=${np.preeditInHost} seen=$before returned=$returned")
        }
    }

    private fun clearComposingText() {
        val ic = currentInputConnection ?: return
        hostBatch {
            try {
                ic.setComposingText("", 1)
                ic.finishComposingText()
            } catch (_: Throwable) {
            }
        }
    }

    private fun commitTextToHost(text: String) {
        if (text.isEmpty()) return
        val ic = currentInputConnection ?: return
        hostBatch {
            try {
                ic.commitText(text, 1)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 请求重新计算候选：主线程绝不跑候选引擎，只把最新 raw 丢给后台线程；
     * 多次快速按键时旧的未开始任务被移除、在途旧结果按代次丢弃，最终只渲染最后一下的结果。
     */
    private fun recompute(resetPage: Boolean = true) {
        val eng = engine
        val r = raw.toString()
        manageCandidate = -1
        if (resetPage) {
            page = 0
            focusIndex = 0
            panelCandPage = 0
        }
        candidateGen++
        val gen = candidateGen
        if (r.isEmpty()) {
            candidates = emptyList()
            candidatesRaw = ""
            focusIndex = 0
            renderBar()
            return
        }
        if (eng == null) {
            candidates = emptyList()
            candidatesRaw = ""
            focusIndex = 0
            renderBar()
            return
        }
        pendingRaw = r
        pendingGen = gen
        val ctx = if (isSmartContextEnabled()) lastContextKey else null
        pendingContext = ctx
        val h = candidateHandler
        if (h == null) {
            candidates = eng.candidates(r, PinyinEngine.CANDIDATE_LIMIT, ctx)
            candidatesRaw = r
            renderBar()
            return
        }
        h.removeCallbacks(candidateTask)
        h.post(candidateTask)
    }

    /** 上屏/翻页/收藏前保证候选与当前 raw 一致：若后台结果尚未回来（极快连按），就地同步算一次。 */
    private fun ensureFreshSync() {
        val r = raw.toString()
        if (candidatesRaw == r) return
        candidateGen++
        val eng = engine
        val ctx = if (isSmartContextEnabled()) lastContextKey else null
        candidates = if (r.isNotEmpty() && eng != null) eng.candidates(r, PinyinEngine.CANDIDATE_LIMIT, ctx) else emptyList()
        candidatesRaw = r
        page = 0
        focusIndex = 0
    }

    // ---------------- 组字流程 ----------------

    private fun startComposition(letter: Char) {
        clearNextWords()
        resetHostSelection()
        manageCandidate = -1
        raw.setLength(0)
        raw.append(letter)
        rawCursor = raw.length
        composing = true
        compositionMaxWidth = 0
        compositionLeftLocked = null
        probeBudget = 2
        caretAboveLocked = null
        resetSession()
        sessionInput = raw.toString()
        // 不再先用旧/空候选渲染一遍：先同步告诉宿主新的 composing text，等后台候选结果回来
        // 一次性渲染「拼音胶囊 + 候选 + 宽度/位置」，状态机只产生一帧完整画面。
        setComposingText(raw.toString())
        recompute()
    }

    private fun appendLetter(letter: Char) {
        manageCandidate = -1
        if (raw.length >= MAX_RAW) return
        rawCursor = InteractionPolicy.insertAt(raw, rawCursor, letter)
        if (sessionSteps == 0) sessionInput = raw.toString()
        // 保持上一帧完整候选条可见，直到新候选算好一次性替换；绝不先 renderBar 旧/空候选造成闪烁
        if (!setComposingText(raw.toString(), rawCursor)) rawCursor = raw.length
        recompute()
    }

    private fun backspaceInComposition() {
        manageCandidate = -1
        if (raw.isEmpty()) return
        val before = rawCursor.coerceIn(0, raw.length)
        if (before <= 0) {
            rawCursor = 0
            return
        }
        rawCursor = InteractionPolicy.deleteBefore(raw, before)
        if (raw.isEmpty()) {
            rawCursor = 0
            focusIndex = 0
            resetHostSelection()
            clearComposingText()
            composing = false
            candidates = emptyList()
            candidatesRaw = ""
            candidateGen++
            page = 0
            compositionMaxWidth = 0
            compositionLeftLocked = null
            probeBudget = 0
            caretHasPos = false
            caretUsedAnchor = false
            caretAnchor = null
            caretAboveLocked = null
            lastContextKey = null
            resetSession()
            cancelScheduledCaretLayout()
            caretWindow?.view?.minActiveWidth = 0f
            renderBar()
        } else {
            if (sessionSteps == 0) sessionInput = raw.toString()
            if (!setComposingText(raw.toString(), rawCursor)) rawCursor = raw.length
            recompute()
        }
    }

    /** 组字中 ←/→：只在未上屏拼音内移动宿主光标，不重算候选、不刷新候选条。 */
    private fun moveCompositionCursor(delta: Int) {
        if (!composing || raw.isEmpty()) return
        val hadMenu = manageCandidate >= 0
        manageCandidate = -1
        val target = (rawCursor + delta).coerceIn(0, raw.length)
        if (target == rawCursor) {
            if (hadMenu) renderBar()
            return
        }
        if (setComposingText(raw.toString(), target, probe = false)) {
            rawCursor = target
        } else {
            // 宿主不接受把光标放进组合区内部：保持内部光标与宿主末尾一致，绝不破坏组合文本。
            rawCursor = raw.length
        }
        if (hadMenu) renderBar() else refreshPreeditCursorOnly()
    }

    private fun cancelComposition() {
        if (composing) clearComposingText()
        clearState()
    }

    /** 回车/符号/切换语言/打大写英文等：原样上屏当前拼音串并结束组字；先隐藏候选条清状态，再提交宿主。 */
    private fun commitRawText() {
        val r = raw.toString()
        if (r.isEmpty()) {
            clearState()
            return
        }
        clearState()
        commitTextToHost(if (fullWidth) InteractionPolicy.fullWidthText(r) else r)
        lastContextKey = null
    }

    /** 组字中遇到需要「先上屏当前焦点候选、再处理当前按键」的场景：保证组字状态彻底结束。 */
    private fun commitFocusedAndFlush() {
        if (!composing) return
        if (candidatesRaw != raw.toString()) ensureFreshSync()
        val idx = page * PAGE_SIZE + focusIndex.coerceIn(0, PAGE_SIZE - 1)
        if (idx in candidates.indices) selectCandidate(idx) else commitRawText()
        if (composing) commitRawText()
    }

    private fun selectCandidate(index: Int) {
        val t0 = SystemClock.uptimeMillis()
        manageCandidate = -1
        ensureFreshSync()
        val list = candidates
        if (index !in list.indices) return
        val ic = currentInputConnection ?: return
        val c = list[index]
        val priorRaw = raw.toString()
        val consume = c.consume.coerceIn(0, raw.length)
        val remaining = priorRaw.substring(consume)

        if (remaining.isEmpty()) {
            // 1) 先把内部状态与 UI 收成空闲态并立即隐藏候选窗：
            //    宿主随后同步回调 onUpdateSelection/onUpdateCursorAnchorInfo 时看到的是空 raw，不会把旧候选重新画出来。
            resetHostSelection()
            raw.setLength(0)
            rawCursor = 0
            focusIndex = 0
            composing = false
            candidates = emptyList()
            candidatesRaw = ""
            candidateGen++
            page = 0
            compositionMaxWidth = 0
            compositionLeftLocked = null
            probeBudget = 0
            caretHasPos = false
            caretUsedAnchor = false
            caretAnchor = null
            caretAboveLocked = null
            cancelScheduledCaretLayout()
            caretWindow?.view?.minActiveWidth = 0f
            renderBar()
            // 2) 单个批量事务提交整词；整个事务期间宿主回调被守卫忽略
            hostBatch {
                try {
                    ic.commitText(c.text, 1)
                } catch (_: Throwable) {
                }
            }
            val hideMs = SystemClock.uptimeMillis() - t0
            // 3) 学习只更新内存计数并调度后台防抖落盘，不在主线程同步重写文件
            learnCommit(c, index, priorRaw)
            finishSession()
            Log.d(TAG, "commit '${c.text}' hide=${hideMs}ms raw=0 batch=1")
            // 0.9.17：完整中文选词上屏后才尝试下一词联想（由开关、密码/无痕策略和数据决定是否真有建议）
            showNextWordsAfterCommit(c.text)
        } else {
            // 部分消耗（例如长句先选短前缀）：提交已选文字 + 设置剩余拼音在同一个宿主事务里完成；
            // 旧候选条保持可见，后台算出剩余 raw 的新候选后一次性替换，无中间空帧/闪烁。
            raw.setLength(0)
            raw.append(remaining)
            rawCursor = remaining.length
            resetHostSelection()
            var ok = false
            hostBatch {
                try {
                    ic.commitText(c.text, 1)
                    ok = ic.setComposingText(remaining, 1)
                } catch (_: Throwable) {
                }
            }
            if (!ok && hostProfile.preeditInHost && !hostProfile.known) {
                hostProfile = hostProfile.copy(preeditInHost = false)
            }
            recompute()
            val uiMs = SystemClock.uptimeMillis() - t0
            learnCommit(c, index, priorRaw)
            Log.d(TAG, "commit '${c.text}' ui=${uiMs}ms raw=${raw.length} partial=1 batch=1")
        }
    }

    private fun learnCommit(c: PinyinEngine.Candidate, indexInList: Int, priorRaw: String) {
        // 密码 / 无痕输入：不写用户词、不记首选、不学上下文，也不残留上下文状态。
        if (learningSuspended()) {
            lastContextKey = null
            return
        }
        val ud = userDict ?: return
        if (sessionInput == null) sessionInput = priorRaw
        sessionParts.append(c.text)
        sessionSteps++

        // 调频：词/字/整句都记在真实拼音 key 上（整句只收 16 字以内，避免词库膨胀；
        // 这样常用整句、长短语反复上屏后也能逐渐排前）
        val cps = c.text.codePointCount(0, c.text.length)
        if (c.key.isNotEmpty() && cps <= 16) {
            ud.addOrIncrement(c.text, c.key)
        }
        // 首选记忆只做保守学习：至少 2 个字、覆盖完整拼音且原输入不短于 4 字母（≥2 音节）才记住。
        // 单字/单字母/短前缀不再写首选，避免旧版本那种「选过一次单字就永远锁死第一候选」的乱联想。
        if (indexInList > 0 && c.consume >= priorRaw.length &&
            priorRaw.length >= 4 && cps in 2..16) {
            ud.setPreferred(priorRaw, c.text)
        }
        // 本地上下文搭配：记录「上一个词 → 当前词」，供下一次打同音词时温和提权
        if (isSmartContextEnabled()) {
            val nextKey = ContextModel.tailKey(c.text)
            val prev = lastContextKey
            if (nextKey != null) {
                if (!prev.isNullOrEmpty() && ContextModel.isLearnableNext(c.text)) {
                    contextModel?.addPair(prev, c.text)
                }
                lastContextKey = nextKey
            } else {
                lastContextKey = null
            }
        } else {
            lastContextKey = null
        }
    }

    private fun finishSession() {
        if (learningSuspended()) {
            resetSession()
            return
        }
        val ud = userDict ?: return
        val input = sessionInput
        val combined = sessionParts.toString()
        if (input != null && sessionSteps >= 2 && combined.isNotEmpty() && input.length <= 40) {
            val cps = combined.codePointCount(0, combined.length)
            if (cps in 2..16) {
                // 自造词 / 长短语：按最初输入的整串拼音记下来
                ud.addOrIncrement(combined, input)
                ud.setPreferred(input, combined)
            }
        }
        resetSession()
    }

    private fun changePage(delta: Int) {
        manageCandidate = -1
        ensureFreshSync()
        if ((!composing && raw.isEmpty()) || candidates.isEmpty()) {
            if (candidatesRaw == raw.toString()) renderBar()
            return
        }
        val pageCount = (candidates.size + PAGE_SIZE - 1) / PAGE_SIZE
        val p = page + delta
        if (p < 0 || p >= pageCount) {
            renderBar()
            return
        }
        page = p
        focusIndex = 0
        renderBar()
    }

    /**
     * ↑/↓ 移动候选焦点：页内移动只改 focusIndex 并让候选条重绘（不重建状态、不重排窗口、不重算候选）；
     * 只有跨页时才走一次完整 renderBar 换页。
     */
    private fun moveFocus(delta: Int) {
        if (!composing || candidates.isEmpty() || candidatesRaw != raw.toString()) return
        val hadMenu = manageCandidate >= 0
        manageCandidate = -1
        val packed = InteractionPolicy.moveFocus(page, focusIndex, PAGE_SIZE, candidates.size, delta)
        val newPage = InteractionPolicy.pageOf(packed)
        val newFocus = InteractionPolicy.focusOf(packed)
        if (newPage == page && newFocus == focusIndex) {
            if (hadMenu) renderBar()
            return
        }
        val pageChanged = newPage != page
        page = newPage
        focusIndex = newFocus
        if (pageChanged || hadMenu) renderBar() else refreshFocusOnly()
    }

    /** 焦点移动的轻量刷新路径：只更新可见候选条的焦点并重绘，不触碰窗口布局与候选引擎。 */
    private fun refreshFocusOnly() {
        val f = focusIndex
        if (softShown || isInputViewShown) {
            keyboardStrip?.setFocus(f)
        } else if (usingOverlay) {
            if (raw.isNotEmpty()) caretWindow?.view?.setFocus(f)
        } else {
            stripView?.setFocus(f)
        }
    }

    /** 组字光标移动的轻量刷新：只更新宿主不绘制预编辑时的拼音胶囊内光标，不重排窗口/不重算候选。 */
    private fun refreshPreeditCursorOnly() {
        val c = rawCursor
        if (softShown || isInputViewShown) {
            keyboardStrip?.setPreeditCursor(c)
        } else if (usingOverlay) {
            caretWindow?.view?.setPreeditCursor(c)
        } else {
            stripView?.setPreeditCursor(c)
        }
    }

    /**
     * 切换中/英：组字中按微软拼音逻辑，已打拼音原样作为英文上屏（不选候选、不学习、不触发同步算候选），
     * 再切换模式。先切模式再提交，让 clearState 的一次 renderBar 直接画出新模式的空闲标签。
     */
    private fun toggleMode() {
        manageCandidate = -1
        clearNextWords()
        chineseMode = !chineseMode
        prefs?.edit()?.putBoolean(KEY_CHINESE, chineseMode)?.apply()
        if (composing) commitRawText() else renderBar()
        refreshSoftKeyboard()
    }

    /** Shift+Space：切换全角/半角（持久化）。只影响直输的 ASCII 可打印字符，不碰中文候选。 */
    private fun toggleFullWidth() {
        fullWidth = !fullWidth
        prefs?.edit()?.putBoolean(KEY_FULL_WIDTH, fullWidth)?.apply()
        try {
            Toast.makeText(this, if (fullWidth) "全角" else "半角", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "fullWidth -> $fullWidth")
    }

    /** Ctrl+.：中文模式下切换中文标点开关（与设置页共用 chinese_punct 偏好），软键盘标点同步刷新。 */
    private fun toggleChinesePunctuation() {
        val on = !isChinesePunctuationEnabled()
        prefs?.edit()?.putBoolean(KEY_CHINESE_PUNCT, on)?.apply()
        refreshSoftKeyboard()
        try {
            Toast.makeText(this, if (on) "中文标点：开" else "中文标点：关", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "chinesePunct -> $on")
    }

    private fun toggleSoftKeyboard() {
        if (softShown || isInputViewShown || forceShowSoft) {
            hideSoftKeyboard()
        } else {
            requestSoftShowExplicit()
        }
    }

    /**
     * 显式呼出软键盘（外接键盘时系统默认不弹，且点输入框时 App 窗口残留了「IME 可见」请求，
     * 直接 requestShowSelf 会被系统当成重复请求取消）：先 requestHideSelf 清一次状态，延后一拍再请求显示。
     */
    private fun requestSoftShowExplicit() {
        pendingSoftShow = true
        forceShowSoft = false
        try {
            requestHideSelf(0)
        } catch (_: Throwable) {
        }
        Handler(Looper.getMainLooper()).postDelayed({
            if (!pendingSoftShow) return@postDelayed
            pendingSoftShow = false
            if (!inputActive) return@postDelayed
            forceShowSoft = true
            prepareForSoftShow()
            // flags = 1 即框架内部的 SHOW_EXPLICIT，表示「用户明确要求显示软键盘」
            requestShowSelf(1)
            updateInputViewShown()
            Log.i(TAG, "requestSoftShowExplicit -> requested")
        }, 140)
    }

    /** MainActivity 的「呼出 / 收起软键盘」测试按钮（外接键盘时系统默认不弹软键盘）。 */
    fun toggleSoftForTest(): Boolean {
        if (softShown || isInputViewShown || forceShowSoft) {
            hideSoftKeyboard()
            return false
        }
        requestSoftShowExplicit()
        Log.i(TAG, "toggleSoftForTest -> show")
        return true
    }

    /** 软键盘即将弹出：先把空闲小标签 / 输入中候选窗 / 框架 candidates view 收起，避免与软键盘重叠。 */
    private fun prepareForSoftShow() {
        collapsePanel()
        usingOverlay = false
        barWindowShown = false
        hideAllOverlays()
        try {
            setCandidatesViewShown(false)
        } catch (_: Throwable) {
        }
    }

    private fun hideSoftKeyboard() {
        collapsePanel()
        clearNextWords()
        pendingSoftShow = false
        forceShowSoft = false
        keyboardLayer = LAYER_LETTERS
        shiftOn = false
        capsLock = false
        requestHideSelf(0)
        updateInputViewShown()
        refreshSoftKeyboard()
        renderBar()
        Log.i(TAG, "hideSoftKeyboard")
    }

    // ---------------- 软键盘输入 ----------------

    private fun commitPlain(text: String) {
        clearNextWords()
        if (text.isNotEmpty()) {
            commitTextToHost(text)
            lastContextKey = null
        }
    }

    /** 直输英文/数字/符号等字面文本：全角开启时转全角，默认半角路径无额外开销。 */
    private fun commitLiteral(text: String) {
        if (text.isNotEmpty()) commitPlain(if (fullWidth) InteractionPolicy.fullWidthText(text) else text)
    }

    private fun resetShiftIfNeeded() {
        if (shiftOn && !capsLock) {
            shiftOn = false
            refreshSoftKeyboard()
        }
    }

    private fun softLetter(c: Char) {
        manageCandidate = -1
        if (nextSuggestions.isNotEmpty()) dismissNextWords()
        if (rawKeyboardActive()) {
            sendRawLetter(c)
            return
        }
        val upper = shiftOn || capsLock
        if (engine == null || !chineseMode) {
            commitLiteral(if (upper) c.uppercaseChar().toString() else c.toString())
            resetShiftIfNeeded()
            return
        }
        // 中文模式
        if (composing) {
            if (upper) {
                // 与硬件/微软一致：组字中 Shift/Caps+字母 = 拼音原样作为英文上屏，再输出大写字母
                commitRawText()
                commitLiteral(c.uppercaseChar().toString())
                resetShiftIfNeeded()
            } else {
                appendLetter(c)
            }
            return
        }
        if (upper) {
            commitLiteral(c.uppercaseChar().toString())
            resetShiftIfNeeded()
        } else {
            startComposition(c)
        }
    }

    private fun softShiftTap() {
        manageCandidate = -1
        if (nextSuggestions.isNotEmpty()) clearNextWords()
        val now = SystemClock.uptimeMillis()
        if (capsLock) {
            capsLock = false
            shiftOn = false
        } else if (now - lastShiftTapAt < 320L) {
            capsLock = true
            shiftOn = false
        } else {
            shiftOn = !shiftOn
        }
        lastShiftTapAt = now
        syncCapsUi()
    }

    private fun softShiftLong() {
        manageCandidate = -1
        if (nextSuggestions.isNotEmpty()) clearNextWords()
        capsLock = !capsLock
        shiftOn = false
        lastShiftTapAt = 0L
        syncCapsUi()
    }

    private fun syncCapsUi() {
        manageCandidate = -1
        refreshSoftKeyboard()
        renderBar()
    }

    private fun softBackspace() {
        manageCandidate = -1
        if (nextSuggestions.isNotEmpty()) dismissNextWords()
        if (rawKeyboardActive()) {
            sendRawKey(KeyEvent.KEYCODE_DEL)
            return
        }
        if (composing) {
            backspaceInComposition()
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        }
    }

    private fun softSpace() {
        manageCandidate = -1
        if (nextSuggestions.isNotEmpty()) dismissNextWords()
        if (rawKeyboardActive()) {
            sendRawKey(KeyEvent.KEYCODE_SPACE)
            return
        }
        if (composing) {
            commitFocusedAndFlush()
        } else {
            commitPlain(" ")
        }
    }

    private fun softEnter() {
        manageCandidate = -1
        if (nextSuggestions.isNotEmpty()) dismissNextWords()
        if (rawKeyboardActive()) {
            sendRawKey(KeyEvent.KEYCODE_ENTER)
            return
        }
        if (composing) {
            commitRawText()
            return
        }
        val opts = currentInputEditorInfo?.imeOptions ?: 0
        val action = opts and EditorInfo.IME_MASK_ACTION
        if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            currentInputConnection?.performEditorAction(action)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    private fun softPunct(kind: Int) {
        manageCandidate = -1
        if (nextSuggestions.isNotEmpty()) dismissNextWords()
        if (rawKeyboardActive()) {
            sendRawSymbol(
                when (kind) {
                    SoftKeyboardView.PUNCT_COMMA -> ","
                    SoftKeyboardView.PUNCT_PERIOD -> "."
                    else -> "/"
                }
            )
            return
        }
        val cn = chineseMode && isChinesePunctuationEnabled()
        val text = when (kind) {
            SoftKeyboardView.PUNCT_COMMA -> if (cn) "，" else ","
            SoftKeyboardView.PUNCT_PERIOD -> if (cn) "。" else "."
            else -> if (cn) "？" else "?"
        }
        commitFocusedAndFlush()
        if (cn) commitPlain(text) else commitLiteral(text)
    }

    private fun softSymbol(text: String) {
        manageCandidate = -1
        if (nextSuggestions.isNotEmpty()) dismissNextWords()
        if (rawKeyboardActive()) {
            sendRawSymbol(text)
            return
        }
        commitFocusedAndFlush()
        commitPlain(text)
    }

    // ---------------- 硬件按键 ----------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 白名单应用：外接键盘全部放行，不组字、不弹候选、不消费按键（含 Shift/Caps/Ctrl 组合键）。
        if (whitelistHost) {
            if (inputActive && (barWindowShown || raw.isNotEmpty() || candidates.isNotEmpty() ||
                    nextSuggestions.isNotEmpty() || panelExpanded || composing)
            ) {
                releaseWhitelistState()
            }
            return false
        }
        // 候选条窗口被系统隐藏过（例如按了返回键）时，下一次按键先把它恢复出来
        if (inputActive && !barWindowShown) {
            try {
                updateBarVisibility()
            } catch (_: Throwable) {
            }
        }
        // 下一词联想条：任意非修饰键都视为用户继续操作，先收起临时建议（Esc 只收起建议并消费）。
        // 若是中文小写字母开始新组字，不先画空闲态，直接交给 startComposition 一次画出组字候选，避免闪一下小标签。
        if (nextSuggestions.isNotEmpty() && keyCode !in MODIFIER_KEYCODES) {
            val idleEsc = keyCode == KeyEvent.KEYCODE_ESCAPE && !composing
            val startsPinyin = !composing && chineseMode && !capsLock && !event.isShiftPressed &&
                !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed &&
                engine != null && keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z
            clearNextWords()
            if (idleEsc) {
                renderBar()
                return true
            }
            if (!startsPinyin) {
                renderBar()
            } else if (usingOverlay && !softShown && !isInputViewShown) {
                stopAnchorPoll()
                caretWindow?.hide()
                caretHasPos = false
                caretUsedAnchor = false
                caretAnchor = null
                caretAboveLocked = null
            }
        }
        // 扩展面板打开时，敲任何非修饰键先收起面板（Esc 只关面板，不取消组字）
        if (panelExpanded && keyCode !in MODIFIER_KEYCODES) {
            val wasEsc = keyCode == KeyEvent.KEYCODE_ESCAPE
            collapsePanel()
            renderBar()
            if (wasEsc) return true
        }
        // 候选管理条打开时，敲任何非修饰键先收起管理条（Esc 只关管理条，不取消组字、不改输入）
        if (manageCandidate >= 0 && keyCode !in MODIFIER_KEYCODES) {
            val wasEsc = keyCode == KeyEvent.KEYCODE_ESCAPE
            manageCandidate = -1
            renderBar()
            if (wasEsc) return true
        }
        // Ctrl / Alt / Meta 组合键全部透传，只有 Ctrl+Shift+空格 用来临时呼出/收起软键盘；
        // Phase 3：Ctrl+V 由输入法直接把剪贴板文本上屏并记入历史，Ctrl+C/X 透传后补读剪贴板记历史。
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
            shiftDownAlone = false
            if (keyCode == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed && event.isShiftPressed) {
                toggleSoftKeyboard()
                return true
            }
            // Ctrl+.：中文模式下切换中文/英文标点（与微软拼音一致，英文模式不生效）
            if (keyCode == KeyEvent.KEYCODE_PERIOD && event.isCtrlPressed &&
                !event.isAltPressed && !event.isMetaPressed && chineseMode
            ) {
                if (event.repeatCount == 0) toggleChinesePunctuation()
                return true
            }
            if (event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                if (keyCode == KeyEvent.KEYCODE_V) {
                    val text = readSystemClipboardText()
                    if (!text.isNullOrEmpty()) {
                        collapsePanel()
                        commitFocusedAndFlush()
                        commitTextToHost(text)
                        lastContextKey = null
                        recordClipboardText(text)
                        Log.i(TAG, "ctrl+v paste len=${text.length}")
                        return true
                    }
                } else if (keyCode == KeyEvent.KEYCODE_C || keyCode == KeyEvent.KEYCODE_X) {
                    val handled = super.onKeyDown(keyCode, event)
                    uiHandler.postDelayed({
                        val t = readSystemClipboardText()
                        if (recordClipboardText(t) && panelExpanded) {
                            updatePanelState()
                            repositionPanel()
                        }
                    }, 260L)
                    return handled
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        // Caps Lock：切换大写锁定（锁定时字母直接输出大写，不再进入拼音组字）
        if (keyCode == KeyEvent.KEYCODE_CAPS_LOCK) {
            if (event.repeatCount == 0) {
                if (nextSuggestions.isNotEmpty()) clearNextWords()
                capsLock = !capsLock
                shiftDownAlone = false
                if (!capsLock) shiftOn = false
                syncCapsUi()
                Log.i(TAG, "capsLock -> $capsLock")
            }
            return true
        }

        // 硬件状态里 Caps Lock 已开着（例如切回本输入法之前就打开了）时同步进来
        if (event.isCapsLockOn && !capsLock) {
            capsLock = true
            shiftOn = false
            syncCapsUi()
        }

        // Shift：按下时先不动作，抬起时如果期间没按别的键就切换中/英
        if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            if (event.repeatCount == 0) shiftDownAlone = true
            return super.onKeyDown(keyCode, event)
        }

        val shiftPressed = event.isShiftPressed
        shiftDownAlone = false

        // ---- Shift+Space：切换全角/半角（微软拼音快捷键） ----
        if (keyCode == KeyEvent.KEYCODE_SPACE && shiftPressed) {
            if (event.repeatCount == 0) toggleFullWidth()
            return true
        }

        // ---- 键盘上的语言切换键：与 Shift 单击一致，组字中把拼音原样作为英文上屏再切模式 ----
        if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) {
            if (event.repeatCount == 0) toggleMode()
            return true
        }

        if (engine == null) return super.onKeyDown(keyCode, event)

        // ---- 字母键 ----
        val letter = letterOf(keyCode)
        if (letter != null) {
            // 大写锁定开启时：标准 Caps 语义（Caps+Shift 输出小写），直接输出英文，不进入拼音组字
            val upper = if (capsLock) !shiftPressed else shiftPressed
            if (!chineseMode || capsLock) {
                if (composing) commitRawText()
                commitLiteral((if (upper) letter.uppercaseChar() else letter).toString())
                return true
            }
            if (composing) {
                if (shiftPressed) {
                    // 组字中 Shift+字母：拼音原样作为英文上屏，再输出大写字母（不切换中英、不选首选中文）
                    commitRawText()
                    commitLiteral(letter.uppercaseChar().toString())
                    return true
                }
                appendLetter(letter)
                return true
            }
            // 未组字时的 Shift+字母：直接输出大写英文，不进入拼音
            if (shiftPressed) {
                commitLiteral(letter.uppercaseChar().toString())
                return true
            }
            startComposition(letter)
            return true
        }

        // ---- 空格 ----
        if (keyCode == KeyEvent.KEYCODE_SPACE) {
            if (composing) {
                commitFocusedAndFlush()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // ---- 回车 ----
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (composing) {
                commitRawText()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // ---- 退格 ----
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            if (composing) {
                backspaceInComposition()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        // ---- Esc：取消组字；未组字时也吃掉，避免 Esc 透传到应用导致焦点丢失 ----
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (composing) cancelComposition()
            return true
        }

        // ---- 组字中的焦点移动 / 光标移动 / 翻页 / 数字选词 ----
        if (composing) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    moveFocus(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    moveFocus(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    moveCompositionCursor(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    moveCompositionCursor(1)
                    return true
                }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MINUS -> {
                    changePage(-1)
                    return true
                }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_EQUALS -> {
                    changePage(1)
                    return true
                }
            }
            val d = digitOf(keyCode)
            if (d == 0) {
                changePage(1)
                return true
            }
            if (d in 1..PAGE_SIZE) {
                ensureFreshSync()
                val idx = page * PAGE_SIZE + (d - 1)
                if (idx < candidates.size) selectCandidate(idx)
                return true
            }
            // 每页固定只有 7 个候选，8/9 不再选词，直接吞掉避免误输入
            if (d in (PAGE_SIZE + 1)..9) return true
        }

        // ---- 中文模式下自动中文标点（可在设置里关闭，改为英文半角） ----
        if (chineseMode) {
            if (isChinesePunctuationEnabled()) {
                val punct = chinesePunctuation(keyCode, shiftPressed)
                if (punct != null) {
                    commitFocusedAndFlush()
                    commitTextToHost(punct)
                    lastContextKey = null
                    return true
                }
            }
            // 组字中遇到未映射的可打印键：先上屏焦点候选，再让按键照常透传
            if (composing && isLikelyPrintable(keyCode)) {
                commitFocusedAndFlush()
                return super.onKeyDown(keyCode, event)
            }
        }

        // ---- 全角模式：空闲直输的数字/符号（字母已在上面处理，中文标点已优先映射）转全角 ----
        if (fullWidth && !composing) {
            val ch = event.unicodeChar
            if (ch in 0x21..0x7E) {
                commitLiteral(InteractionPolicy.fullWidthChar(ch.toChar()).toString())
                return true
            }
        }

        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (whitelistHost) return false
        if (keyCode == KeyEvent.KEYCODE_CAPS_LOCK) return true
        if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            if (shiftDownAlone && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                shiftDownAlone = false
                toggleMode()
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun letterOf(keyCode: Int): Char? =
        if (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) 'a' + (keyCode - KeyEvent.KEYCODE_A) else null

    private fun digitOf(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> 0
        KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> 1
        KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> 2
        KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> 3
        KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> 4
        KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> 5
        KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> 6
        KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> 7
        KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> 8
        KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> 9
        else -> -1
    }

    private fun chinesePunctuation(keyCode: Int, shift: Boolean): String? = when (keyCode) {
        KeyEvent.KEYCODE_COMMA -> if (shift) "《" else "，"
        KeyEvent.KEYCODE_PERIOD -> if (shift) "》" else "。"
        KeyEvent.KEYCODE_SLASH -> if (shift) "？" else "、"
        KeyEvent.KEYCODE_SEMICOLON -> if (shift) "：" else "；"
        KeyEvent.KEYCODE_APOSTROPHE -> {
            if (shift) {
                val s = if (openDoubleQuote) "“" else "”"
                openDoubleQuote = !openDoubleQuote
                s
            } else {
                val s = if (openSingleQuote) "‘" else "’"
                openSingleQuote = !openSingleQuote
                s
            }
        }
        KeyEvent.KEYCODE_LEFT_BRACKET -> if (shift) "『" else "【"
        KeyEvent.KEYCODE_RIGHT_BRACKET -> if (shift) "』" else "】"
        KeyEvent.KEYCODE_BACKSLASH -> if (shift) "｜" else "、"
        KeyEvent.KEYCODE_1 -> if (shift) "！" else null
        KeyEvent.KEYCODE_4 -> if (shift) "￥" else null
        else -> null
    }

    private fun isLikelyPrintable(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SLASH,
        KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE, KeyEvent.KEYCODE_LEFT_BRACKET,
        KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.KEYCODE_BACKSLASH, KeyEvent.KEYCODE_GRAVE,
        KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_EQUALS -> true
        else -> false
    }
}