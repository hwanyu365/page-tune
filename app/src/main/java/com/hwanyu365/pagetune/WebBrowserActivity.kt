package com.hwanyu365.pagetune

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.updatePadding
import androidx.core.view.WindowInsetsCompat
import com.hwanyu365.pagetune.db.AppDatabase
import com.hwanyu365.pagetune.db.PluginAction
import com.hwanyu365.pagetune.databinding.ActivityWebBrowserBinding
import com.hwanyu365.pagetune.util.JsScripts
import com.hwanyu365.pagetune.util.LoadErrorKind
import com.hwanyu365.pagetune.util.SafeWebViewClient
import com.hwanyu365.pagetune.util.installSafeDownloads
import com.hwanyu365.pagetune.util.TuneRuleCounts
import com.hwanyu365.pagetune.util.padForInsets
import com.hwanyu365.pagetune.util.PullNavigation
import com.hwanyu365.pagetune.util.PullSide
import com.hwanyu365.pagetune.util.PullState
import com.hwanyu365.pagetune.util.PageEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener

class WebBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWebBrowserBinding
    private lateinit var db: AppDatabase
    private val mainScope = CoroutineScope(Dispatchers.Main)

    private var webPageId: Long = -1

    private var mGestureDetector: GestureDetector? = null
    private lateinit var webClient: SafeWebViewClient
    private var loadError: LoadErrorKind? = null
    private var failedUrl: String? = null
    private var atPageEnd = false
    private var endChecksLeft = 0
    private var pullState = PullState()
    private val mHitRect = Rect()
    private var originalUrlHost: String? = null

    private var tuneEnabled = true
    private var hasTune = false
    private var ruleCounts = TuneRuleCounts()
    private var pluginId: Long? = null
    private val handler = Handler(Looper.getMainLooper())
    private val refreshPull = Runnable { refreshPullIndicator() }
    private val hideToolbar = Runnable {
        binding.layoutQuickToolbar.visibility = View.GONE
        wakeHandle()
    }
    private val dimHandle = Runnable { binding.btnQuickHandle.alpha = HANDLE_DIM_ALPHA }
    private var pageTouched = false
    private val hideStatus = Runnable { binding.tvTuneStatus.visibility = View.GONE }
    private val editLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) onTuneEdited()
    }

    // Cached actions for quick access
    private val hiddenActions = mutableListOf<PluginAction>()
    private val colorActions = mutableListOf<PluginAction>()
    private var scrollAction: PluginAction? = null
    private var gestureTopAction: PluginAction? = null
    private var gestureBottomAction: PluginAction? = null
    private var gnbPrevAction: PluginAction? = null
    private var gnbNextAction: PluginAction? = null
    private var pullTopAction: PluginAction? = null
    private var pullBottomAction: PluginAction? = null

    override fun onResume() {
        super.onResume()
        wakeHandle()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Extend layout into notch / status bar area (Android P+)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode = 
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        
        // Completely hide status bar and expand WebView layout to the screen edges
        window.decorView.systemUiVisibility = (android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)

        binding = ActivityWebBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 상태바는 숨기고 노치까지 쓰는 화면이라 내비게이션 바만 피한다.
        binding.root.padForInsets(WindowInsetsCompat.Type.navigationBars())

        db = AppDatabase.getDatabase(this)
        webPageId = intent.getLongExtra("webpage_id", -1)

        if (webPageId == -1L) {
            Toast.makeText(this, R.string.browser_error_invalid_id, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setupWebView()
        setupListeners()
        loadWebPageData()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun setupWebView() {
        com.hwanyu365.pagetune.util.WebViewConfig.applyCommon(binding.wvBrowser)
        binding.wvBrowser.settings.apply {
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webClient = object : SafeWebViewClient(this, { kind, url -> showLoadError(kind, url) }) {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                atPageEnd = false
                refreshNavButtons()
                pageTouched = false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Cloudflare 통과 쿠키(cf_clearance)는 앱이 죽으면 날아간다. 페이지마다 디스크로 내려 재방문 시 챌린지를 건너뛴다.
                android.webkit.CookieManager.getInstance().flush()
                binding.pbBrowserLoading.visibility = View.GONE
                if (loadError == null) binding.layoutLoadError.visibility = View.GONE
                atPageEnd = false
                refreshNavButtons()
                // 스크롤할 수 없는 페이지는 스크롤 이벤트가 오지 않는다 → 로드 직후 판정해야 맨 아래 버튼이 나온다.
                endChecksLeft = END_CHECK_RETRIES
                view?.post { onBrowserScroll() }
                if (tuneEnabled) {
                    applyColorActions()
                    applyHiddenActions()
                    applyScrollAction()
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                url?.let { newUrl ->
                    try {
                        val newHost = java.net.URL(newUrl).host
                        // 1. Cloudflare challenge domain protection
                        if (newHost.contains("cloudflare") || newHost.contains("challenges")) {
                            return
                        }
                        // 2. Prevent updating DB with external redirect domains
                        if (originalUrlHost != null && newHost != originalUrlHost) {
                            return
                        }
                    } catch (e: Exception) {
                        return
                    }

                    // Update URL in DB when navigation occurs
                    mainScope.launch {
                        withContext(Dispatchers.IO) {
                            db.webPageDao().updateUrl(webPageId, newUrl)
                        }
                    }
                }
            }
        }
        binding.wvBrowser.webViewClient = webClient
        binding.wvBrowser.installSafeDownloads(this, binding.root)
        binding.wvBrowser.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            onBrowserScroll()
            onHandleScroll(scrollY - oldScrollY)
        }
        // 회전해도 화면을 다시 만들지 않고(configChanges) 스크롤 이벤트도 오지 않는다 → 크기가 바뀌면 맨 아래 여부를 다시 판정한다.
        binding.wvBrowser.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) v.post { onBrowserScroll() }
        }

        binding.wvBrowser.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (newProgress < 100) {
                    binding.pbBrowserLoading.visibility = View.VISIBLE
                } else {
                    binding.pbBrowserLoading.visibility = View.GONE
                }
            }
        }
    }

    private fun setupListeners() {
        binding.btnStackPrev.setOnClickListener { triggerClickAction(gnbPrevAction) }
        binding.btnStackNext.setOnClickListener { triggerClickAction(gnbNextAction) }

        binding.btnLoadErrorRetry.setOnClickListener {
            clearLoadError()
            webClient.loadChecked(binding.wvBrowser, failedUrl) { showLoadError(LoadErrorKind.BAD_ADDRESS, null) }
        }

        setupQuickMenu()
    }

    private fun showLoadError(kind: LoadErrorKind, url: String?) {
        loadError = kind
        failedUrl = url
        val (icon, title, message) = when (kind) {
            LoadErrorKind.CANNOT_CONNECT -> Triple(R.drawable.ic_error, R.string.load_error_cannot_connect_title, R.string.load_error_cannot_connect_message)
            LoadErrorKind.NO_RESPONSE -> Triple(R.drawable.ic_error, R.string.load_error_no_response_title, R.string.load_error_no_response_message)
            LoadErrorKind.SECURE_CONNECTION -> Triple(R.drawable.ic_lock, R.string.load_error_secure_title, R.string.load_error_secure_message)
            LoadErrorKind.BAD_ADDRESS -> Triple(R.drawable.ic_error, R.string.load_error_bad_address_title, R.string.load_error_bad_address_message)
            LoadErrorKind.OTHER -> Triple(R.drawable.ic_error, R.string.load_error_other_title, R.string.load_error_other_message)
        }
        binding.ivLoadError.setImageResource(icon)
        binding.tvLoadErrorTitle.setText(title)
        binding.tvLoadErrorMessage.setText(message)
        binding.btnLoadErrorRetry.visibility = if (url == null) View.GONE else View.VISIBLE
        binding.layoutLoadError.visibility = View.VISIBLE
        binding.pbBrowserLoading.visibility = View.GONE
        refreshNavButtons()
        // 오류 화면은 스크롤할 수 없어, 숨은 핸들을 되살릴 방법이 없다.
        if (binding.btnQuickHandle.visibility != View.VISIBLE) showDimHandle()
    }

    private fun clearLoadError() {
        loadError = null
        binding.layoutLoadError.visibility = View.GONE
        refreshNavButtons()
    }

    private fun loadWebPageData() {
        mainScope.launch {
            val data = withContext(Dispatchers.IO) {
                db.webPageDao().getWebPageById(webPageId)
            }
            if (data == null) {
                Toast.makeText(this@WebBrowserActivity, R.string.browser_error_not_found, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }

            readTune(data.pluginId)
            try {
                originalUrlHost = java.net.URL(data.url).host
            } catch (e: Exception) {
                originalUrlHost = null
            }
            webClient.loadChecked(binding.wvBrowser, data.url) { showLoadError(LoadErrorKind.BAD_ADDRESS, null) }
            showTuneStatus()
        }
    }

    /** 연결된 Tune 의 규칙을 읽어 분류하고, 규칙에 의존하는 화면 요소를 갱신한다. */
    private suspend fun readTune(linkedPluginId: Long?) {
        val pluginWithActions = linkedPluginId?.let {
            withContext(Dispatchers.IO) { db.pluginDao().getPluginWithActions(it) }
        }
        pluginId = pluginWithActions?.plugin?.id
        hasTune = pluginWithActions != null
        classifyActions(pluginWithActions?.actions.orEmpty())
        ruleCounts = TuneRuleCounts.of(pluginWithActions?.actions.orEmpty())
        setupGestureControls()
        refreshTuneUi()
    }

    private fun onBrowserScroll() {
        val wv = binding.wvBrowser
        // 문서 높이가 0 인 동안은 판정할 수 없고, 높이가 생겨도 알려 주는 이벤트가 없다 → 로드 직후에 한해 잠시 뒤 다시 본다.
        if (wv.contentHeight == 0 && endChecksLeft-- > 0) wv.postDelayed({ onBrowserScroll() }, END_CHECK_DELAY_MS)
        @Suppress("DEPRECATION")
        val remainingPx = wv.contentHeight * wv.scale - (wv.scrollY + wv.height)
        atPageEnd = PageEnd.reached(wv.contentHeight, remainingPx / resources.displayMetrics.density)
        refreshNavButtons()
    }

    private fun navButtonCount() = listOfNotNull(gnbPrevAction, gnbNextAction).size

    private fun refreshNavButtons() {
        val active = tuneEnabled && loadError == null
        val stacked = active && atPageEnd && navButtonCount() > 0
        binding.layoutGnbStack.visibility = if (stacked) View.VISIBLE else View.GONE
        binding.btnStackPrev.visibility = if (gnbPrevAction != null) View.VISIBLE else View.GONE
        binding.btnStackNext.visibility = if (gnbNextAction != null) View.VISIBLE else View.GONE
        val stackHeight = listOf(binding.btnStackPrev, binding.btnStackNext).filter { it.visibility == View.VISIBLE }.sumOf { it.layoutParams.height }
        binding.tvPullBottom.translationY = if (stacked) -stackHeight.toFloat() else 0f
    }

    private fun refreshTuneUi() {
        refreshNavButtons()

        binding.btnQuickToggle.isEnabled = hasTune
        binding.btnQuickToggle.alpha = if (hasTune) 1f else 0.4f
        binding.btnQuickToggle.contentDescription =
            getString(if (tuneEnabled) R.string.quick_tune_off else R.string.quick_tune_on)
        binding.btnQuickToggle.setImageResource(if (tuneEnabled) R.drawable.ic_toggle_on else R.drawable.ic_toggle_off)
        binding.btnQuickEdit.contentDescription =
            getString(if (hasTune) R.string.quick_edit_tune else R.string.quick_create_tune)
        binding.btnQuickEdit.setImageResource(if (hasTune) R.drawable.ic_edit else R.drawable.ic_add)
    }

    private fun showTuneStatus() {
        val text = when {
            !hasTune -> return
            !tuneEnabled -> getString(R.string.tune_status_off)
            else -> {
                val parts = ruleCounts.nonZero().map { (kind, n) ->
                    getString(
                        when (kind) {
                            TuneRuleCounts.Kind.HIDE -> R.string.tune_kind_hide
                            TuneRuleCounts.Kind.COLOR -> R.string.tune_kind_color
                            TuneRuleCounts.Kind.CLICK -> R.string.tune_kind_click
                            TuneRuleCounts.Kind.START -> R.string.tune_kind_start
                        }, n
                    )
                }
                if (parts.isEmpty()) getString(R.string.tune_status_no_rules)
                else getString(R.string.tune_status_on, parts.joinToString(", "))
            }
        }
        binding.tvTuneStatus.text = text
        binding.tvTuneStatus.visibility = View.VISIBLE
        handler.removeCallbacks(hideStatus)
        handler.postDelayed(hideStatus, STATUS_MILLIS)
    }

    private fun setupQuickMenu() {
        // 상태바는 숨겨도 컷아웃·둥근 모서리 안쪽에 둔다.
        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutQuickOverlay) { v, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars()
            )
            v.updatePadding(left = safe.left, top = safe.top, right = safe.right)
            insets
        }
        binding.btnQuickHandle.setOnClickListener {
            if (binding.layoutQuickToolbar.visibility == View.VISIBLE) {
                handler.removeCallbacks(hideToolbar)
                binding.layoutQuickToolbar.visibility = View.GONE
                wakeHandle()
            } else {
                binding.layoutQuickToolbar.visibility = View.VISIBLE
                wakeHandle()
                scheduleToolbarHide()
            }
        }
        binding.btnQuickBack.setOnClickListener {
            scheduleToolbarHide()
            if (binding.wvBrowser.canGoBack()) {
                clearLoadError()
                binding.wvBrowser.goBack()
            } else {
                finish()
            }
        }
        binding.btnQuickRefresh.setOnClickListener {
            scheduleToolbarHide()
            when {
                loadError == null -> binding.wvBrowser.reload()
                failedUrl != null -> binding.btnLoadErrorRetry.performClick()
            }
        }
        binding.btnQuickShare.setOnClickListener {
            scheduleToolbarHide()
            val url = binding.wvBrowser.url ?: return@setOnClickListener
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
            startActivity(Intent.createChooser(send, getString(R.string.quick_share)))
        }
        binding.btnQuickToggle.setOnClickListener {
            scheduleToolbarHide()
            tuneEnabled = !tuneEnabled
            refreshTuneUi()
            showTuneStatus()
            binding.wvBrowser.reload()
        }
        binding.btnQuickEdit.setOnClickListener {
            scheduleToolbarHide()
            openTuneEdit()
        }
    }

    private fun scheduleToolbarHide() {
        handler.removeCallbacks(hideToolbar)
        handler.postDelayed(hideToolbar, quietMillis())
    }

    private fun quietMillis(): Long {
        val timeout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(AccessibilityManager::class.java)
                .getRecommendedTimeoutMillis(TOOLBAR_MILLIS, AccessibilityManager.FLAG_CONTENT_CONTROLS)
        } else {
            TOOLBAR_MILLIS
        }
        return timeout.toLong()
    }

    private fun wakeHandle() {
        handler.removeCallbacks(dimHandle)
        binding.btnQuickHandle.visibility = View.VISIBLE
        binding.btnQuickHandle.alpha = 1f
        if (binding.layoutQuickToolbar.visibility != View.VISIBLE) handler.postDelayed(dimHandle, quietMillis())
    }

    private fun showDimHandle() {
        handler.removeCallbacks(dimHandle)
        binding.btnQuickHandle.alpha = HANDLE_DIM_ALPHA
        binding.btnQuickHandle.visibility = View.VISIBLE
    }

    // 툴바가 열린 동안에는 핸들이 툴바의 일부라 숨기지 않는다.
    private fun onHandleScroll(dy: Int) {
        if (binding.layoutQuickToolbar.visibility == View.VISIBLE || dy == 0) return
        if (dy > 0) {
            // 시작 위치 규칙이 있으면 손대기 전의 아래 스크롤은 위치 이동으로 본다 → 사용자가 읽으려고 내린 것이 아니다.
            val movingToStart = tuneEnabled && scrollAction != null && !pageTouched
            if (!movingToStart) binding.btnQuickHandle.visibility = View.INVISIBLE
        } else if (binding.btnQuickHandle.visibility != View.VISIBLE) {
            showDimHandle()
        }
    }

    private fun openTuneEdit() {
        val intent = Intent(this, PluginEditActivity::class.java)
            .putExtra(PluginEditActivity.EXTRA_LOAD_URL, binding.wvBrowser.url)
        val current = pluginId
        if (current != null) intent.putExtra("plugin_id", current)
        else intent.putExtra(PluginEditActivity.EXTRA_LINK_WEBPAGE_ID, webPageId)
        editLauncher.launch(intent)
    }

    /** 저장하고 돌아오면 웹페이지·Tune 을 DB 에서 다시 읽어 켠 상태로 적용한다. */
    private fun onTuneEdited() {
        mainScope.launch {
            val data = withContext(Dispatchers.IO) { db.webPageDao().getWebPageById(webPageId) } ?: return@launch
            tuneEnabled = true
            readTune(data.pluginId)
            binding.wvBrowser.reload()
            showTuneStatus()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private companion object {
        const val TOOLBAR_MILLIS = 4000
        const val HANDLE_DIM_ALPHA = 0.4f
        const val STATUS_MILLIS = 3000L
        const val END_CHECK_RETRIES = 10
        const val END_CHECK_DELAY_MS = 200L
    }

    private fun classifyActions(actions: List<PluginAction>) {
        hiddenActions.clear()
        colorActions.clear()
        scrollAction = null
        gestureTopAction = null
        gestureBottomAction = null
        gnbPrevAction = null
        gnbNextAction = null
        pullTopAction = null
        pullBottomAction = null

        actions.forEach { action ->
            if (action.actionType == "hidden") {
                hiddenActions.add(action)
            } else if (action.actionType == "color") {
                colorActions.add(action)
            } else if (action.actionType == "scroll") {
                scrollAction = action
            } else if (action.actionType == "click") {
                when (action.triggerType) {
                    "gesture_top" -> gestureTopAction = action
                    "gesture_bottom" -> gestureBottomAction = action
                    "gnb_prev" -> gnbPrevAction = action
                    "gnb_next" -> gnbNextAction = action
                    "pull_top" -> pullTopAction = action
                    "pull_bottom" -> pullBottomAction = action
                }
            }
        }
    }

    private fun applyColorActions() {
        if (colorActions.isEmpty()) return
        binding.wvBrowser.evaluateJavascript(JsScripts.getColorScriptFor(colorActions), null)
    }

    private fun applyScrollAction() {
        val action = scrollAction ?: return
        val y = runCatching { JSONObject(action.targetSelector).getInt("y") }.getOrNull() ?: return
        binding.wvBrowser.evaluateJavascript(JsScripts.getScrollScript(y), null)
    }

    private fun applyHiddenActions() {
        if (hiddenActions.isEmpty()) return
        val script = JsScripts.getMutationObserverHideScript(hiddenActions.map { it.targetSelector })
        binding.wvBrowser.evaluateJavascript(script, null)
    }

    private fun onPullTouch(e: MotionEvent) {
        val density = resources.displayMetrics.density
        val x = e.x / density
        val y = e.y / density
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val active = tuneEnabled && loadError == null
                pullState = PullNavigation.onDown(
                    x, y,
                    atTop = !binding.wvBrowser.canScrollVertically(-1),
                    atBottom = !binding.wvBrowser.canScrollVertically(1),
                    topEnabled = active && pullTopAction != null,
                    bottomEnabled = active && pullBottomAction != null,
                )
            }
            MotionEvent.ACTION_POINTER_DOWN -> pullState = PullNavigation.onSecondPointer(pullState)
            MotionEvent.ACTION_MOVE -> {
                val armedBefore = pullState.armedAtMs
                pullState = PullNavigation.onMove(pullState, x, y, e.eventTime)
                // 손가락을 멈추면 MOVE 가 오지 않는다 → 멈춤 시간이 지난 뒤 안내를 직접 갱신한다.
                if (pullState.armedAtMs != null && pullState.armedAtMs != armedBefore) {
                    handler.removeCallbacks(refreshPull)
                    handler.postDelayed(refreshPull, PullNavigation.HOLD_MS)
                }
            }
            MotionEvent.ACTION_UP -> {
                when (PullNavigation.onUp(pullState, e.eventTime)) {
                    PullSide.TOP -> triggerClickAction(pullTopAction)
                    PullSide.BOTTOM -> triggerClickAction(pullBottomAction)
                    null -> Unit
                }
                pullState = PullNavigation.onCancel()
            }
            MotionEvent.ACTION_CANCEL -> pullState = PullNavigation.onCancel()
        }
        if (pullState.armedAtMs == null) handler.removeCallbacks(refreshPull)
        refreshPullIndicator()
    }

    private fun refreshPullIndicator() {
        fun show(view: TextView, side: PullSide) {
            val visible = pullState.showing && pullState.side == side
            view.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible) view.setText(if (PullNavigation.isReady(pullState, SystemClock.uptimeMillis())) R.string.browser_pull_release else R.string.browser_pull)
        }
        show(binding.tvPullTop, PullSide.TOP)
        show(binding.tvPullBottom, PullSide.BOTTOM)
    }

    private fun triggerClickAction(action: PluginAction?) {
        if (action == null) return
        val script = JsScripts.getClickEventScript(action.targetSelector)
        binding.wvBrowser.evaluateJavascript(script) { result ->
            val url = runCatching { JSONTokener(result).nextValue() as? String }.getOrNull() ?: return@evaluateJavascript
            webClient.openUserLink(binding.wvBrowser, url)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestureControls() {
        val hasGesture = (gestureTopAction != null || gestureBottomAction != null)
        binding.wvBrowser.setOnTouchListener { _, motionEvent ->
            if (motionEvent.actionMasked == MotionEvent.ACTION_DOWN) pageTouched = true
            onPullTouch(motionEvent)
            mGestureDetector?.onTouchEvent(motionEvent) ?: false
        }
        if (!hasGesture) {
            mGestureDetector = null
            return
        }

        // Determine area percent from active gesture actions
        val areaPercentVal = gestureTopAction?.gestureAreaPercent 
            ?: gestureBottomAction?.gestureAreaPercent 
            ?: 40

        mGestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!tuneEnabled || loadError != null) return false
                binding.wvBrowser.getHitRect(mHitRect)
                val areaPercent = areaPercentVal / 100f
                val prevHitY = mHitRect.bottom * areaPercent
                val nextHitY = mHitRect.bottom - prevHitY
                val touchY = e.y.toInt()

                if (touchY < prevHitY && gestureTopAction != null) {
                    triggerClickAction(gestureTopAction)
                    return true
                } else if (touchY > nextHitY && gestureBottomAction != null) {
                    triggerClickAction(gestureBottomAction)
                    return true
                }
                return super.onDoubleTap(e)
            }
        })
    }

}
