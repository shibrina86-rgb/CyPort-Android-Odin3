package com.cyport.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Launcher. Five tabs:
 *   GAME     — start, picture (render size, widescreen, FPS limit), shader cache;
 *   GRAPHICS — Vulkan driver, GPU Turbo, frame generation (LSFG), a note on the in-game graphics presets;
 *   SYSTEM   — file access, game folder (its logs/ subfolder holds the logs) and the game file check, in-game HUD /
 *              on-screen controller, about;
 *   DEBUG    — everything that exists for diagnosing a run (time-limited run, debug logs, Turnip / ir3 flags), behind
 *              one switch: off = the game starts as if none of it was set;
 *   LOGS     — the last log.
 * The interface is English by default; the EN / RU switch in the top bar changes it (L10n) and rebuilds the activity.
 */
class MainActivity : Activity() {
    companion object {
        private const val REQ_MANAGE_STORAGE = 1001
        private const val REQ_PICK_TREE = 1002
        private const val REQ_EXPORT_LOG = 1003
        private const val REQ_PICK_DRIVER = 1004
        private const val REQ_PICK_LSFG = 1005
        // "_v2": the tab order changed in 0.1.98 (an old index would open another page).
        private const val KEY_UI_TAB = "ui_tab_v2"

        private val TABS: List<Pair<String, String>>
            get() = listOf("▶" to tr("게임", "ИГРА"), "◈" to tr("그래픽", "ГРАФИКА"), "⚙" to tr("시스템", "СИСТЕМА"),
                "⚒" to tr("디버그", "ОТЛАДКА"), "≡" to tr("로그", "ЛОГИ"))
        private const val TAB_PLAY = 0
        private const val TAB_GFX = 1
        private const val TAB_SYSTEM = 2
        private const val TAB_DEBUG = 3
        private const val TAB_LOGS = 4

        /** RAM the kernel manages, MiB (/proc/meminfo MemTotal: a little under the advertised size), 0 = unreadable. */
        private val DEVICE_RAM_MB: Int by lazy {
            try {
                File("/proc/meminfo").useLines { lines ->
                    lines.first { it.startsWith("MemTotal:") }.split(Regex("\\s+"))[1].toLong() / 1024
                }.toInt()
            } catch (_: Exception) {
                0
            }
        }

        /**
         * "Memory the game sees" choices, MiB (0 = the device's real RAM). Only sizes below the phone's own RAM: an
         * 8 GB phone (~7.4 GiB managed) is not offered "8 GB", which would be more than it has.
         */
        private val GAME_RAM_OPTIONS_MB: List<Int>
            get() = listOf(0) + listOf(8192, 6144, 4096).filter { DEVICE_RAM_MB == 0 || it < DEVICE_RAM_MB }
        private val GAME_RAM_LABELS: List<String>
            get() = GAME_RAM_OPTIONS_MB.map { if (it == 0) tr("자동", "АВТО") else tr("${it / 1024} GB", "${it / 1024} ГБ") }
    }

    private lateinit var ui: CyberFactory

    // Persistent state (SharedPreferences: only the launcher writes these)
    private var renderHeight = GameActivity.DEFAULT_RENDER_HEIGHT
    private var alarmSec = 0
    private var driverId = DriverStore.SYSTEM_ID
    private val tuFlags = mutableSetOf<String>()
    private var tuAutotune = ""
    private var ir3Debug = ""
    private var debugMode = false
    private var debugLog = false
    private var shaderDebug = false
    private var gpuBreadcrumbs = false
    private var perfDiag = true
    private var psoWarmup = true
    private var abFlags = 0  // CyPortJni.AB_*: old code paths for A/B runs (debug mode only)
    /** Memory the game is told the machine has, MiB; 0 = the device's real RAM. */
    private var gameRamMb = 0

    // Values the in-game panel changes too (a file both processes read; reloaded on every resume).
    private var live = LiveSettings()
    private var widescreen: Boolean
        get() = live.widescreen
        set(v) { live.widescreen = v }

    // Views
    private val pages = mutableListOf<View>()
    private val navItems = mutableListOf<LinearLayout>()
    private lateinit var playStatusBox: LinearLayout
    private lateinit var resolutionBtn: Button
    private lateinit var tuAutotuneBtn: Button
    private lateinit var ir3DebugBtn: Button
    private lateinit var driversBox: LinearLayout
    private lateinit var tuDebugValue: TextView
    private lateinit var tuDebugExtra: EditText
    private val tuChecks = mutableMapOf<String, android.widget.CheckBox>()
    private lateinit var turboSelect: (Int) -> Unit
    private lateinit var lsfgStatusText: TextView
    private lateinit var debugBody: LinearLayout
    private lateinit var permStatusText: TextView
    private lateinit var permButton: Button
    private lateinit var pathEdit: EditText
    private lateinit var gameStatusText: TextView
    private lateinit var storageOwnedText: TextView
    private lateinit var moveToAppStorageBtn: Button
    private lateinit var startButton: Button
    // Above the start button: why the game cannot start (red), tap = details.
    private lateinit var startBlockBox: LinearLayout
    // The game file check (GameFiles): the last result, the folder it was for, a counter that drops stale results.
    private var filesCheck: GameFiles.Result? = null
    private var filesCheckRoot: String? = null
    private var filesCheckGen = 0
    private var filesCheckRunning = false
    private lateinit var logMetaText: TextView
    private lateinit var logPreviewText: TextView
    private var updateStatusText: TextView? = null
    private var lastUpdateResult: UpdateChecker.CheckResult? = null
    // Setters of the controls that mirror LiveSettings (the game may have changed the values meanwhile).
    private val liveSync = ArrayList<() -> Unit>()

    private var selectedLogFile: File? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun prefs() = getSharedPreferences(LogStorage.PREFS_NAME, MODE_PRIVATE)
    private fun dataDir(): File = File(filesDir, "cp2077_data")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        L10n.load(this)
        DriverStore.ensureOdinDriver(this)
        BundledLsfg.ensure(this)
        ui = CyberFactory(this)
        window.statusBarColor = Cyber.BG
        window.navigationBarColor = Cyber.BLACK
        loadPrefs()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Cyber.BG)
        }
        root.addView(buildTopBar())

        val pageHost = FrameLayout(this)
        listOf(buildPlayPage(), buildGraphicsPage(), buildSystemPage(), buildDebugPage(), buildLogsPage()).forEach { content ->
            val scroll = ScrollView(this).apply {
                isFillViewport = true
                isVerticalScrollBarEnabled = false
                addView(content)
            }
            pages += scroll
            pageHost.addView(scroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        root.addView(pageHost, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val nav = buildNavBar()
        root.addView(nav)
        // targetSdk 35 draws edge-to-edge: keep the header below the status bar and the tabs above the
        // gesture bar (the nav background still extends under it).
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, 0)
            nav.setPadding(dp(6), 0, dp(6), dp(6) + bars.bottom)
            insets
        }
        setContentView(root)
        selectTab(prefs().getInt(KEY_UI_TAB, TAB_PLAY).coerceIn(0, TABS.size - 1))
        if (UpdateChecker.isAutoCheckEnabled(this)) {
            runUpdateCheck(manual = false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (DataPack.openIfNeeded(this)) return
        BundledLsfg.ensure(this)
        // The in-game panel may have changed these while the launcher was in the background.
        live = LiveSettings.load(this)
        if (packageName.endsWith(".odin3") && live.frameGen == 0 && lsfgDll().isFile &&
            !prefs().getBoolean("odin3_lsfg_enabled_once", false)
        ) {
            live.frameGen = 2
            live.save(this)
            prefs().edit().putBoolean("odin3_lsfg_enabled_once", true).apply()
        }
        liveSync.forEach { it() }
        if (packageName.endsWith(".odin3") && ::pathEdit.isInitialized) {
            val curPath = pathEdit.text.toString().trim()
            val resolved = LogStorage.gameRoot(this)
            if (curPath != resolved && !File(curPath, GameFiles.EXE).isFile && File(resolved, GameFiles.EXE).isFile) {
                pathEdit.setText(resolved)
                savePrefs()
            }
        }
        // Files may have been copied or removed meanwhile: check the game folder again (the old result shows until then).
        checkGameFiles(force = true)
        refreshStatus()
        refreshDrivers()
        refreshLsfg()
        loadLatestOrSelectedLog(forceLatest = true)
    }

    override fun onPause() {
        super.onPause()
        savePrefs()
    }

    // ---------------------------------------------------------------- prefs

    private fun loadPrefs() {
        val p = prefs()
        live = LiveSettings.load(this)
        val defaultHeight = if (packageName.endsWith(".odin3")) 720 else GameActivity.DEFAULT_RENDER_HEIGHT
        renderHeight = GameActivity.resolutionForHeight(
            p.getInt(LogStorage.KEY_RENDER_HEIGHT, defaultHeight),
        ).third
        alarmSec = when (p.getInt(LogStorage.KEY_ALARM_SEC, 0)) { 30 -> 30; 15 -> 15; else -> 0 }
        driverId = p.getString(LogStorage.KEY_VK_DRIVER, DriverStore.SYSTEM_ID) ?: DriverStore.SYSTEM_ID
        tuFlags.clear()
        tuFlags += TuDebugFlags.parse(p.getString(LogStorage.KEY_TU_DEBUG, "") ?: "")
        tuAutotune = (p.getString(LogStorage.KEY_TU_AUTOTUNE, "") ?: "")
            .let { v -> if (TuDebugFlags.AUTOTUNE_ALGOS.any { it.name == v }) v else "" }
        ir3Debug = (p.getString(LogStorage.KEY_IR3_DEBUG, "") ?: "")
            .let { v -> if (TuDebugFlags.IR3_DEBUG_OPTIONS.any { it.name == v }) v else "" }
        debugLog = p.getBoolean(LogStorage.KEY_DEBUG_LOG, false)
        shaderDebug = p.getBoolean(LogStorage.KEY_SHADER_DEBUG, false)
        perfDiag = p.getBoolean(LogStorage.KEY_PERF_DIAG, true)
        gpuBreadcrumbs = p.getBoolean(LogStorage.KEY_GPU_BREADCRUMBS, false)
        psoWarmup = p.getBoolean(LogStorage.KEY_PSO_WARMUP, true)
        abFlags = p.getInt(LogStorage.KEY_AB_FLAGS, 0).let { f ->
            // A CPU count above this phone's cores (settings carried over from another phone) falls back to "System".
            val count = (f and CyPortJni.EXP_CPU_COUNT_MASK) ushr CyPortJni.EXP_CPU_COUNT_SHIFT
            if (count > LiveSettings.CPU_COUNT) f and CyPortJni.EXP_CPU_COUNT_MASK.inv() else f
        }
        gameRamMb = p.getInt(LogStorage.KEY_GAME_RAM_MB, 0).let { if (it in GAME_RAM_OPTIONS_MB) it else 0 }
        // First start of a build with the debug switch: an installation that already has saved settings keeps
        // behaving exactly as before (its diagnostics, flags and run limit stay applied); a fresh one starts clean.
        debugMode = if (p.contains(LogStorage.KEY_DEBUG_MODE)) p.getBoolean(LogStorage.KEY_DEBUG_MODE, false)
        else p.contains(LogStorage.KEY_PERF_DIAG) || p.contains(LogStorage.KEY_TU_DEBUG)
    }

    /** Back to the built-in layout for one scheme of on-screen controls (the editor itself lives in the game). */
    private fun resetControlLayout(scheme: String) {
        val layout = ControlLayout.load(this)
        if (!layout.hasChanges(scheme)) {
            Toast.makeText(this, tr("이미 기본 배치입니다", "Эта раскладка и так стандартная"), Toast.LENGTH_SHORT).show()
            return
        }
        layout.resetScheme(scheme)
        layout.save(this)
        Toast.makeText(this, tr("배치를 초기화했습니다", "Раскладка сброшена"), Toast.LENGTH_SHORT).show()
    }

    private fun savePrefs() {
        if (!::pathEdit.isInitialized || !::tuDebugExtra.isInitialized) return
        prefs().edit()
            .putString(LogStorage.KEY_GAME_ROOT, pathEdit.text.toString().trim())
            .remove(LogStorage.KEY_LOG_DIR)
            .putInt(LogStorage.KEY_ALARM_SEC, alarmSec)
            .putBoolean(LogStorage.KEY_DEBUG_MODE, debugMode)
            .putBoolean(LogStorage.KEY_DEBUG_LOG, debugLog)
            .putBoolean(LogStorage.KEY_SHADER_DEBUG, shaderDebug)
            .putInt(LogStorage.KEY_RENDER_HEIGHT, renderHeight)
            .putString(LogStorage.KEY_VK_DRIVER, driverId)
            .putBoolean(LogStorage.KEY_PERF_DIAG, perfDiag)
            .putBoolean(LogStorage.KEY_GPU_BREADCRUMBS, gpuBreadcrumbs)
            .putBoolean(LogStorage.KEY_PSO_WARMUP, psoWarmup)
            .putInt(LogStorage.KEY_AB_FLAGS, abFlags)
            .putInt(LogStorage.KEY_GAME_RAM_MB, gameRamMb)
            .putString(LogStorage.KEY_TU_DEBUG, TuDebugFlags.ALL.map { it.name }.filter { it in tuFlags }.joinToString(","))
            .putString(LogStorage.KEY_TU_DEBUG_EXTRA, tuDebugExtra.text.toString().trim())
            .putString(LogStorage.KEY_TU_AUTOTUNE, tuAutotune)
            .putString(LogStorage.KEY_IR3_DEBUG, ir3Debug)
            .apply()
        live.save(this)
    }

    private fun tuDebugString(): String = TuDebugFlags.join(tuFlags, tuDebugExtra.text.toString())

    private fun autotuneButtonLabel(): String = "TU_AUTOTUNE_ALGO: ${TuDebugFlags.autotuneLabel(tuAutotune)}"

    private fun chooseAutotuneDialog() {
        val algos = TuDebugFlags.AUTOTUNE_ALGOS
        val items = algos.map { (if (it.name.isEmpty()) "default" else it.name) + " — " + it.hint }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("TU_AUTOTUNE_ALGO")
            .setSingleChoiceItems(items, algos.indexOfFirst { it.name == tuAutotune }) { dlg, which ->
                tuAutotune = algos[which].name
                tuAutotuneBtn.text = autotuneButtonLabel()
                savePrefs()
                refreshStatus()
                dlg.dismiss()
            }
            .setNegativeButton(tr("취소", "Отмена"), null)
            .show()
    }

    private fun ir3DebugButtonLabel(): String = "IR3_SHADER_DEBUG: ${TuDebugFlags.ir3DebugLabel(ir3Debug)}"

    private fun chooseIr3DebugDialog() {
        val opts = TuDebugFlags.IR3_DEBUG_OPTIONS
        val items = opts.map { (if (it.name.isEmpty()) tr("미설정", "не задано") else it.name) + " — " + it.hint }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("IR3_SHADER_DEBUG")
            .setSingleChoiceItems(items, opts.indexOfFirst { it.name == ir3Debug }) { dlg, which ->
                ir3Debug = opts[which].name
                ir3DebugBtn.text = ir3DebugButtonLabel()
                savePrefs()
                refreshStatus()
                dlg.dismiss()
            }
            .setNegativeButton(tr("취소", "Отмена"), null)
            .show()
    }

    // ---------------------------------------------------------------- chrome

    private fun buildTopBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(18), dp(18), dp(10))
        val brand = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(TextView(this@MainActivity).apply {
                text = "CYPORT"
                setTextColor(Cyber.YELLOW)
                textSize = 26f
                typeface = Cyber.SANS_COND
                letterSpacing = 0.06f
                // Chromatic offset: a cyan ghost of the logo slightly to the left.
                setShadowLayer(0.01f, -dp(2).toFloat(), 0f, Cyber.CYAN)
            })
            addView(TextView(this@MainActivity).apply {
                text = "  // CP2077"
                setTextColor(Cyber.RED)
                textSize = 14f
                typeface = Cyber.MONO_BOLD
                setPadding(0, 0, 0, dp(4))
            })
            // Interface language: the active one is lit; tapping the other saves the settings and rebuilds the
            // activity in that language (the game process reads the choice at its next start).
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            listOf(false to "한국어", true to "RU").forEach { (ru, code) ->
                addView(TextView(this@MainActivity).apply {
                    text = code
                    textSize = 12f
                    typeface = Cyber.MONO_BOLD
                    letterSpacing = 0.06f
                    setTextColor(if (L10n.russian == ru) Cyber.YELLOW else Cyber.MUTED)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    contentDescription = if (ru) "Русский" else "한국어"
                    setOnClickListener {
                        if (L10n.russian != ru) {
                            savePrefs()
                            L10n.setRussian(this@MainActivity, ru)
                            recreate()
                        }
                    }
                })
            }
        }
        addView(brand)
        addView(TextView(this@MainActivity).apply {
            text = "${Build.MANUFACTURER} ${Build.MODEL} · ${SocNames.brand()} · ANDROID ${Build.VERSION.RELEASE} · v${appVersion()}".uppercase()
            setTextColor(Cyber.MUTED)
            textSize = 10f
            typeface = Cyber.MONO
            letterSpacing = 0.05f
            setPadding(0, dp(2), 0, dp(10))
        })
        // Neon rule with a "glitch" segment.
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(View(this@MainActivity).apply { setBackgroundColor(Cyber.YELLOW) },
                LinearLayout.LayoutParams(dp(56), dp(3)))
            addView(View(this@MainActivity).apply { setBackgroundColor(Cyber.CYAN) },
                LinearLayout.LayoutParams(dp(14), dp(3)).apply { leftMargin = dp(4) })
            addView(View(this@MainActivity).apply { setBackgroundColor(Cyber.LINE) },
                LinearLayout.LayoutParams(0, dp(1), 1f).apply { leftMargin = dp(4); topMargin = dp(1) })
        })
    }

    private fun buildNavBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(Cyber.BLACK)
        setPadding(dp(6), 0, dp(6), dp(6))
        TABS.forEachIndexed { i, (glyph, label) ->
            val item = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, 0, 0, dp(6))
                addView(View(this@MainActivity), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2)))
                addView(TextView(this@MainActivity).apply {
                    text = glyph
                    textSize = 17f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(7), 0, 0)
                })
                addView(TextView(this@MainActivity).apply {
                    text = label
                    textSize = 9f
                    typeface = Cyber.MONO_BOLD
                    letterSpacing = 0.06f
                    gravity = Gravity.CENTER
                    maxLines = 1
                })
                setOnClickListener { selectTab(i) }
            }
            navItems += item
            addView(item, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun selectTab(index: Int) {
        pages.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        navItems.forEachIndexed { i, item ->
            val on = i == index
            item.getChildAt(0).setBackgroundColor(if (on) Cyber.YELLOW else 0)
            (item.getChildAt(1) as TextView).setTextColor(if (on) Cyber.YELLOW else Cyber.DIM)
            (item.getChildAt(2) as TextView).setTextColor(if (on) Cyber.YELLOW else Cyber.MUTED)
        }
        prefs().edit().putInt(KEY_UI_TAB, index).apply()
        if (index == TAB_LOGS) loadLatestOrSelectedLog(forceLatest = false)
    }

    private fun pageColumn(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(20))
    }

    // ---------------------------------------------------------------- page: play

    private fun buildPlayPage(): View {
        val col = pageColumn()

        val hero = ui.panel(Cyber.YELLOW)
        hero.addView(ui.header("01", tr("실행", "Запуск"), "NC-2077 // MACOS ARM64"))
        hero.addView(TextView(this).apply {
            text = "CYBERPUNK 2077"
            setTextColor(Cyber.TEXT)
            textSize = 28f
            typeface = Cyber.SANS_COND
            letterSpacing = 0.04f
            setShadowLayer(0.01f, dp(2).toFloat(), 0f, 0x88FF003C.toInt())
        })
        playStatusBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        hero.addView(playStatusBox)
        startBlockBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = CutCornerDrawable(0x33FF003C, Cyber.RED, dp(1).toFloat(), dp(10).toFloat())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        hero.addView(startBlockBox, ui.full(View(this), 10))
        startButton = ui.primary(tr("시작", "Запустить")) { launchGame() }
        hero.addView(startButton, ui.full(View(this), 12))
        col.addView(hero, ui.panelLp())

        val pic = ui.panel(Cyber.CYAN)
        pic.addView(ui.header("02", tr("화면", "Картинка"), "RENDER"))
        pic.addView(ui.label(tr("렌더링 해상도", "Разрешение рендера"), top = 0))
        resolutionBtn = ui.ghost(resolutionLabel(), Cyber.YELLOW) { chooseResolutionDialog() }
        pic.addView(resolutionBtn, ui.full(View(this), 0))
        val (wideRow, wideSw) = ui.toggle(
            tr("와이드 화면", "Широкий экран"),
            tr("16:9 대신 기기의 화면 비율로 렌더링해 검은 여백 없이 넓은 시야를 표시합니다. 단순 화면 늘이기가 아닙니다. 같은 높이에서 픽셀 수와 GPU 부하가 증가합니다. 게임에서도 전환할 수 있습니다.",
                "Игра рендерит в пропорциях экрана телефона, а не 16:9: картинка на всю ширину, без чёрных полос " +
                "(настоящий более широкий обзор, не растяжение). Пикселей больше — при той же высоте нагрузка на GPU " +
                "выше. Переключается и в игре."),
            widescreen,
        ) {
            widescreen = it
            resolutionBtn.text = resolutionLabel()
            savePrefs()
            refreshStatus()
        }
        pic.addView(wideRow)
        liveSync += {
            if (wideSw.isChecked != live.widescreen) wideSw.isChecked = live.widescreen
            resolutionBtn.text = resolutionLabel()
        }
        val (fpsBox, fpsBar) = ui.slider(tr("FPS 제한", "Лимит FPS"), LiveSettings.FPS_SLIDER_OFF, LiveSettings.FPS_LIMIT_MAX,
            LiveSettings.fpsToSlider(live.fpsLimit), { LiveSettings.fpsSliderText(it) },
            onChange = { live.fpsLimit = LiveSettings.fpsFromSlider(it) },
            onDone = { live.save(this); refreshStatus() },
            step = LiveSettings.FPS_STEP,
        )
        pic.addView(fpsBox)
        pic.addView(ui.body(tr("게임의 프레임 간격을 일정하게 합니다. 그래픽 탭에서 프레임 생성을 켰다면 안정적으로 유지되는 실제 FPS보다 제한을 조금 낮추세요.",
            "Ровный темп кадров игры. С генерацией кадров (вкладка «Графика») ставьте лимит чуть ниже " +
            "того, что игра держит стабильно."), Cyber.DIM, 11f))
        liveSync += {
            syncBar(fpsBar, ui.sliderProgress(LiveSettings.fpsToSlider(live.fpsLimit), LiveSettings.FPS_SLIDER_OFF,
                LiveSettings.FPS_LIMIT_MAX, LiveSettings.FPS_STEP))
        }
        col.addView(pic, ui.panelLp())

        val pso = ui.panel(Cyber.YELLOW)
        pso.addView(ui.header("03", tr("셰이더", "Шейдеры"), "PSO"))
        pso.addView(ui.toggle(
            tr("시작 시 PSO 사전 컴파일", "Прогрев PSO при запуске"),
            tr("수집된 PSO 중 아직 없는 항목을 먼저 컴파일해 게임의 끊김을 줄입니다.",
                "Сначала докомпилируются недостающие записанные PSO — меньше фризов в игре."),
            psoWarmup,
        ) { psoWarmup = it; savePrefs() }.first)
        pso.addView(ui.row(
            ui.ghost(tr("지금 컴파일", "Скомпилировать сейчас")) { launchGame(psoWarmupOnly = true) },
            ui.ghost(tr("캐시 삭제", "Очистить кэш"), Cyber.RED) { clearCacheDialog() },
        ))
        col.addView(pso, ui.panelLp())
        return col
    }

    /** Long side / short side of this phone's screen. */
    private fun screenAspect(): Double {
        val b = windowManager.currentWindowMetrics.bounds
        return maxOf(b.width(), b.height()).toDouble() / minOf(b.width(), b.height()).coerceAtLeast(1)
    }

    private fun resolutionLabel(): String {
        val (name, w, h) = GameActivity.resolutionForHeight(renderHeight)
        val aspect = screenAspect()
        return if (widescreen && aspect > 16.0 / 9.0 + 0.01) tr("$name · ${GameActivity.wideWidth(h, aspect)}×$h (와이드)", "$name · ${GameActivity.wideWidth(h, aspect)}×$h (широкий)")
        else "$name · $w×$h"
    }

    private fun chooseResolutionDialog() {
        val items = GameActivity.RESOLUTIONS.map { (name, w, h) -> "$name — $w×$h" }.toTypedArray()
        val current = GameActivity.RESOLUTIONS.indexOfFirst { it.third == renderHeight }
        AlertDialog.Builder(this)
            .setTitle(tr("렌더링 해상도", "Разрешение рендера"))
            .setSingleChoiceItems(items, current) { dlg, which ->
                renderHeight = GameActivity.RESOLUTIONS[which].third
                resolutionBtn.text = resolutionLabel()
                savePrefs()
                refreshStatus()
                dlg.dismiss()
            }
            .setNegativeButton(tr("취소", "Отмена"), null)
            .show()
    }

    // ---------------------------------------------------------------- page: graphics

    private fun buildGraphicsPage(): View {
        val col = pageColumn()

        val drv = ui.panel(Cyber.CYAN)
        drv.addView(ui.header("01", tr("Vulkan 드라이버", "Драйвер Vulkan"), "ADRENOTOOLS"))
        driversBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        drv.addView(driversBox)
        drv.addView(ui.primary(tr("+ ZIP 드라이버 설치", "+ Установить из .zip"), Cyber.CYAN) { pickDriverZip() }, ui.full(View(this), 12))
        drv.addView(ui.body(
            tr("adrenotools 형식의 Mesa Turnip·Qualcomm 드라이버 ZIP (meta.json 포함)을 설치합니다. 불러오기 실패 시 시스템 드라이버로 실행하며 원인은 로그에 남습니다.",
                "Пакеты adrenotools (.zip с meta.json): Mesa Turnip, Qualcomm. Если драйвер не загрузится, игра " +
                "запустится на системном — причина будет в логе."),
            Cyber.DIM, 11f,
        ))
        col.addView(drv, ui.panelLp())

        val turbo = ui.panel(Cyber.RED)
        turbo.addView(ui.header("02", "GPU Turbo", "KGSL"))
        val adreno = File("/dev/kgsl-3d0").exists()
        val (turboSeg, sel) = ui.segmented(LiveSettings.TURBO_LABELS, live.gpuTurbo, Cyber.RED) { i ->
            // Not an Adreno phone: there is no KGSL device to ask (the runtime's request would only log a failure).
            live.gpuTurbo = if (adreno) i else LiveSettings.TURBO_OFF
            if (!adreno) turboSelect(LiveSettings.TURBO_OFF)
            savePrefs()
            refreshStatus()
        }
        turboSelect = sel
        liveSync += { turboSelect(live.gpuTurbo) }
        turbo.addView(turboSeg, ui.full(turboSeg, 8))
        turbo.addView(ui.body(
            tr("Adreno KGSL 전용입니다. 최대 클럭은 온도·배터리 범위에서 최대 GPU 클럭을 유지하고 게임 종료 시 요청이 해제됩니다. 화면 유지는 GPU 전원 차단과 주파수 제어를 끄는 이전 GPU Turbo 방식입니다. 발열로 성능 제한이 빨리 걸릴 수 있으므로 끄기와 비교하세요. 게임에서도 변경할 수 있습니다.",
                "Только Adreno (KGSL). МАКС. ЧАСТОТА: пока игра показывает кадры, GPU держит самую высокую частоту, " +
                "какую ещё позволяют нагрев и батарея; частота памяти подстраивается как обычно, запрос снимается " +
                "сам, когда игра останавливается. НЕ СПАТЬ: GPU не выключается, управление его частотой отключено " +
                "(GPU Turbo прежних версий). Оба режима греют сильнее, и горячий телефон раньше сбросит частоты; " +
                "сравнивайте с ВЫКЛ. Переключается и в игре."),
            Cyber.DIM, 11f,
        ))
        if (!adreno) {
            turbo.addView(ui.body(tr("이 기기는 Adreno GPU가 아니므로 사용할 수 없습니다.",
                "Недоступно: GPU этого телефона — не Adreno."), Cyber.DIM, 11f))
        }
        col.addView(turbo, ui.panelLp())

        col.addView(buildFrameGenPanel(), ui.panelLp())

        // The engine's graphics switches moved into the game itself (gear -> "ГРАФИКА ИГРЫ": presets per group,
        // applied while the game runs). The user.ini editor and the Potato preset of earlier builds are gone; a
        // user.ini they left behind is still applied at every start, so it is shown here until it is removed.
        val gfx = ui.panel(Cyber.CYAN)
        gfx.addView(ui.header("04", tr("게임 그래픽", "Графика игры"), tr("게임 내", "В ИГРЕ")))
        val presetSummary = ui.body("", Cyber.GREEN, 11.5f)
        fun syncPresetSummary() {
            presetSummary.text = tr("현재 프리셋 상태: ${live.optPresetSummary()}", "Текущий профиль: ${live.optPresetSummary()}")
        }
        syncPresetSummary()
        liveSync += { syncPresetSummary() }
        gfx.addView(ui.label(tr("원터치 발열·성능 프리셋", "Быстрые профили (FPS / нагрев)"), top = 4))
        gfx.addView(presetSummary)
        fun choosePreset(preset: Int, label: String) {
            live.applyOptPreset(preset)
            live.save(this)
            liveSync.forEach { it() }
            refreshStatus()
            android.widget.Toast.makeText(this, label, android.widget.Toast.LENGTH_SHORT).show()
        }
        gfx.addView(ui.row(
            ui.ghost(tr("균형 저발열\n(추천)", "Баланс\n(реком.)"), Cyber.GREEN) {
                choosePreset(LiveSettings.PRESET_BALANCED_COOL, tr("균형 저발열 프리셋 적용됨 (실내 과노출 방지·30fps·SGSR2·ADPF절전)", "Профиль баланса применён"))
            },
            ui.ghost(tr("최대 성능\n초저발열", "Макс FPS\nхолод"), Cyber.CYAN) {
                choosePreset(LiveSettings.PRESET_MAX_COOL, tr("최대 성능·초저발열 프리셋 적용됨", "Макс. FPS / холод применён"))
            },
            ui.ghost(tr("원본\n(울트라)", "Оригинал\n(Ультра)"), Cyber.YELLOW) {
                choosePreset(LiveSettings.PRESET_ULTRA, tr("원본(울트라) 프리셋 복원됨", "Ультра-профиль восстановлен"))
            },
        ))
        gfx.addView(ui.body(
            tr("균형 저발열·최대 성능 프리셋은 실내 하얀 과노출을 막기 위해 조명(GlobalIllumination)을 끕니다. 그림자·안개·반사·조명 등은 게임 내 설정 → 그래픽에서도 즉시 변경할 수 있습니다.",
                "Профили баланса и макс. FPS отключают GlobalIllumination (освещение = ВЫКЛ), чтобы убрать засвет в помещениях. Тени, туман, отражения, освещение, сглаживание и эффекты также переключаются прямо в игре: шестерёнка → «ГРАФИКА ИГРЫ»."),
            Cyber.MUTED, 11f,
        ))
        // The game's MetalFX upscaler: which implementation runs it (0.1.237); also in the in-game panel.
        gfx.addView(ui.label(tr("MetalFX 업스케일러 (게임)", "Апскейлер MetalFX (игры)"), top = 8))
        val (mfxSeg, setMfx) = ui.segmented(LiveSettings.MTLFX_LABELS, live.mtlfxUpscaler, Cyber.CYAN) { i ->
            live.mtlfxUpscaler = i
            live.save(this)
        }
        liveSync += { setMfx(live.mtlfxUpscaler) }
        gfx.addView(mfxSeg, ui.full(mfxSeg, 8))
        gfx.addView(ui.body(
            tr("게임 그래픽 메뉴에서 MetalFX 업스케일러를 선택했을 때 적용됩니다. 자체 구현은 선명화가 포함된 시간적 업스케일러입니다. SGSR 2는 모바일 GPU용 Qualcomm 구현이며 선명화가 없습니다. 게임에서도 변경할 수 있습니다.",
                "Когда в графическом меню игры выбран апскейлер MetalFX. НАШ — временной апскейлер порта с резкостью. " +
                "SGSR 2 — Snapdragon Game Super Resolution 2 (Qualcomm), сделан для GPU телефонов, без резкости. " +
                "Переключается и в игре."),
            Cyber.DIM, 11f,
        ))
        val oldIni = File(dataDir(), "config_overrides/user.ini")
        if (oldIni.exists()) {
            val note = ui.body(tr("이전 버전의 user.ini를 발견했습니다. 매번 시작할 때 적용되어 그래픽 사전 설정과 충돌할 수 있습니다.",
                "Найден user.ini от старой версии: он применяется при каждом запуске и может " +
                "спорить с пресетами."), Cyber.RED, 11.5f)
            gfx.addView(note)
            var del: View? = null
            del = ui.ghost(tr("이전 user.ini 삭제", "Удалить старый user.ini"), Cyber.RED) {
                oldIni.delete()
                note.text = tr("이전 user.ini를 삭제했습니다.", "Старый user.ini удалён.")
                note.setTextColor(Cyber.MUTED)
                del?.visibility = View.GONE
            }
            gfx.addView(del, ui.full(View(this), 8))
        }
        addGpuFaultNote(gfx)
        col.addView(gfx, ui.panelLp())

        // Low latency and ADPF: launcher settings since 0.1.198 (the markers cyport_no_low_latency / cyport_adpf
        // are gone), also in the in-game panel, applied while the game runs.
        val pace = ui.panel(Cyber.YELLOW)
        pace.addView(ui.header("05", tr("지연 시간 및 전력", "Задержка и энергия"), "LATENCY / ADPF"))
        val (latRow, latSw) = ui.toggle(
            tr("저지연", "Низкая задержка (Low latency)"),
            tr("프레임 생성이 꺼져 있으면 GPU가 준비될 때 다음 프레임을 시작해 입력 지연을 줄입니다. GPU 성능이 한계인 상황에서 약 6FPS가 줄 수 있으며 게임에서도 변경할 수 있습니다.",
                "Без генерации кадров следующий кадр начинается, только когда GPU готов его взять: отклик быстрее, но " +
                "при упоре в GPU ~6 fps меньше. Переключается и в игре."),
            live.lowLatency,
        ) { live.lowLatency = it; live.save(this) }
        liveSync += { if (latSw.isChecked != live.lowLatency) latSw.isChecked = live.lowLatency }
        pace.addView(latRow)
        pace.addView(ui.label(tr("ADPF (Android performance hints)", "ADPF (подсказки нагрузки Android)"), top = 6))
        val (adpfSeg, setAdpf) = ui.segmented(LiveSettings.ADPF_LABELS, live.adpf, Cyber.CYAN) { i ->
            live.adpf = i
            live.save(this)
        }
        liveSync += { setAdpf(live.adpf) }
        pace.addView(adpfSeg, ui.full(adpfSeg, 8))
        pace.addView(ui.body(
            tr("Android가 CPU에 필요한 프레임 시간을 학습해 GPU 처리 속도를 따라갈 수 있는 범위에서 클럭과 발열을 줄입니다. 절전은 Android 15 이상에서 추가 절전을 요청합니다. 기본값은 켜기이며 게임에서도 바꿀 수 있습니다.",
                "Android узнаёт, сколько времени кадра нужно CPU, и может снижать частоты ядер, пока CPU успевает за " +
                "GPU: меньше нагрев. «Эконом» — ещё и просьба беречь энергию (Android 15+). По умолчанию включено. " +
                "Переключается и в игре."),
            Cyber.DIM, 11f,
        ))
        col.addView(pace, ui.panelLp())
        return col
    }

    /**
     * shader_cache/v<N>/gpu_faults.txt: one "<tag> e<epoch> d=<driver> <context>" line per GPU fault the runtime blamed
     * on a shader. With two lines for one driver (runtime kGpuFaultStrikes) the shader runs there as an empty stub
     * and the picture is incomplete: in 0.1.176-0.1.189 the volumetric fog (cs:9e8b) was such a stub on Turnip for
     * hours unnoticed. The list is shown here with a reset. Lines of an older retry epoch still show until the next
     * game start drops them.
     */
    private fun addGpuFaultNote(panel: LinearLayout) {
        val files = shaderCacheDir().listFiles { f -> f.isDirectory && f.name.matches(Regex("v\\d+")) }
            ?.map { File(it, "gpu_faults.txt") }?.filter { it.isFile } ?: emptyList()
        val counts = LinkedHashMap<String, Int>()
        for (f in files) {
            val lines = try { f.readLines() } catch (_: Exception) { emptyList() }
            for (line in lines) {
                val parts = line.trim().split(' ')
                val tag = parts.firstOrNull() ?: continue
                if (tag.length != 15 || tag[2] != ':') continue
                val drv = parts.firstOrNull { it.startsWith("d=") }?.substring(2) ?: tr("드라이버 정보 없음", "драйвер не записан")
                val key = "$tag ($drv)"
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        if (counts.isEmpty()) return
        val stubs = counts.count { it.value >= 2 }
        val list = counts.entries.joinToString("\n") { (k, n) ->
            tr("  $k: 오류 $n 회 · ", "  $k: сбоев $n — ") +
                if (n >= 2) tr("비활성 (대체 처리)", "ОТКЛЮЧЁН (заглушка)") else tr("실행 가능, 오류 의심", "работает, под подозрением")
        }
        val note = ui.body(
            (if (stubs > 0) tr("GPU 오류로 일부 셰이더가 꺼져 화면이 불완전합니다. 예를 들어 cs:9e8b는 볼류메트릭 안개입니다.",
                "Шейдеры, отключённые после сбоев GPU: картинка в игре неполная (например, cs:9e8b — " +
                "объёмный туман). ") else tr("Shaders suspected in GPU faults. ", "Шейдеры, на которые падало подозрение при сбоях GPU. ")) +
                tr("초기화하면 다시 켜집니다. 실제 GPU 오류를 일으키는 셰이더는 오류가 두 번 발생하면 다시 비활성화됩니다.\n$list",
                    "Сброс вернёт их; если шейдер действительно роняет GPU, после двух сбоев он отключится снова.\n$list"),
            if (stubs > 0) Cyber.RED else Cyber.MUTED, 11.5f,
        )
        panel.addView(note)
        var del: View? = null
        del = ui.ghost(tr("GPU 오류 목록 초기화", "Сбросить список сбоев GPU"), Cyber.RED) {
            val ok = files.all { !it.exists() || it.delete() }
            note.text = if (ok) tr("GPU 오류 목록을 초기화했습니다. 다음 실행부터 모든 셰이더를 실행합니다.",
                "Список сбоев GPU сброшен: все шейдеры работают по-настоящему со следующего запуска.")
            else tr("GPU 오류 목록을 삭제할 수 없습니다. 게임 실행 여부를 확인하세요.",
                "Не удалось удалить список сбоев GPU (игра запущена?).")
            note.setTextColor(Cyber.MUTED)
            if (ok) del?.visibility = View.GONE
        }
        panel.addView(del, ui.full(View(this), 8))
    }

    // ---- frame generation (LSFG) ----

    /** The player's own Lossless.dll, copied into the app's data (never part of the APK). */
    private fun lsfgDll(): File = File(dataDir(), "lsfg/Lossless.dll")

    private fun buildFrameGenPanel(): View {
        val fg = ui.panel(Cyber.YELLOW)
        fg.addView(ui.header("03", tr("프레임 생성", "Генерация кадров"), "LSFG"))
        fg.addView(ui.body(
            tr("LSFG (Lossless Scaling 3.1)로 실제 프레임 사이에 프레임을 생성합니다. 사용자가 보유한 Steam Lossless Scaling 설치 폴더의 Lossless.dll이 필요하며 앱에는 포함되지 않습니다.",
                "Вставные кадры между кадрами игры — LSFG (Lossless Scaling 3.1). Шейдеры берутся из вашего файла " +
                "Lossless.dll (папка установленной в Steam программы Lossless Scaling), в приложение он не входит: " +
                "без него генерации кадров нет."),
            Cyber.MUTED, 11.5f,
        ))
        lsfgStatusText = TextView(this).apply {
            textSize = 11f
            typeface = Cyber.MONO
            setPadding(0, dp(8), 0, 0)
        }
        fg.addView(lsfgStatusText)
        fg.addView(ui.row(
            ui.ghost(tr("Lossless.dll 선택", "Выбрать Lossless.dll"), Cyber.CYAN) {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }, REQ_PICK_LSFG)
            },
            ui.ghost(tr("삭제", "Удалить"), Cyber.RED) {
                File(dataDir(), "lsfg").deleteRecursively()
                refreshLsfg()
                refreshStatus()
            },
        ))
        fg.addView(ui.label(tr("프레임 배수", "Множитель кадров")))
        val (mult, setMult) = ui.segmented(LiveSettings.FRAME_GEN_LABELS,
            LiveSettings.FRAME_GEN_VALUES.indexOf(live.frameGen).coerceAtLeast(0)) { i ->
            live.frameGen = LiveSettings.FRAME_GEN_VALUES[i]
            savePrefs()
            refreshStatus()
        }
        fg.addView(mult)
        fg.addView(ui.label(tr("움직임 분석 해상도 (Flow Scale, LSFG 전용)", "Разрешение поля движения (Flow Scale, только LSFG)")))
        val (flow, setFlow) = ui.segmented(LiveSettings.FG_FLOW_VALUES.map { "$it %" },
            LiveSettings.FG_FLOW_VALUES.indexOf(live.fgFlow).coerceAtLeast(0)) { i ->
            live.fgFlow = LiveSettings.FG_FLOW_VALUES[i]
            savePrefs()
        }
        fg.addView(flow)
        fg.addView(ui.label(tr("모드", "Режим")))
        val (perf, setPerf) = ui.segmented(listOf("PERFORMANCE", "QUALITY"), if (live.fgPerformance) 0 else 1) { i ->
            live.fgPerformance = i == 0
            savePrefs()
        }
        fg.addView(perf)
        liveSync += {
            setMult(LiveSettings.FRAME_GEN_VALUES.indexOf(live.frameGen).coerceAtLeast(0))
            setFlow(LiveSettings.FG_FLOW_VALUES.indexOf(live.fgFlow).coerceAtLeast(0))
            setPerf(if (live.fgPerformance) 0 else 1)
        }
        fg.addView(ui.body(tr("화면이 부드러워지지만 입력 지연이 게임 한 프레임만큼 늘고 GPU 연산이 추가됩니다. 새 DLL로 처음 실행하면 백그라운드에서 몇 초간 셰이더를 변환합니다. 성능·품질 모드를 고를 수 있고 게임에서도 설정할 수 있습니다.",
            "Плавнее картинка, но отклик позже на кадр игры и генерация занимает время GPU. Первый запуск " +
            "LSFG с новым DLL транслирует шейдеры (несколько секунд, в фоне). Режим: сеть LSFG производительность / " +
            "качество. Всё это переключается и в игре."),
            Cyber.DIM, 11f))

        // The game's own frame generation (its "MetalFX" setting): which generator makes the frame (0.1.201).
        fg.addView(ui.label(tr("게임 프레임 생성 (MetalFX): 생성기", "Генерация кадров игры (MetalFX): генератор"), top = 10))
        val (gfgSeg, setGfg) = ui.segmented(LiveSettings.GAME_FG_LABELS, LiveSettings.gameFgIndex(live.gameFgEngine),
            Cyber.CYAN) { i ->
            live.gameFgEngine = LiveSettings.GAME_FG_CHOICES[i]
            live.save(this)
        }
        fg.addView(gfgSeg, ui.full(gfgSeg, 8))
        liveSync += { setGfg(LiveSettings.gameFgIndex(live.gameFgEngine)) }
        fg.addView(ui.body(tr("게임에서 그래픽 → 프레임 생성 → MetalFX를 선택했을 때 적용됩니다. UI를 제외한 프레임을 실제 프레임 사이에 생성하며 UI는 게임에서 합성합니다. METALFX는 모션 벡터·깊이를, CAMERA는 카메라 움직임만 사용합니다. LSFG는 Lossless.dll이 필요하며 위 프레임 배수는 꺼 두어도 됩니다. 게임에서도 전환할 수 있습니다.",
            "Работает, когда в игре выбрано Графика → Генерация кадров → MetalFX. Кадр строится без " +
            "интерфейса — между двумя настоящими, показывается перед новым (как в MetalFX); интерфейс игра рисует " +
            "поверх сама. METALFX: как задумано в игре — по векторам движения игры (при апскейлере MetalFX) и " +
            "глубине, без них по камере. КАМЕРА: только по движению камеры (движущиеся объекты стоят). LSFG: на " +
            "кадре без интерфейса (нужен Lossless.dll); множитель выше можно оставить выключенным. Переключается и в " +
            "игре."), Cyber.DIM, 11f))

        // The game's FSR 3 frame generation: always in the game's Frame Generation menu since 0.1.243 (0.1.238-0.1.242
        // behind a launcher test switch). It needs AMD FSR 3 in Resolution Scaling (the game's own upscaler, which
        // gives the generator its sizes; always listed and the first-run default since 0.1.241).
        fg.addView(ui.label(tr("게임 프레임 생성 (FSR 3)", "Генерация кадров игры (FSR 3)"), top = 10))
        fg.addView(ui.body(tr("게임에서 그래픽 → 해상도 스케일링 → AMD FSR 3, 프레임 생성 → FSR 3을 선택하세요. MetalFX 또는 FSR 2 스케일링에서는 생성 프레임 크기가 없어 복제 프레임이 됩니다. 프레임 간격은 게임이 조절합니다. 프레임 생성 시 시스템이 허용하는 최고 주사율을 요청합니다.",
            "В игре: Графика → Масштабирование = AMD FSR 3, затем Генерация кадров = FSR 3. С MetalFX или FSR 2 " +
            "у генератора нет размера кадра, и добавленные кадры будут копиями. Кадры по времени расставляет сама " +
            "игра. Пока работает любая генерация кадров, у экрана запрашивается максимальная частота, если система " +
            "её разрешает."), Cyber.DIM, 11f))
        return fg
    }

    private fun refreshLsfg() {
        if (!::lsfgStatusText.isInitialized) return
        val f = lsfgDll()
        if (f.exists()) {
            lsfgStatusText.text = tr("Lossless.dll: ${f.length() / 1024} KiB, 설치됨", "Lossless.dll: ${f.length() / 1024} KiB, установлен")
            lsfgStatusText.setTextColor(Cyber.GREEN)
        } else {
            lsfgStatusText.text = tr("Lossless.dll 미선택: LSFG 프레임 생성 사용 불가",
                "Lossless.dll не выбран — генерация кадров (LSFG) недоступна")
            lsfgStatusText.setTextColor(Cyber.YELLOW)
        }
    }

    /** Copies the picked file into the app's data after checking that it is a Windows DLL. */
    private fun installLsfgDll(uri: Uri) {
        val name = displayName(uri)
        Thread {
            val result = runCatching {
                val dir = File(dataDir(), "lsfg").apply { mkdirs() }
                val tmp = File(dir, "Lossless.dll.tmp")
                contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    ?: error(tr("파일을 열 수 없습니다", "файл не открывается"))
                val head = ByteArray(2)
                tmp.inputStream().use { it.read(head) }
                if (tmp.length() < 64 * 1024 || head[0] != 'M'.code.toByte() || head[1] != 'Z'.code.toByte()) {
                    tmp.delete()
                    error(tr("올바른 Lossless.dll이 아닙니다 (MZ 헤더 없음 또는 파일 크기 부족)",
                        "это не Lossless.dll (нет заголовка MZ или файл слишком мал)"))
                }
                val target = lsfgDll()
                target.delete()
                // The translated shaders belong to the previous file.
                File(dir, "shaders.cache").delete()
                if (!tmp.renameTo(target)) error(tr("파일 저장 실패", "не удалось сохранить файл"))
                target.length()
            }
            runOnUiThread {
                result.onSuccess { size ->
                    Toast.makeText(this, tr("$name 설치됨 (${size / 1024} KiB)", "$name установлен (${size / 1024} KiB)"), Toast.LENGTH_LONG).show()
                }.onFailure { e ->
                    AlertDialog.Builder(this).setTitle("Lossless.dll").setMessage("$name: ${e.message}")
                        .setPositiveButton("OK", null).show()
                }
                refreshLsfg()
                refreshStatus()
            }
        }.start()
    }

    // ---- drivers ----

    private fun refreshDrivers() {
        val drivers = DriverStore.list(this)
        if (driverId.isNotEmpty() && drivers.none { it.id == driverId }) {
            driverId = DriverStore.SYSTEM_ID
            savePrefs()
        }
        driversBox.removeAllViews()
        driversBox.addView(driverRow(null))
        drivers.forEach { driversBox.addView(driverRow(it)) }
        refreshStatus()
    }

    private fun driverRow(d: DriverStore.Driver?): View {
        val id = d?.id ?: DriverStore.SYSTEM_ID
        val on = id == driverId
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = CutCornerDrawable(
                if (on) 0x1AFCEE0A else 0x00000000,
                if (on) Cyber.YELLOW else Cyber.LINE,
                dp(1).toFloat(), dp(10).toFloat(),
            )
            setPadding(dp(12), dp(10), dp(8), dp(10))
            setOnClickListener { chooseDriver(d) }
        }
        row.addView(TextView(this).apply {
            text = if (on) "◉" else "○"
            setTextColor(if (on) Cyber.YELLOW else Cyber.DIM)
            textSize = 18f
            setPadding(0, 0, dp(10), 0)
        })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = d?.name ?: tr("시스템 드라이버", "Системный драйвер")
            setTextColor(if (on) Cyber.YELLOW else Cyber.TEXT)
            textSize = 14f
            typeface = Cyber.SANS_MED
        })
        val meta = if (d == null) {
            "VENDOR HAL · /vendor/lib64/hw"
        } else {
            listOf(d.vendor, d.driverVersion, "${d.sizeBytes / (1024 * 1024)} MiB", d.libraryName)
                .filter { it.isNotBlank() }.joinToString(" · ")
        }
        texts.addView(TextView(this).apply {
            text = meta.uppercase()
            setTextColor(Cyber.MUTED)
            textSize = 9.5f
            typeface = Cyber.MONO
            setPadding(0, dp(2), 0, 0)
        })
        if (d != null && d.description.isNotBlank() && d.description != d.name) {
            texts.addView(TextView(this).apply {
                text = d.description
                setTextColor(Cyber.DIM)
                textSize = 11f
                maxLines = 2
                setPadding(0, dp(3), 0, 0)
            })
        }
        if (d != null && d.minApi > Build.VERSION.SDK_INT) {
            texts.addView(TextView(this).apply {
                text = tr("Android API ${d.minApi} 이상 필요", "ТРЕБУЕТ ANDROID API ${d.minApi}+")
                setTextColor(Cyber.RED)
                textSize = 9.5f
                typeface = Cyber.MONO_BOLD
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (d != null) {
            row.addView(TextView(this).apply {
                text = "✕"
                setTextColor(Cyber.RED)
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(6), dp(6))
                setOnClickListener { confirmDeleteDriver(d) }
            })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            addView(row)
        }
    }

    private fun chooseDriver(d: DriverStore.Driver?) {
        driverId = d?.id ?: DriverStore.SYSTEM_ID
        savePrefs()
        refreshDrivers()
        if (d != null && d.minApi > Build.VERSION.SDK_INT) {
            Toast.makeText(this, tr("드라이버는 API ${d.minApi} 이상 필요, 기기 API는 ${Build.VERSION.SDK_INT}",
                "Драйвер рассчитан на API ${d.minApi}+, у вас ${Build.VERSION.SDK_INT}"), Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmDeleteDriver(d: DriverStore.Driver) {
        AlertDialog.Builder(this)
            .setTitle(tr("드라이버를 삭제할까요?", "Удалить драйвер?"))
            .setMessage(tr("${d.name}\n${d.dir.absolutePath}\n\n앱 저장소에서 드라이버 파일을 삭제합니다.",
                "${d.name}\n${d.dir.absolutePath}\n\nФайлы драйвера будут удалены из памяти приложения."))
            .setPositiveButton(tr("삭제", "Удалить")) { _, _ ->
                if (!DriverStore.delete(this, d.id)) Toast.makeText(this, tr("삭제 실패", "Не удалось удалить"), Toast.LENGTH_SHORT).show()
                if (driverId == d.id) driverId = DriverStore.SYSTEM_ID
                savePrefs()
                refreshDrivers()
            }
            .setNegativeButton(tr("취소", "Отмена"), null)
            .show()
    }

    private fun pickDriverZip() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        }
        startActivityForResult(intent, REQ_PICK_DRIVER)
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    private fun installDriver(uri: Uri) {
        val name = displayName(uri)
        val progress = AlertDialog.Builder(this)
            .setTitle(tr("드라이버 설치 중", "Установка драйвера"))
            .setMessage(tr("$name 압축 해제 중…", "Распаковка $name…"))
            .setCancelable(false)
            .show()
        Thread {
            val result = runCatching { DriverStore.install(this, uri, name) }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { d ->
                    driverId = d.id
                    savePrefs()
                    refreshDrivers()
                    Toast.makeText(this, tr("설치 및 선택 완료: ${d.name}", "Установлен и выбран: ${d.name}"), Toast.LENGTH_LONG).show()
                }.onFailure { e ->
                    AlertDialog.Builder(this)
                        .setTitle(tr("설치 실패", "Не удалось установить"))
                        .setMessage("$name\n\n${e.message ?: e.javaClass.simpleName}")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }.start()
    }

    // ---------------------------------------------------------------- page: system

    private fun buildSystemPage(): View {
        val col = pageColumn()
        val p = prefs()

        val access = ui.panel(Cyber.RED)
        access.addView(ui.header("01", tr("파일 접근", "Доступ к файлам"), "STORAGE"))
        permStatusText = ui.body("", Cyber.TEXT, 12.5f)
        access.addView(permStatusText)
        permButton = ui.ghost(tr("모든 파일 접근 허용", "Выдать доступ ко всем файлам"), Cyber.YELLOW) {
            startActivityForResult(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
                REQ_MANAGE_STORAGE,
            )
        }
        access.addView(permButton, ui.full(View(this), 10))
        col.addView(access, ui.panelLp())

        val game = ui.panel(Cyber.YELLOW)
        game.addView(ui.header("02", tr("파일", "Файлы"), "PATHS"))
        game.addView(ui.label(tr("게임 폴더 (Cyberpunk2077.app이 있는 폴더)", "Папка игры (содержит Cyberpunk2077.app)"), top = 0))
        pathEdit = ui.input(LogStorage.gameRoot(this))
        game.addView(pathEdit)
        game.addView(ui.row(
            ui.ghost(tr("폴더 선택", "Выбрать папку")) { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_PICK_TREE) },
            ui.ghost(tr("검사", "Проверить"), Cyber.YELLOW) {
                // Every game file, with the list of what is missing.
                savePrefs()
                refreshStatus()
                checkGameFiles(force = true) { showFilesReport(it) }
            },
        ))
        storageOwnedText = ui.body("", Cyber.MUTED, 11f)
        game.addView(storageOwnedText)
        moveToAppStorageBtn = ui.ghost(
            tr("앱 전용 폴더로 이동 (삭제 시 자동 제거)", "Перенести в папку приложения"),
            Cyber.CYAN,
        ) { confirmMoveToAppStorage() }
        moveToAppStorageBtn.visibility = View.GONE
        game.addView(moveToAppStorageBtn, ui.full(moveToAppStorageBtn, 8))
        gameStatusText = TextView(this).apply {
            textSize = 11f
            typeface = Cyber.MONO
            setPadding(0, dp(10), 0, 0)
        }
        game.addView(gameStatusText)
        game.addView(ui.body(tr("게임 폴더 안의 logs 폴더에 로그를 저장합니다.",
            "Логи пишутся в папку игры, подпапка logs."), Cyber.MUTED, 11f))
        col.addView(game, ui.panelLp())

        val saves = ui.panel(Cyber.CYAN)
        saves.addView(ui.header("SAVE", "PC 세이브 가져오기·내보내기", "PC / ANDROID"))
        saves.addView(ui.body("PC 세이브 폴더를 ZIP으로 압축해 가져오세요. 기존 슬롯은 보존합니다. 내보낸 ZIP은 PC의 Saved Games/CD Projekt Red/Cyberpunk 2077 폴더에 풀어 주세요. 같은 게임 버전과 필요한 DLC를 사용하세요.", Cyber.DIM, 11f))
        saves.addView(ui.row(
            ui.ghost("ZIP 가져오기") { SaveTransfer.pick(this, true) },
            ui.ghost("ZIP 내보내기") { SaveTransfer.pick(this, false) },
        ))
        col.addView(saves, ui.panelLp())

        val ingame = ui.panel(Cyber.CYAN)
        ingame.addView(ui.header("03", tr("게임 내", "В игре"), "HUD / PAD"))
        ingame.addView(ui.label(tr("게임 위에 HUD 표시", "HUD поверх игры"), top = 0))
        val (hud, setHud) = ui.segmented(LiveSettings.HUD_LABELS, live.hudMode) { i ->
            live.hudMode = i
            live.save(this)
        }
        ingame.addView(hud)
        ingame.addView(ui.body(tr("FPS는 한 줄 표시, 전체는 온도와 CPU·GPU·RAM 부하도 표시합니다. 로그 추가는 최근 로그를 함께 표시합니다.",
                "FPS (по умолчанию) — одна строка; Полный — ещё температуры (цвет по нагреву) и нагрузка CPU / GPU / " +
                "ОЗУ; + Лог — последние строки лога."),
            Cyber.DIM, 11f))
        ingame.addView(ui.divider())
        val (padRow, padSw) = ui.toggle(tr("터치 조작", "Сенсорное управление"),
            tr("화면 게임패드입니다. USB·Bluetooth 컨트롤러를 자동 감지하면 화면 게임패드를 숨깁니다.",
                "Экранный геймпад. Контроллер по USB / Bluetooth подхватывается сам и скрывает экранный."),
            live.padEnabled) { live.padEnabled = it; live.save(this) }
        ingame.addView(padRow)
        ingame.addView(ui.label(tr("조작 방식", "Схема управления"), top = 4))
        val (schemeSeg, setScheme) = ui.segmented(LiveSettings.SCHEME_LABELS, live.controlScheme) { i ->
            live.controlScheme = i
            live.save(this)
        }
        ingame.addView(schemeSeg)
        ingame.addView(ui.body(tr("게임패드는 가상 Xbox 패드입니다. 터치는 마우스·키보드로 동작합니다 (스틱=WASD, 밀기=시점 이동, 버튼=기본 PC 키, 메뉴에서 누르기=클릭, 두 손가락=스크롤). 게임 내 설정 → 배치 편집에서 위치와 크기를 바꾸세요.",
            "ГЕЙМПАД — виртуальный контроллер Xbox. КАСАНИЯ — касания работают как мышь и клавиатура игры (стик = WASD, " +
            "свободный свайп = обзор, кнопки = клавиши; в меню касание = щелчок, два пальца = прокрутка). Кнопки " +
            "соответствуют стандартным клавишам ПК-версии. Положение и размер кнопок обеих схем меняются в игре: " +
            "шестерёнка → «Изменить раскладку»."), Cyber.DIM, 11f))
        val (sens, sensBar) = ui.slider(tr("시점 감도 (터치)", "Чувствительность обзора (касания)"),
            LiveSettings.LOOK_SENS_MIN, LiveSettings.LOOK_SENS_MAX, live.lookSens, { "$it %" },
            onChange = { live.lookSens = it },
            onDone = { live.save(this) },
            step = 10,
        )
        ingame.addView(sens)
        ingame.addView(ui.row(
            ui.ghost(tr("게임패드 배치 초기화", "Сбросить раскладку геймпада"), Cyber.RED) {
                resetControlLayout(ControlLayout.SCHEME_PAD)
            },
            ui.ghost(tr("터치 배치 초기화", "Сбросить раскладку касаний"), Cyber.RED) {
                resetControlLayout(ControlLayout.SCHEME_TOUCH)
            },
        ))
        ingame.addView(ui.label(tr("터치하지 않으면 자동 숨김", "Автоскрытие без касаний"), top = 4))
        val (hide, setHide) = ui.segmented(LiveSettings.AUTO_HIDE_LABELS,
            LiveSettings.AUTO_HIDE_SECONDS.indexOf(live.padAutoHideSec).coerceAtLeast(0)) { i ->
            live.padAutoHideSec = LiveSettings.AUTO_HIDE_SECONDS[i]
            live.save(this)
        }
        ingame.addView(hide)
        val (opacity, opacityBar) = ui.slider(tr("불투명도", "Непрозрачность"), 20, 100, live.padOpacity, { "$it %" },
            onChange = { live.padOpacity = it },
            onDone = { live.save(this) },
            step = 5,
        )
        ingame.addView(opacity)
        ingame.addView(ui.body(tr("숨겨진 버튼도 작동합니다. 처음 누르면 입력과 함께 다시 표시됩니다. 화면 아래 중앙의 설정 버튼으로 게임 내 설정을 엽니다.",
            "Скрытые кнопки продолжают работать: первое касание и нажимает, и возвращает их на экран. " +
            "Шестерёнка внизу по центру открывает настройки прямо в игре."), Cyber.DIM, 11f))
        liveSync += {
            setHud(live.hudMode)
            if (padSw.isChecked != live.padEnabled) padSw.isChecked = live.padEnabled
            setScheme(live.controlScheme)
            syncBar(sensBar, ui.sliderProgress(live.lookSens, LiveSettings.LOOK_SENS_MIN, LiveSettings.LOOK_SENS_MAX, 10))
            setHide(LiveSettings.AUTO_HIDE_SECONDS.indexOf(live.padAutoHideSec).coerceAtLeast(0))
            syncBar(opacityBar, ui.sliderProgress(live.padOpacity, 20, 100, 5))
        }
        col.addView(ingame, ui.panelLp())

        val ram = ui.panel(Cyber.RED)
        ram.addView(ui.header("04", tr("게임에 할당할 메모리", "Память для игры"), "RAM"))
        val (ramSeg, _) = ui.segmented(GAME_RAM_LABELS, GAME_RAM_OPTIONS_MB.indexOf(gameRamMb).coerceAtLeast(0)) { i ->
            gameRamMb = GAME_RAM_OPTIONS_MB[i]
            savePrefs()
            refreshStatus()
        }
        ram.addView(ramSeg)
        ram.addView(ui.body(
            tr("게임에 알릴 메모리 용량입니다. 10GB 미만이면 저메모리 모드로 캐시·식생·인물·차량을 줄입니다. 텍스처 상한은 8GB=중간, 6GB=낮음, 4GB=낮음보다 한 단계 아래이며 메뉴 선택 표시는 유지됩니다. RT BLAS 캐시는 각각 700·525·350MiB입니다. 렌더 타깃·지오메트리·CPU 메모리에는 적용되지 않습니다. 자동은 실제 RAM을 사용하며 10GB 미만이면 가까운 제한값을 적용합니다. 다음 게임 실행부터 반영됩니다.",
                "Сколько памяти может занимать игра. Меньше 10 ГБ — игра включает свой режим нехватки памяти " +
                "(короче кэш ресурсов, реже растительность, толпа и машины). Сверх этого ограничивается " +
                "детализация текстур: 8 ГБ — не выше «Среднего», 6 ГБ — не выше «Низкого», 4 ГБ — ещё на ступень " +
                "ниже «Низкого» (каждая ступень — примерно в 4 раза меньше памяти на крупные текстуры; меню игры " +
                "по-прежнему показывает ваш выбор), а кэш BLAS трассировки лучей получает 700 / 525 / 350 МиБ. " +
                "Рендер-таргеты, геометрия и память игры на CPU от настройки не зависят. АВТО — память телефона " +
                "(меньше 10 ГБ — ограничения ближайшего значения). Применяется при запуске игры."),
            Cyber.DIM, 11f,
        ))
        col.addView(ram, ui.panelLp())

        val cpu = ui.panel(Cyber.YELLOW)
        cpu.addView(ui.header("05", tr("CPU 코어", "Ядра CPU"), "AFFINITY"))
        val cpuStatus = ui.body("", Cyber.TEXT, 12f)
        fun cpuText() { cpuStatus.text = tr("게임 사용 코어: ${live.cpuSummary()}", "Игре доступны ядра: ${live.cpuSummary()}") }
        cpuText()
        cpu.addView(cpuStatus)
        val (grid, repaintCores) = ui.chips(LiveSettings.coreLabels(), 4, isOn = { live.coreEnabled(it) }) { i ->
            if (live.toggleCore(i)) { live.save(this); cpuText() }
            else Toast.makeText(this, tr("코어를 하나 이상 켜야 합니다", "Должно остаться хотя бы одно ядро"), Toast.LENGTH_SHORT).show()
        }
        cpu.addView(grid, ui.full(View(this), 8))
        cpu.addView(ui.ghost(tr("모든 코어", "Все ядра"), Cyber.CYAN) {
            live.cpuMask = 0L
            live.save(this)
            cpuText()
            repaintCores()
        }, ui.full(View(this), 8))
        cpu.addView(ui.body(tr("기본값은 전체 코어입니다. 끈 코어는 모든 게임 스레드에서 사용하지 않습니다. 표시된 클럭은 최대값이며 게임에서도 변경할 수 있습니다.",
            "По умолчанию — все. Отключённые ядра игра не использует (все её потоки). Частота — " +
            "максимум ядра. Меняется и в игре."), Cyber.DIM, 11f))
        liveSync += { cpuText(); repaintCores() }
        col.addView(cpu, ui.panelLp())

        val upd = ui.panel(Cyber.CYAN)
        upd.addView(ui.header("06", tr("앱 업데이트", "Обновления"), "GITHUB"))
        updateStatusText = ui.body(UpdateChecker.formatStatusText(this, lastUpdateResult), Cyber.TEXT, 11.5f)
        upd.addView(updateStatusText)
        upd.addView(ui.toggle(
            tr("실행 시 자동 업데이트 확인", "Проверять при запуске"),
            tr("새 Odin 3 릴리스가 올라오면 알림을 표시합니다. 설치 여부는 항상 사용자가 직접 선택합니다.",
                "Уведомлять о новых релизах Odin 3. Установка всегда остаётся на ваш выбор."),
            UpdateChecker.isAutoCheckEnabled(this),
        ) { on ->
            UpdateChecker.setAutoCheckEnabled(this, on)
            updateStatusText?.text = UpdateChecker.formatStatusText(this, lastUpdateResult)
        }.first)
        upd.addView(ui.row(
            ui.ghost(tr("지금 업데이트 확인", "Проверить сейчас"), Cyber.CYAN) {
                runUpdateCheck(manual = true)
            },
            ui.ghost(tr("GitHub 릴리스 열기", "Релизы GitHub"), Cyber.YELLOW) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.releasesPageUrl(this))))
            },
        ))
        col.addView(upd, ui.panelLp())

        val about = ui.panel(Cyber.DIM)
        about.addView(ui.header("07", tr("정보", "О программе"), "BUILD"))
        about.addView(ui.stat(tr("버전", "Версия"), appVersion(), Cyber.TEXT))
        about.addView(ui.stat(tr("패키지", "Пакет"), packageName, Cyber.TEXT))
        about.addView(ui.stat(tr("기기", "Устройство"), "${Build.MANUFACTURER} ${Build.MODEL}", Cyber.TEXT))
        about.addView(ui.stat("Android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})", Cyber.TEXT))
        about.addView(ui.stat("SoC", SocNames.display(), Cyber.TEXT))
        about.addView(ui.stat("CPU", LiveSettings.coreClassesText(), Cyber.TEXT))
        if (DEVICE_RAM_MB > 0) {
            about.addView(ui.stat("RAM", String.format(Locale.US, tr("%.1f GB", "%.1f ГБ"), DEVICE_RAM_MB / 1024.0), Cyber.TEXT))
        }
        col.addView(about, ui.panelLp())
        return col
    }

    private fun syncBar(bar: SeekBar, progress: Int) {
        if (bar.progress != progress) bar.progress = progress
    }

    // ---------------------------------------------------------------- page: debug

    private fun buildDebugPage(): View {
        val col = pageColumn()

        val master = ui.panel(Cyber.RED)
        master.addView(ui.header("01", tr("디버그 모드", "Режим отладки"), "DEBUG"))
        master.addView(ui.toggle(
            tr("디버그 설정 적용", "Применять отладочные параметры"),
            tr("끄면 시간 제한, TU_DEBUG·TU_AUTOTUNE·IR3 플래그, 상세 로그, 셰이더 디버깅과 성능 진단 없이 실행합니다. 아래 설정값은 보존됩니다.",
                "Выкл — игра запускается чисто: без лимита времени, без флагов TU_DEBUG / TU_AUTOTUNE / IR3, без " +
                "debug-логов, отладки шейдеров и диагностики производительности. Сами значения ниже сохраняются."),
            debugMode,
        ) { on ->
            debugMode = on
            debugBody.visibility = if (on) View.VISIBLE else View.GONE
            savePrefs()
            refreshStatus()
        }.first)
        col.addView(master, ui.panelLp())

        debugBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (debugMode) View.VISIBLE else View.GONE
        }
        col.addView(debugBody)

        val run = ui.panel(Cyber.YELLOW)
        run.addView(ui.header("02", tr("진단 실행", "Диагностический прогон"), "SIGALRM"))
        val limits = listOf(0, 15, 30)
        val (seg, _) = ui.segmented(listOf(tr("제한 없음", "БЕЗ ЛИМИТА"), tr("15초", "15 СЕК"), tr("30초", "30 СЕК")), limits.indexOf(alarmSec).coerceAtLeast(0)) { i ->
            alarmSec = limits[i]
            savePrefs()
            refreshStatus()
        }
        run.addView(seg)
        run.addView(ui.body(tr("15초 또는 30초 뒤 자동 종료하며 로그에 진단 보고서를 남깁니다.",
            "15 / 30 сек — игра сама завершается по таймеру и пишет отчёт в лог."), Cyber.DIM, 11f))
        debugBody.addView(run, ui.panelLp())

        val diag = ui.panel(Cyber.CYAN)
        diag.addView(ui.header("03", tr("로그 및 진단", "Логи и диагностика"), "DIAG"))
        diag.addView(ui.toggle(tr("성능 진단", "Диагностика производительности"),
            tr("GPU 프레임 프로필, 드라이버 셰이더 통계와 ir3 덤프를 로그에 기록합니다. 분석에 사용하며 실행 부담이 추가됩니다.",
                "GPU-профиль кадра (GPU top), статистика шейдеров драйвера и дампы ir3 в логе. Нужна для анализа " +
                "логов; у неё есть накладные расходы."), perfDiag) {
            perfDiag = it; savePrefs(); refreshStatus()
        }.first)
        diag.addView(ui.toggle(tr("상세 디버그 로그", "Подробные Debug-логи"), tr("CYP_LOGD: 상세 로그 기록", "CYP_LOGD: заметно больше строк в логе"), debugLog) {
            debugLog = it; savePrefs(); refreshStatus()
        }.first)
        diag.addView(ui.toggle(tr("셰이더 디버깅", "Отладка шейдеров"),
            tr("대체 처리 셰이더의 AIR 덤프와 보라색 화면 출력 시험", "Дамп AIR всех заглушек и фиолетовый тест вывода на экран"), shaderDebug) {
            shaderDebug = it; savePrefs(); refreshStatus()
        }.first)
        diag.addView(ui.toggle(tr("GPU 실행 추적", "GPU breadcrumbs"),
            tr("GPU DEVICE_LOST 분석용입니다. 각 패스·디스패치·그리기에 표식을 넣어 오류 지점과 버퍼를 로그에 남깁니다. 성능이 느려지며, 끄면 오류 직후 다음 실행에서만 기록합니다.",
                "Для падений GPU (DEVICE_LOST): метка после каждого прохода, dispatch и draw, и лог называет тот, на " +
                "котором GPU упал, и его буферы. Медленнее. Без неё метки пишет только запуск сразу после падения."),
            gpuBreadcrumbs) {
            gpuBreadcrumbs = it; savePrefs(); refreshStatus()
        }.first)
        debugBody.addView(diag, ui.panelLp())

        val tu = ui.panel(Cyber.YELLOW)
        tu.addView(ui.header("04", "Turnip / ir3", "MESA"))
        tu.addView(ui.body(tr("Mesa Turnip 드라이버의 환경 변수입니다. Qualcomm 전용 드라이버는 무시하며 이전 Turnip은 모르는 플래그를 건너뜁니다.",
            "Переменные окружения драйвера Mesa Turnip. Проприетарные драйверы Qualcomm их игнорируют; " +
            "старые сборки Turnip незнакомые флаги пропускают."), Cyber.MUTED, 11.5f))
        tuDebugValue = TextView(this).apply {
            setTextColor(Cyber.CYAN)
            textSize = 11.5f
            typeface = Cyber.MONO_BOLD
            background = CutCornerDrawable(0xFF0A0B10.toInt(), Cyber.LINE, dp(1).toFloat(), dp(8).toFloat())
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        tu.addView(tuDebugValue, ui.full(View(this), 10))
        tu.addView(ui.row(
            ui.ghost(tr("Bannerlator 사전 설정", "Пресет Bannerlator"), Cyber.YELLOW) {
                tuFlags.clear()
                tuFlags += TuDebugFlags.BANNERLATOR_PRESET
                tuChecks.forEach { (name, cb) -> cb.isChecked = name in tuFlags }
                refreshTuDebug()
                savePrefs()
            },
            ui.ghost(tr("초기화", "Сбросить"), Cyber.RED) {
                tuFlags.clear()
                tuChecks.values.forEach { it.isChecked = false }
                tuDebugExtra.setText("")
                refreshTuDebug()
                savePrefs()
            },
        ))
        tu.addView(ui.body(tr("Bannerlator 사전 설정 = noconform,sysmem.", "Пресет Bannerlator = noconform,sysmem."), Cyber.DIM, 11f))
        tu.addView(ui.label(tr("TU_AUTOTUNE_ALGO: 렌더 패스별 sysmem / GMEM", "TU_AUTOTUNE_ALGO — sysmem / GMEM по рендер-пассам"), Cyber.YELLOW, 11f, top = 14))
        tuAutotuneBtn = ui.ghost(autotuneButtonLabel(), Cyber.YELLOW) { chooseAutotuneDialog() }
        tu.addView(tuAutotuneBtn, ui.full(View(this), 0))
        tu.addView(ui.body(tr("GPU의 각 패스를 두 방식으로 측정하고 더 빠른 쪽을 유지합니다. 아래 sysmem·gmem 플래그가 이 선택보다 우선합니다.",
            "profiled меряет время GPU каждого пасса в обоих режимах и оставляет быстрый. Флаги " +
            "sysmem / gmem ниже перекрывают этот выбор."), Cyber.DIM, 11f))
        tu.addView(ui.label(tr("IR3_SHADER_DEBUG: ir3 셰이더 컴파일러", "IR3_SHADER_DEBUG — компилятор шейдеров ir3"), Cyber.YELLOW, 11f, top = 14))
        ir3DebugBtn = ui.ghost(ir3DebugButtonLabel(), Cyber.YELLOW) { chooseIr3DebugDialog() }
        tu.addView(ir3DebugBtn, ui.full(View(this), 0))
        tu.addView(ui.body(tr("값을 지정하면 별도 파이프라인 캐시를 사용하므로 처음 시작할 때 셰이더를 다시 컴파일합니다.",
            "Со значением используется свой файл кэша пайплайнов: первый запуск компилирует шейдеры " +
            "заново."), Cyber.DIM, 11f))
        for (group in TuDebugFlags.GROUPS) {
            tu.addView(ui.label(group.title, Cyber.YELLOW, 11f, top = 14))
            for (flag in group.flags) {
                val cb = ui.check(flag.name, flag.hint, flag.name in tuFlags) { on ->
                    if (on) tuFlags += flag.name else tuFlags -= flag.name
                    refreshTuDebug()
                    savePrefs()
                }
                tuChecks[flag.name] = cb
                tu.addView(cb)
            }
        }
        tu.addView(ui.label(tr("추가 TU_DEBUG 플래그 (쉼표로 구분)", "Дополнительные флаги TU_DEBUG (через запятую)"), top = 14))
        tuDebugExtra = ui.input(prefs().getString(LogStorage.KEY_TU_DEBUG_EXTRA, "") ?: "")
        tuDebugExtra.hint = tr("예: flag1,flag2", "напр. flag1,flag2")
        tuDebugExtra.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshTuDebug() }
        })
        tu.addView(tuDebugExtra)
        refreshTuDebug()
        debugBody.addView(tu, ui.panelLp())

        // A/B of the runtime audit (docs/runtime-audit.md, phase 2): each switch brings back the old code path of
        // one change, to compare two runs of the same scene. Read when the game starts.
        val ab = ui.panel(Cyber.CYAN)
        ab.addView(ui.header("05", tr("런타임 A/B 비교", "A/B рантайма"), "AUDIT"))
        ab.addView(ui.body(tr("같은 장면에서 런타임 변경 전후를 비교하기 위한 이전 처리 경로입니다. 일반 플레이에서는 끄세요. 다음 게임 실행부터 적용됩니다.",
            "Старые пути кода, чтобы сравнить прогон с изменением рантайма и без него на одной сцене. Для обычной " +
            "игры оставьте выключенными. Применяются при следующем запуске игры."), Cyber.MUTED, 11.5f))
        fun abToggle(bit: Int, title: String, text: String) {
            ab.addView(ui.toggle(title, text, abFlags and bit != 0) { on ->
                abFlags = if (on) abFlags or bit else abFlags and bit.inv()
                savePrefs(); refreshStatus()
            }.first)
        }
        abToggle(CyPortJni.AB_LEGACY_RECORDING_LOCK, tr("이전 기록 잠금", "Старая блокировка записи"),
            tr("명령 버퍼·커밋·텍스처 생성·블릿·업로드·밉맵을 전역 배타 잠금으로 처리하는 0.1.222 이전 방식입니다.",
                "Командные буферы, коммиты, создание текстур, блиты, загрузки и мипмапы снова берут глобальную " +
                "блокировку эксклюзивно, как до 0.1.222."))
        abToggle(CyPortJni.AB_LEGACY_RWLOCK, tr("이전 공유 잠금", "Старый общий режим"),
            tr("기록 잠금의 공유 모드에 pthread rwlock을 사용하는 0.1.225 이전 방식입니다. 모든 기록 스레드가 같은 캐시 라인을 공유합니다.",
                "Общий режим блокировки записи снова на pthread rwlock (одна кэш-линия на все потоки записи), " +
                "как до 0.1.225."))
        abToggle(CyPortJni.AB_LEGACY_RECORD_PATHS, tr("이전 기록 경로", "Старые пути записи"),
            tr("인자 링 단일 잠금, 래스터 상태 전체 재전송, PSO·뷰포트·디스패치별 잠금과 명령 풀 재생성을 사용하는 0.1.224 이전 방식입니다.",
                "Кольцо аргументов под одним мьютексом, все состояния растеризации заново, отдельные захваты на " +
                "PSO / viewport / dispatch, пулы команд создаются заново, как до 0.1.224."))
        abToggle(CyPortJni.AB_LEGACY_DARWIN_SYNC, tr("이전 Darwin 세마포어", "Старые семафоры Darwin"),
            tr("futex 빠른 경로 없이 dispatch·Mach 세마포어와 os_unfair_lock을 처리하는 0.1.222 이전 방식입니다.",
                "Семафоры dispatch и Mach и os_unfair_lock без быстрого пути на futex, как до 0.1.222."))
        abToggle(CyPortJni.AB_LEGACY_OBJC, tr("이전 ObjC 처리 경로", "Старые пути ObjC"),
            tr("자동 해제 풀 매번 할당, 전역 잠금으로 클래스 검색·isKindOfClass 처리, super-send 캐시 미사용의 0.1.225 이전 방식입니다.",
                "Пулы autorelease выделяются каждый раз, поиск классов и isKindOfClass под общим мьютексом, без " +
                "кэша super-вызовов, как до 0.1.225."))
        abToggle(CyPortJni.AB_LEGACY_VK_DISPATCH, tr("이전 Vulkan 디스패치", "Старые вызовы Vulkan"),
            tr("Vulkan 장치 호출을 드라이버 직접 호출 대신 로더의 중계 경로로 전달하는 0.1.225 이전 방식입니다.",
                "Вызовы Vulkan снова идут через переходники загрузчика, а не прямо в драйвер, как до 0.1.225."))
        abToggle(CyPortJni.AB_LEGACY_ADPF_MEASURE, tr("이전 ADPF 측정", "Старый замер ADPF"),
            tr("ADPF에 대기를 뺀 프레임 시간과 GPU 시간의 0.9배를 비교해 전달하는 0.1.225 이전 방식입니다. GPU가 한계이면 항상 지연으로 판단합니다. ADPF를 켰을 때만 적용됩니다.",
                "ADPF получает период кадра минус ожидания против 0,9 × времени GPU (всегда «опаздываем», когда " +
                "упор в GPU), как до 0.1.225. Важно только при включённом ADPF."))
        abToggle(CyPortJni.AB_LEGACY_RUNTIME_THREADS, tr("이전 런타임 스레드 우선순위", "Старый приоритет потоков рантайма"),
            tr("완료·프레임 간격·오디오 스레드가 상속된 우선순위와 타이머 여유를 유지하는 0.1.225 이전 방식입니다.",
                "Потоки завершения, темпа и звука сохраняют унаследованные приоритет и timer slack, как до 0.1.225."))
        abToggle(CyPortJni.AB_LEGACY_SPATIAL_AUDIO, tr("이전 공간 음향", "Старый пространственный звук"),
            tr("36채널 앰비소닉을 렌더링하고 그중 두 채널만 재생하는 0.1.225 이전 방식입니다.",
                "Игра рендерит 36-канальную амбисонику, а рантайм играет два канала из неё, как до 0.1.225."))
        abToggle(CyPortJni.AB_LEGACY_PRIVATE_MAPPED, tr("이전 Private 버퍼 (매핑)", "Старые Private-буферы (отображённые)"),
            tr("Private Metal 버퍼를 호스트에 매핑 가능한 메모리에 할당하고 CPU로 초기화하며 contents에 매핑 주소를 반환하는 0.1.226 이전 방식입니다.",
                "Private-буферы Metal снова получают отображённую в CPU память, обнуляются процессором, а -contents " +
                "возвращает отображение, как до 0.1.226."))
        abToggle(CyPortJni.AB_LEGACY_ALLOCATION, tr("이전 메모리 할당", "Старое выделение памяти"),
            tr("백그라운드 공유 블록 할당 대신 게임 스레드에서 버퍼·텍스처별로 vkAllocateMemory를 호출하는 0.1.226 이전 방식입니다 (작은 텍스처 풀 포함).",
                "Каждый буфер и текстура снова получают свой vkAllocateMemory в потоке игры (плюс малый пул " +
                "текстур), как до 0.1.226, вместо участков общих блоков, которые готовятся в фоне."))
        abToggle(CyPortJni.AB_LEGACY_MODULE_IDS, tr("셰이더 모듈 식별자 없음", "Без идентификаторов шейдеров"),
            tr("VK_EXT_shader_module_identifier 캐시 조회 대신 매 파이프라인 빌드마다 디스크에서 SPIR-V를 읽는 0.1.270 이전 방식입니다.",
                "Каждая сборка pipeline снова читает SPIR-V шейдеров с диска, как до 0.1.270, а не сначала спрашивает " +
                "кэш pipeline'ов по идентификатору модуля (VK_EXT_shader_module_identifier)."))

        // Thread policy matrix (docs/runtime-audit.md D4, D2): experiments, off by default.
        ab.addView(ui.label(tr("실험: 스레드 정책", "Опыты: политика потоков"), top = 14))
        abToggle(CyPortJni.EXP_BIG_CORE_AFFINITY, tr("게임 스레드에 고성능 코어 사용", "Большие ядра для потоков игры"),
            tr("GameThread·렌더 작업자·프레임 스레드에서 가장 느린 등급을 제외한 코어를 사용합니다.",
                "GameThread, рабочие потоки рендера и потоки кадра рантайма привязаны ко всем ядрам, кроме самых " +
                "медленных."))
        abToggle(CyPortJni.EXP_STAGED_YIELD, tr("sched_yield 단계적 대기", "Ступенчатый sched_yield"),
            tr("게임의 sched_yield가 먼저 시스템 호출 없이 대기하고, 다음에는 실행권을 양보하며, 긴 대기에서는 50마이크로초씩 쉽니다.",
                "sched_yield игры сначала ждёт без системного вызова, потом уступает ядро, а в долгих ожиданиях " +
                "спит 50 мкс."))
        abToggle(CyPortJni.EXP_NO_ROBUST_IMAGE, tr("robustImageAccess 끄기", "robustImageAccess выключен"),
            tr("드라이버의 이미지 읽기·쓰기 범위 검사를 끕니다. Qualcomm 드라이버에서 빨라질 수 있지만 GPU DEVICE_LOST가 발생하면 다시 켜세요.",
                "Драйвер перестаёт проверять границы при чтении и записи текстур. Может быть быстрее на драйвере " +
                "Qualcomm; если устройство GPU теряется, включите обратно."))
        abToggle(CyPortJni.EXP_RAM_8GB, tr("8GB 기기로 인식시키기", "Эмуляция телефона 8 ГБ"),
            tr("실행 시 8GB를 초과하는 RAM을 교체 불가능한 GPU 메모리로 확보·유지하고 게임에는 8GB 예산을 제공합니다. RAM이 많은 기기에서 메모리 시험에 사용합니다.",
                "При запуске процесс игры занимает ОЗУ сверх телефона на 8 ГБ памятью GPU (она не уходит в swap) и " +
                "держит её; игра получает бюджеты 8 ГБ. Для проверки памяти на телефоне, где ОЗУ больше."))
        abToggle(CyPortJni.EXP_ARGS_RING_DELAY, tr("Args ring delay (Adreno 830 test)", "Задержка кольца аргументов (тест Adreno 830)"),
            tr("사용한 인자 링 블록의 재사용을 16프레임 더 늦춥니다. GPU DEVICE_LOST가 발생하는 Adreno 830의 두 번째 비교 시험용이며 메모리를 조금 더 사용합니다.",
                "Использованный блок кольца аргументов ждёт ещё 16 кадров, прежде чем снова пойти в дело. Для " +
                "второго тестового запуска на телефонах с Adreno 830, где теряется устройство GPU; чуть больше памяти."))
        abToggle(CyPortJni.EXP_TURNIP_AUTO, tr("Turnip: GMEM 허용", "Turnip: разрешить GMEM"),
            tr("Turnip 전용입니다. 항상 sysmem을 쓰는 대신 렌더 패스별로 GMEM·sysmem을 자동 선택합니다. 일부 드라이버에서 물체가 한 프레임 어둡게 보일 수 있습니다. Adreno 830 오류 시험용입니다.",
                "Только для драйверов Turnip. Turnip сам выбирает GMEM или sysmem для каждого прохода вместо " +
                "постоянного sysmem. На некоторых драйверах возможны тёмные объекты на один кадр. Для теста " +
                "вылетов на Adreno 830."))
        ab.addView(ui.label(tr("게임에 알릴 CPU 개수", "Число ядер для игры"), top = 10))
        // "System" = the cores the game may use (all, or the "CPU cores" choice); then this phone's own count and the
        // two below it (the field holds up to 15).
        val cpuTop = LiveSettings.CPU_COUNT.coerceAtMost(15)
        val cpuValues = listOf(0) + (0..2).map { cpuTop - it }.filter { it >= 1 }
        val cpuNow = (abFlags and CyPortJni.EXP_CPU_COUNT_MASK) ushr CyPortJni.EXP_CPU_COUNT_SHIFT
        val (cpuSeg, _) = ui.segmented(listOf(tr("시스템", "Система")) + cpuValues.drop(1).map { it.toString() },
            cpuValues.indexOf(cpuNow).coerceAtLeast(0), Cyber.CYAN) { i ->
            abFlags = (abFlags and CyPortJni.EXP_CPU_COUNT_MASK.inv()) or
                (cpuValues[i] shl CyPortJni.EXP_CPU_COUNT_SHIFT)
            savePrefs(); refreshStatus()
        }
        ab.addView(cpuSeg, ui.full(cpuSeg, 6))
        debugBody.addView(ab, ui.panelLp())
        return col
    }

    private fun refreshTuDebug() {
        if (!::tuDebugExtra.isInitialized) return
        val v = tuDebugString()
        tuDebugValue.text = if (v.isEmpty()) tr("TU_DEBUG 미설정", "TU_DEBUG не задан") else "TU_DEBUG=$v"
    }

    /** What the debug tab adds to the next launch ("" = nothing: the switch is off or nothing is set). */
    private fun debugSummary(driver: DriverStore.Driver?): String {
        if (!debugMode) return ""
        val parts = ArrayList<String>()
        if (alarmSec != 0) parts += tr("$alarmSec 초 제한", "лимит $alarmSec с")
        val tu = tuDebugString()
        if (tu.isNotEmpty()) parts += "TU_DEBUG=$tu"
        if (driver != null && driver.isMesa && tuAutotune.isNotEmpty()) parts += "autotune=$tuAutotune"
        if (driver != null && driver.isMesa && ir3Debug.isNotEmpty()) parts += "ir3=$ir3Debug"
        if (perfDiag) parts += tr("진단", "диагностика")
        if (debugLog) parts += tr("디버그 로그", "debug-лог")
        if (shaderDebug) parts += tr("셰이더 디버깅", "отладка шейдеров")
        if (gpuBreadcrumbs) parts += "GPU breadcrumbs"
        if (abFlags != 0) parts += "A/B 0x" + Integer.toHexString(abFlags)
        return parts.joinToString(" · ")
    }

    // ---------------------------------------------------------------- page: logs

    private fun buildLogsPage(): View {
        val col = pageColumn()
        val panel = ui.panel(Cyber.CYAN)
        panel.addView(ui.header("01", tr("실행 로그", "Журнал запуска"), "LOG"))
        logMetaText = TextView(this).apply {
            setTextColor(Cyber.MUTED)
            textSize = 10.5f
            typeface = Cyber.MONO
            setPadding(0, 0, 0, dp(6))
        }
        panel.addView(logMetaText)
        panel.addView(ui.row(
            ui.ghost(tr("공유", "Поделиться"), Cyber.YELLOW) { shareCurrentLog() },
            ui.ghost(tr("다운로드 폴더에 저장", "В Загрузки")) { exportCurrentLog() },
        ))
        panel.addView(ui.row(
            ui.ghost(tr("전체 로그", "Все логи")) { chooseLogDialog() },
            ui.ghost(tr("복사", "Копировать")) { copyTailToClipboard() },
            ui.ghost(tr("새로 고침", "Обновить")) { loadLatestOrSelectedLog(forceLatest = true) },
            gap = 6,
        ))
        logPreviewText = TextView(this).apply {
            setTextColor(0xFFC9F7FF.toInt())
            textSize = 10f
            typeface = Cyber.MONO
            background = CutCornerDrawable(0xFF050608.toInt(), Cyber.LINE, dp(1).toFloat(), dp(10).toFloat())
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setTextIsSelectable(true)
        }
        panel.addView(logPreviewText, ui.full(View(this), 10))
        col.addView(panel, ui.panelLp())
        return col
    }

    // ---------------------------------------------------------------- status

    private fun refreshStatus() {
        if (!::pathEdit.isInitialized || !::playStatusBox.isInitialized || !::tuDebugExtra.isInitialized) return
        val hasAllFiles = Environment.isExternalStorageManager()
        permStatusText.text = if (hasAllFiles) tr("All-files access: granted", "Доступ ко всем файлам: выдан") else
            tr("모든 파일 접근이 허용되지 않았습니다. 게임 읽기와 로그 저장에 필요합니다.",
                "Доступ ко всем файлам не выдан — он нужен для чтения игры и записи логов.")
        permStatusText.setTextColor(if (hasAllFiles) Cyber.GREEN else Cyber.RED)
        permButton.visibility = if (hasAllFiles) View.GONE else View.VISIBLE

        val rootPath = pathEdit.text.toString().trim()
        val isAppOwned = LogStorage.isAppOwnedPath(this, rootPath)
        val hasAccess = isAppOwned || hasAllFiles
        val root = File(rootPath)
        val exe = File(root, GameFiles.EXE)
        val exeOk = exe.isFile && exe.canRead()
        // The file check of this folder: started here when there is none yet (onResume and Check redo it).
        val files = filesCheck?.takeIf { filesCheckRoot == rootPath }
        if (hasAccess && exeOk && files == null && !filesCheckRunning) checkGameFiles()
        if (::storageOwnedText.isInitialized && ::moveToAppStorageBtn.isInitialized) {
            if (isAppOwned) {
                storageOwnedText.text = tr(
                    "앱 전용 폴더 사용 중 — 앱 삭제 시 게임 데이터·로그·세이브도 함께 삭제됩니다.",
                    "Используется папка приложения: при удалении приложения данные игры также удалятся.",
                )
                storageOwnedText.setTextColor(Cyber.GREEN)
                moveToAppStorageBtn.visibility = View.GONE
            } else {
                storageOwnedText.text = tr(
                    "공용 폴더 사용 중 — 앱 삭제 시 게임 데이터가 남습니다. 앱 전용 폴더로 옮기면 삭제 시 자동 제거됩니다.",
                    "Общая папка: при удалении приложения файлы игры останутся. Перенесите в папку приложения для автоудаления.",
                )
                storageOwnedText.setTextColor(Cyber.YELLOW)
                moveToAppStorageBtn.visibility = if (exeOk && packageName.endsWith(".odin3")) View.VISIBLE else View.GONE
            }
        }
        val exeStatus = when {
            !root.exists() -> tr("폴더 없음: ${root.absolutePath}", "Папка не найдена: ${root.absolutePath}")
            !exe.exists() -> tr("실행 파일 없음: ${exe.absolutePath}", "Бинарник не найден: ${exe.absolutePath}")
            !exe.canRead() -> tr("읽기 권한 없음: ${exe.absolutePath}", "Нет прав чтения: ${exe.absolutePath}")
            else -> tr("실행 파일 정상: ${exe.length() / (1024 * 1024)} MiB", "Бинарник OK: ${exe.length() / (1024 * 1024)} MiB")
        }
        val filesStatus = when {
            !exeOk -> null
            files == null -> tr("게임 파일: 검사 중…", "Файлы игры: проверка…")
            files.ok -> tr("게임 파일: 정상 (${files.checkedFiles}개)", "Файлы игры: OK (${files.checkedFiles})")
            else -> tr("게임 파일: ${filesSummary(files)} · 검사에서 목록 확인",
                "Файлы игры: ${filesSummary(files)} — «Проверить» покажет список")
        }
        gameStatusText.text = listOfNotNull(exeStatus, filesStatus,
            tr("로그 폴더: ${logsDir().absolutePath}", "Папка логов: ${logsDir().absolutePath}")).joinToString("\n")
        gameStatusText.setTextColor(if (!exeOk || (files != null && !files.ok)) Cyber.YELLOW else Cyber.GREEN)

        // Above the start button: why the game cannot start; the button stays tappable and says the same.
        val blocker = startBlocker(rootPath, files)
        startBlockBox.removeAllViews()
        startBlockBox.visibility = if (blocker != null) View.VISIBLE else View.GONE
        startButton.alpha = if (blocker != null) 0.4f else 1f
        if (blocker != null) {
            startBlockBox.addView(ui.body(tr("실행할 수 없음: ", "ЗАПУСК НЕВОЗМОЖЕН: ") + blocker.title, Cyber.RED, 12.5f).apply {
                typeface = Cyber.MONO_BOLD
                setPadding(0, 0, 0, 0)
            })
            startBlockBox.addView(ui.body(blocker.detail, Cyber.TEXT, 11.5f))
            startBlockBox.addView(ui.body(blocker.hint, Cyber.YELLOW, 11f).apply { typeface = Cyber.MONO })
            startBlockBox.setOnClickListener { blocker.action() }
        }

        // The start panel: what the next launch will use.
        val driver = DriverStore.find(this, driverId)
        playStatusBox.removeAllViews()
        if (blocker == null && exeOk) {
            val filesStat = when {
                files == null -> ui.stat(tr("게임 파일", "Файлы игры"), tr("검사 중…", "проверка…"), Cyber.MUTED)
                !files.ep1Installed -> ui.stat(tr("게임 파일", "Файлы игры"), tr("정상 · 팬텀 리버티 없음", "OK · без Phantom Liberty"), Cyber.YELLOW)
                else -> ui.stat(tr("게임 파일", "Файлы игры"), "OK", Cyber.GREEN)
            }
            if (files != null) filesStat.setOnClickListener { showFilesReport(files) }
            playStatusBox.addView(filesStat)
        }
        playStatusBox.addView(ui.stat(tr("렌더링", "Рендер"), resolutionLabel(), Cyber.TEXT))
        playStatusBox.addView(ui.stat(tr("드라이버", "Драйвер"), driver?.name ?: tr("시스템", "Системный"), if (driver != null) Cyber.CYAN else Cyber.TEXT))
        if (live.frameGen != 0) {
            // LSFG needs the player's Lossless.dll.
            val ok = lsfgDll().exists()
            playStatusBox.addView(ui.stat(tr("프레임 생성", "Генерация кадров"),
                if (ok) "LSFG x${live.frameGen}" else tr("Lossless.dll 없음", "нет Lossless.dll"),
                if (ok) Cyber.CYAN else Cyber.YELLOW))
        }
        if (live.fpsLimit != 0) playStatusBox.addView(ui.stat(tr("FPS 제한", "Лимит FPS"), "${live.fpsLimit}", Cyber.CYAN))
        if (gameRamMb != 0) playStatusBox.addView(ui.stat(tr("게임에 할당할 메모리", "Память для игры"), tr("${gameRamMb / 1024} GB", "${gameRamMb / 1024} ГБ"), Cyber.YELLOW))
        if (live.cpuMask != 0L) playStatusBox.addView(ui.stat(tr("CPU 코어", "Ядра CPU"), live.cpuSummary(), Cyber.YELLOW))
        if (live.gpuTurbo != LiveSettings.TURBO_OFF) {
            playStatusBox.addView(ui.stat("GPU Turbo", LiveSettings.turboLabel(live.gpuTurbo), Cyber.YELLOW))
        }
        val dbg = debugSummary(driver)
        if (dbg.isNotEmpty()) {
            playStatusBox.addView(ui.body(tr("디버그: $dbg", "ОТЛАДКА: $dbg"), Cyber.YELLOW, 10.5f).apply { typeface = Cyber.MONO })
        }
    }

    private fun confirmMoveToAppStorage() {
        val src = File(pathEdit.text.toString().trim())
        val dst = File(LogStorage.appGameRoot(this))
        val srcCanon = try { src.canonicalPath } catch (_: Exception) { src.absolutePath }
        val dstCanon = try { dst.canonicalPath } catch (_: Exception) { dst.absolutePath }
        if (srcCanon == dstCanon || LogStorage.isAppOwnedPath(this, src.path)) {
            Toast.makeText(this, tr("이미 앱 전용 폴더를 사용 중입니다", "Уже используется папка приложения"), Toast.LENGTH_SHORT).show()
            return
        }
        if (!File(src, GameFiles.EXE).isFile) {
            Toast.makeText(this, tr("원본 폴더에 게임 파일이 없습니다", "В исходной папке нет файлов игры"), Toast.LENGTH_SHORT).show()
            return
        }
        if (dst.exists() && dst.list()?.isNotEmpty() == true) {
            AlertDialog.Builder(this)
                .setTitle(tr("이동 불가", "Перенос невозможен"))
                .setMessage(tr("대상 폴더가 이미 비어 있지 않습니다:\n${dst.absolutePath}", "Целевая папка уже не пуста:\n${dst.absolutePath}"))
                .setPositiveButton("OK", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(tr("앱 전용 폴더로 이동", "Перенести в папку приложения"))
            .setMessage(tr(
                "게임 폴더를 아래 앱 전용 경로로 이동합니다:\n${dst.absolutePath}\n\n• 이동 후에는 이 앱을 삭제하면 게임 데이터·로그·세이브도 함께 삭제됩니다.\n• 일반판(com.cyport.android) 등 다른 앱에서는 이 게임 폴더에 접근할 수 없습니다.",
                "Папка игры будет перенесена в:\n${dst.absolutePath}\n\n• После этого удаление приложения удалит и все данные игры.\n• Другие приложения не смогут обращаться к этой папке.",
            ))
            .setPositiveButton(tr("이동 시작", "Перенести")) { _, _ -> moveGameToAppStorage(src, dst) }
            .setNegativeButton(tr("취소", "Отмена"), null)
            .show()
    }

    private fun moveGameToAppStorage(src: File, dst: File) {
        val statusView = ui.body(tr("게임 데이터를 앱 전용 폴더로 이동하는 중…", "Перенос данных игры…"), Cyber.TEXT, 12f).apply {
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(android.widget.ProgressBar(this@MainActivity))
            addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(tr("게임 데이터 이동 중", "Перенос игры"))
            .setView(box)
            .setCancelable(false)
            .show()
        Thread({
            val result = runCatching {
                dst.parentFile?.mkdirs()
                if (!dst.exists() && src.renameTo(dst)) {
                    return@runCatching
                }
                val buf = ByteArray(1024 * 1024)
                var movedFiles = 0
                var lastUiMs = 0L
                fun moveTreeSafely(from: File, to: File) {
                    if (from.isDirectory) {
                        if (!to.exists()) check(to.mkdirs() || to.isDirectory) { "mkdir failed: ${to.absolutePath}" }
                        val children = from.listFiles() ?: error("Cannot list ${from.absolutePath}")
                        for (child in children) {
                            moveTreeSafely(child, File(to, child.name))
                        }
                        from.delete()
                    } else {
                        to.parentFile?.let { p -> if (!p.exists()) check(p.mkdirs() || p.isDirectory) }
                        if (from.renameTo(to)) {
                            movedFiles++
                            return
                        }
                        val tmp = File(to.parentFile, to.name + ".moving_tmp")
                        from.inputStream().use { input ->
                            java.io.FileOutputStream(tmp).use { fos ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    fos.write(buf, 0, n)
                                }
                                fos.flush()
                                fos.fd.sync()
                            }
                        }
                        check(tmp.length() == from.length()) { "Size mismatch moving ${from.name}" }
                        if (to.exists()) check(to.delete())
                        check(tmp.renameTo(to)) { "Rename failed: ${to.absolutePath}" }
                        check(from.delete()) { "Source delete failed: ${from.absolutePath}" }
                        movedFiles++
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs > 300L) {
                            lastUiMs = now
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    statusView.text = tr("이동 중 (${movedFiles}개 파일): ${from.name}", "Перенос ($movedFiles): ${from.name}")
                                }
                            }
                        }
                    }
                }
                moveTreeSafely(src, dst)
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) dlg.dismiss()
                result.onSuccess {
                    pathEdit.setText(dst.absolutePath)
                    savePrefs()
                    checkGameFiles(force = true)
                    refreshStatus()
                    Toast.makeText(this, tr("앱 전용 폴더로 이동 완료", "Перенос завершён"), Toast.LENGTH_LONG).show()
                }.onFailure { e ->
                    AlertDialog.Builder(this)
                        .setTitle(tr("이동 오류", "Ошибка переноса"))
                        .setMessage(e.message ?: e.toString())
                        .setPositiveButton("OK", null)
                        .show()
                    refreshStatus()
                }
            }
        }, "cyport-move-game").start()
    }

    // ---------------------------------------------------------------- game file check

    /** Why a start is impossible: [title] after "CANNOT START:", [detail], [hint] = what a tap does. */
    private class Blocker(val title: String, val detail: String, val hint: String, val action: () -> Unit)

    /** The first reason a normal start cannot work, or null. [files] = the file check of [rootPath], if done. */
    private fun startBlocker(rootPath: String, files: GameFiles.Result?): Blocker? {
        val root = File(rootPath)
        val exe = File(root, GameFiles.EXE)
        val toSystem = tr("누르면 시스템 탭으로 이동", "Нажмите — вкладка «Система»")
        return when {
            !LogStorage.isAppOwnedPath(this, rootPath) && !Environment.isExternalStorageManager() -> Blocker(tr("파일 접근 권한 없음", "нет доступа к файлам"),
                tr("게임 읽기와 로그 저장을 위해 모든 파일 접근 권한이 필요합니다.",
                    "Доступ ко всем файлам нужен, чтобы читать игру и писать логи."),
                toSystem) { selectTab(TAB_SYSTEM) }
            !root.isDirectory -> Blocker(tr("게임 폴더 없음", "папка игры не найдена"),
                tr("$rootPath 폴더가 없습니다. Cyberpunk2077.app이 있는 폴더를 선택하세요.",
                    "$rootPath не существует. Выберите папку, в которой лежит Cyberpunk2077.app."),
                toSystem) { selectTab(TAB_SYSTEM) }
            !exe.isFile -> Blocker(tr("이 폴더에 게임이 없음", "в этой папке нет игры"),
                tr("$rootPath 안에 ${GameFiles.EXE} 파일이 없습니다. Cyberpunk2077.app이 있는 폴더를 선택하세요.",
                    "В $rootPath нет ${GameFiles.EXE}. Выберите папку, в которой лежит Cyberpunk2077.app."),
                toSystem) { selectTab(TAB_SYSTEM) }
            !exe.canRead() -> Blocker(tr("게임을 읽을 수 없습니다", "игру нельзя прочитать"),
                tr("읽기 권한 없음: ${exe.absolutePath}", "Нет прав чтения: ${exe.absolutePath}"),
                toSystem) { selectTab(TAB_SYSTEM) }
            files != null && !files.ok -> Blocker(
                if (GameFiles.anotherVersion(files)) tr("다른 게임 버전", "другая версия игры")
                else tr("게임 파일 누락 또는 손상", "не хватает файлов игры или они повреждены"),
                filesSummary(files) + tr(". 이 상태에서는 시작 직후 게임이 종료됩니다.",
                    ". Игра остановится сразу после запуска."),
                tr("누르면 파일 목록 표시", "Нажмите — список файлов")) { showFilesReport(files) }
            else -> null
        }
    }

    private fun filesSummary(r: GameFiles.Result): String = listOfNotNull(
        r.missingCount.takeIf { it > 0 }?.let { tr("$it 개 누락", "не хватает: $it") },
        r.wrongSizeCount.takeIf { it > 0 }?.let { tr("$it 개 크기 오류", "неверный размер: $it") },
    ).joinToString(", ")

    /**
     * Checks the game folder off the UI thread (about 90 stat calls) and refreshes the status; [then] gets the result
     * on the UI thread. Without [force], a result for the same folder is reused. A newer check drops an older one.
     */
    private fun checkGameFiles(force: Boolean = false, then: ((GameFiles.Result) -> Unit)? = null) {
        if (!::pathEdit.isInitialized) return
        val rootPath = pathEdit.text.toString().trim()
        val cached = filesCheck
        if (!force && cached != null && filesCheckRoot == rootPath) { then?.invoke(cached); return }
        val gen = ++filesCheckGen
        filesCheckRunning = true
        Thread {
            val r = GameFiles.check(applicationContext, File(rootPath))
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != filesCheckGen) return@runOnUiThread
                filesCheckRunning = false
                filesCheck = r
                filesCheckRoot = rootPath
                refreshStatus()
                then?.invoke(r)
            }
        }.start()
    }

    /** The check's details: what is missing, what has a wrong size, what to do; the list can be copied. */
    private fun showFilesReport(r: GameFiles.Result) {
        if (isFinishing) return
        val text = GameFiles.report(r)
        val body = TextView(this).apply {
            this.text = text
            textSize = 11.5f  // the dialog theme's text colour (the other launcher dialogs use it too)
            typeface = Cyber.MONO
            setTextIsSelectable(true)
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        val title = when {
            r.ok -> tr("게임 파일: 정상", "Файлы игры: OK")
            else -> tr("게임을 시작할 수 없습니다: ${filesSummary(r)}", "Игра не запустится: ${filesSummary(r)}")
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton("OK", null)
            .setNeutralButton(tr("복사", "Скопировать")) { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CyPort-Android game files", text))
                Toast.makeText(this, tr("복사했습니다", "Скопировано"), Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ---------------------------------------------------------------- launch

    private fun launchGame(psoWarmupOnly: Boolean = false, freshCheck: Boolean = false) {
        if (DataPack.pending(this)) {
            DataPack.openIfNeeded(this)
            return
        }
        savePrefs()
        val gameRoot = pathEdit.text.toString().trim()
        val exe = File(gameRoot, GameFiles.EXE)
        if (!psoWarmupOnly) {
            // A game with missing or cut-short files stops itself within a second; say what is wrong instead. The
            // files are checked again right before every start (about 90 stat calls): a result from before files were
            // moved in a file manager must not let a start through (the re-check on return runs in the background
            // and the old result stood until it ended).
            val files = if (freshCheck) filesCheck?.takeIf { filesCheckRoot == gameRoot } else null
            if (freshCheck && files == null) return  // the folder field changed meanwhile: the user starts again
            val blocker = startBlocker(gameRoot, files)
            if (blocker != null) {
                if (files == null || files.ok) {
                    Toast.makeText(this, tr("실행할 수 없음: ", "Запуск невозможен: ") + blocker.title, Toast.LENGTH_LONG).show()
                }
                blocker.action()
                return
            }
            if (files == null) {
                // Check now (a fraction of a second), then start or show the list.
                checkGameFiles(force = true) { launchGame(freshCheck = true) }
                return
            }
        }
        if (!LogStorage.isAppOwnedPath(this, gameRoot) && !Environment.isExternalStorageManager()) {
            Toast.makeText(this, tr("시스템 탭에서 모든 파일 접근을 먼저 허용하세요", "Сначала выдайте доступ ко всем файлам (вкладка «Система»)"), Toast.LENGTH_LONG).show()
            selectTab(TAB_SYSTEM)
            return
        }
        if (!exe.exists() || !exe.canRead()) {
            Toast.makeText(this, tr("게임 파일 접근 불가: ${exe.absolutePath}", "Файл игры недоступен: ${exe.absolutePath}"), Toast.LENGTH_LONG).show()
            selectTab(TAB_SYSTEM)
            return
        }
        val driver = DriverStore.find(this, driverId)
        val mesa = driver != null && driver.isMesa
        // The debug tab's switch: off = none of its values reach the game.
        val dbg = debugMode

        val dir = logsDir().apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val logFile = File(dir, "cyport_${stamp}.log")
        val dataDir = dataDir().apply { mkdirs() }

        prefs().edit().putString(LogStorage.KEY_LAST_LOG, logFile.absolutePath).apply()
        selectedLogFile = logFile

        val intent = Intent(this, GameActivity::class.java).apply {
            putExtra(GameActivity.EXTRA_GAME_ROOT, gameRoot)
            putExtra(GameActivity.EXTRA_DATA_DIR, dataDir.absolutePath)
            putExtra(GameActivity.EXTRA_LOG_PATH, logFile.absolutePath)
            putExtra(GameActivity.EXTRA_ALARM_SEC, if (dbg) alarmSec else 0)
            putExtra(GameActivity.EXTRA_DEBUG_LOG, dbg && debugLog)
            putExtra(GameActivity.EXTRA_SHADER_DEBUG, dbg && shaderDebug)
            putExtra(GameActivity.EXTRA_PSO_WARMUP_ONLY, psoWarmupOnly)
            val (_, w, h) = GameActivity.resolutionForHeight(renderHeight)
            putExtra(GameActivity.EXTRA_RENDER_WIDTH, w)
            putExtra(GameActivity.EXTRA_RENDER_HEIGHT, h)
            putExtra(GameActivity.EXTRA_VK_DRIVER_DIR, driver?.dir?.absolutePath ?: "")
            putExtra(GameActivity.EXTRA_VK_DRIVER_LIB, driver?.libraryName ?: "")
            putExtra(GameActivity.EXTRA_TU_DEBUG, if (dbg) tuDebugString() else "")
            putExtra(GameActivity.EXTRA_TU_AUTOTUNE, if (dbg && mesa) tuAutotune else "")
            putExtra(GameActivity.EXTRA_IR3_DEBUG, if (dbg && mesa) ir3Debug else "")
            putExtra(GameActivity.EXTRA_GPU_TURBO, live.gpuTurbo)
            putExtra(GameActivity.EXTRA_PSO_WARMUP, psoWarmup)
            putExtra(GameActivity.EXTRA_PERF_DIAG, dbg && perfDiag)
            putExtra(GameActivity.EXTRA_GPU_BREADCRUMBS, dbg && gpuBreadcrumbs)
            putExtra(GameActivity.EXTRA_AB_FLAGS, if (dbg) abFlags else 0)
            putExtra(GameActivity.EXTRA_LSFG_DLL, lsfgDll().takeIf { it.exists() }?.absolutePath ?: "")
            putExtra(GameActivity.EXTRA_GAME_RAM_MB, gameRamMb)
            putExtra(GameActivity.EXTRA_FILES_CHECK,
                filesCheck?.takeIf { filesCheckRoot == gameRoot }?.let { GameFiles.logLine(it) } ?: "")
        }
        startActivity(intent)
    }

    // ---------------------------------------------------------------- shader cache

    /** Runtime shader cache: v<N>/ (SPIR-V + VkPipelineCache), pso_library/, hot_pipelines.txt. */
    private fun shaderCacheDir(): File = File(dataDir(), "shader_cache")

    private fun dirSize(f: File): Long = f.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun clearCacheDialog() {
        val root = shaderCacheDir()
        Thread {
            // Thousands of SPIR-V files: sizes are summed off the UI thread.
            val pso = File(root, "pso_library")
            val total = if (root.exists()) dirSize(root) else 0L
            val psoSize = if (pso.exists()) dirSize(pso) else 0L
            val mib = { b: Long -> "${b / (1024 * 1024)} MiB" }
            val items = arrayOf(
                tr("컴파일 캐시 (${mib(total - psoSize)}): PSO 목록을 보존하고 사전 준비 시 다시 빌드",
                    "Скомпилированный кэш (${mib(total - psoSize)}) — библиотека PSO остаётся, прогрев пересоберёт его"),
                tr("PSO 목록을 포함한 전체 (${mib(total)}): 게임에서 셰이더를 다시 수집",
                    "Всё, включая библиотеку PSO (${mib(total)}) — шейдеры заново записываются в игре"),
            )
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle(tr("셰이더 캐시를 삭제할까요? (게임을 종료해야 합니다)", "Очистить кэш шейдеров? (игра должна быть закрыта)"))
                    .setItems(items) { _, which -> clearShaderCache(keepPsoLibrary = which == 0) }
                    .setNegativeButton(tr("취소", "Отмена"), null)
                    .show()
            }
        }.start()
    }

    private fun clearShaderCache(keepPsoLibrary: Boolean) {
        val root = shaderCacheDir()
        Thread {
            // The light option keeps the PSO library (recorded states) and hot_pipelines.txt (the next run's
            // ir3 dump list): both are inputs, not compiled output.
            val ok = if (!root.exists()) true
            else if (keepPsoLibrary) {
                root.listFiles()?.filter { it.name != "pso_library" && it.name != "hot_pipelines.txt" }
                    ?.all { it.deleteRecursively() } ?: true
            } else root.deleteRecursively()
            runOnUiThread {
                Toast.makeText(this, if (ok) tr("셰이더 캐시를 삭제했습니다", "Кэш шейдеров очищен") else tr("일부 캐시 파일을 삭제하지 못했습니다", "Часть файлов кэша не удалось удалить"),
                    Toast.LENGTH_SHORT).show()
                refreshStatus()
            }
        }.start()
    }

    // ---------------------------------------------------------------- activity results

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_PICK_TREE -> {
                val resolved = treeUriToFilesystemPath(uri)
                if (resolved != null) {
                    pathEdit.setText(resolved)
                    savePrefs()
                    refreshStatus()
                } else {
                    Toast.makeText(this, tr("경로를 변환할 수 없습니다. 직접 입력해 주세요", "Не удалось преобразовать URI, введите путь вручную"), Toast.LENGTH_LONG).show()
                }
            }
            REQ_EXPORT_LOG -> {
                val src = selectedLogFile
                if (src != null && src.exists()) {
                    contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                    Toast.makeText(this, tr("로그 저장: ${src.name}", "Лог сохранён: ${src.name}"), Toast.LENGTH_SHORT).show()
                }
            }
            REQ_PICK_DRIVER -> installDriver(uri)
            REQ_PICK_LSFG -> installLsfgDll(uri)
            SaveTransfer.IMPORT -> SaveTransfer.transfer(this, uri, true)
            SaveTransfer.EXPORT -> SaveTransfer.transfer(this, uri, false)
        }
    }

    // ---------------------------------------------------------------- logs

    private fun logsDir(): File = LogStorage.getLogsDir(this)

    private fun allLogFiles(): List<File> =
        logsDir().listFiles { f -> f.isFile && f.name.endsWith(".log") }?.toList().orEmpty()
            .sortedByDescending { it.lastModified() }

    private fun loadLatestOrSelectedLog(forceLatest: Boolean) {
        if (!::logMetaText.isInitialized) return
        val logs = allLogFiles()
        if (forceLatest || selectedLogFile == null || !selectedLogFile!!.exists()) {
            val saved = prefs().getString(LogStorage.KEY_LAST_LOG, null)?.let { File(it) }?.takeIf { it.exists() }
            selectedLogFile = logs.firstOrNull() ?: saved
        }
        val f = selectedLogFile
        if (f == null || !f.exists()) {
            logMetaText.text = tr("아직 로그가 없습니다\n${logsDir().absolutePath}", "ЛОГОВ ПОКА НЕТ\n${logsDir().absolutePath}")
            logPreviewText.text = tr("> 실행 또는 오류 종료 후 최근 로그가 여기에 표시됩니다_", "> после запуска или краша здесь появится хвост лога_")
            return
        }
        val lines = runCatching { f.readLines() }.getOrElse { listOf(tr("읽기 오류: ${it.message}", "Ошибка чтения: ${it.message}")) }
        val tailCount = 150
        val tail = if (lines.size > tailCount) lines.takeLast(tailCount) else lines
        logMetaText.text = tr("${f.name} · ${f.length() / 1024} KB · ${lines.size}줄\n${f.parent}",
            "${f.name} · ${f.length() / 1024} KB · ${lines.size} строк\n${f.parent}")
        logPreviewText.text = if (lines.size > tailCount) {
            tr("… 전체 ${lines.size}줄 중 마지막 ${tailCount}줄 …\n\n", "… последние $tailCount из ${lines.size} строк …\n\n") + tail.joinToString("\n")
        } else {
            tail.joinToString("\n")
        }
    }

    private fun shareCurrentLog() {
        val f = selectedLogFile
        if (f == null || !f.exists()) {
            Toast.makeText(this, tr("실행 중인 로그 없음", "Нет активного лога"), Toast.LENGTH_SHORT).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, LogFileProvider.uriForLogFile(this@MainActivity, f))
            putExtra(Intent.EXTRA_SUBJECT, "CyPort-Android log ${f.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, tr("로그 보내기 ${f.name}", "Отправить лог ${f.name}")))
    }

    private fun exportCurrentLog() {
        val f = selectedLogFile
        if (f == null || !f.exists()) {
            Toast.makeText(this, tr("실행 중인 로그 없음", "Нет активного лога"), Toast.LENGTH_SHORT).show()
            return
        }
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, f.name)
        }, REQ_EXPORT_LOG)
    }

    private fun chooseLogDialog() {
        val logs = allLogFiles()
        if (logs.isEmpty()) {
            Toast.makeText(this, tr("로그 없음", "Логи отсутствуют"), Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(tr("로그 파일 선택", "Выберите лог-файл"))
            .setItems(logs.map { "${it.name} (${it.length() / 1024} KB)" }.toTypedArray()) { _, which ->
                selectedLogFile = logs[which]
                loadLatestOrSelectedLog(forceLatest = false)
            }
            .show()
    }

    private fun copyTailToClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("CyPort-Android Log", logPreviewText.text))
        Toast.makeText(this, tr("최근 로그를 복사했습니다", "Хвост лога скопирован"), Toast.LENGTH_SHORT).show()
    }

    private fun treeUriToFilesystemPath(uri: Uri): String? {
        val docId = DocumentsContract.getTreeDocumentId(uri) ?: return null
        return when {
            docId.startsWith("primary:") -> "/storage/emulated/0/" + docId.removePrefix("primary:")
            docId.startsWith("raw:") -> docId.removePrefix("raw:")
            else -> null
        }
    }

    private fun appVersion(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"

    private fun runUpdateCheck(manual: Boolean) {
        if (manual) {
            updateStatusText?.text = tr("GitHub 업데이트 확인 중…", "Проверка обновлений GitHub…")
        }
        UpdateChecker.checkAsync(this) { res ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                lastUpdateResult = res
                updateStatusText?.text = UpdateChecker.formatStatusText(this, res)
                val rel = res.odinRelease
                if (res.hasNewerOdin && rel != null) {
                    val skipped = UpdateChecker.getSkippedTag(this)
                    if (manual || rel.tagName != skipped) {
                        UpdateChecker.showUpdateDialog(this, res)
                    }
                } else if (manual) {
                    val msg = when {
                        res.error != null -> tr("업데이트 확인 실패: ${res.error}", "Ошибка проверки: ${res.error}")
                        rel == null -> tr("아직 등록된 Odin 3 릴리스가 없습니다.", "Релизов Odin 3 пока нет.")
                        else -> tr("최신 버전(${rel.tagName})을 사용 중입니다.", "Установлена актуальная версия (${rel.tagName}).")
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
