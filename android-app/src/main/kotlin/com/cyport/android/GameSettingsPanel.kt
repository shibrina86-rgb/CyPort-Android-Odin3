package com.cyport.android

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * In-game settings panel (opened by the gear of VirtualGamepadView): the values that can change while the game runs.
 * It sits inside GameActivity's own view tree (no Dialog: the window keeps its immersive mode and focus), on the right
 * side of the screen, so the picture stays visible on the left while settings are tried out.
 *
 * Every change goes to the runtime at once (CyPortJni.nativeSet*) and into LiveSettings, which the launcher reads
 * when it comes back to the front.
 */
class GameSettingsPanel(
    private val activity: Activity,
    private val live: LiveSettings,
    /** Switches the widescreen render (the screen's own aspect ratio). False = the screen is not wider than 16:9. */
    private val onWidescreen: (Boolean) -> Boolean,
    /** Frame generation (LSFG) can run in this run: the launcher passed a Lossless.dll and this is not the shader
     *  warm-up run. */
    private val frameGenLaunched: Boolean,
    private val onPadChanged: () -> Unit,
    /** Opens the on-screen layout editor of the scheme in use (the panel closes). */
    private val onEditLayout: () -> Unit,
    private val onHudChanged: () -> Unit,
    private val onExit: () -> Unit,
    private val onClosed: () -> Unit,
) {
    private val ui = CyberFactory(activity)
    private val handler = Handler(Looper.getMainLooper())

    // The game's graphics groups page. Declared before `init`: the page is built there, and a property initialised
    // further down the class body would still be null at that point (0.1.107 crashed at launch on exactly that).
    private lateinit var gfxStatus: TextView
    private val gfxHints = HashMap<String, TextView>()
    private val gfxSelectors = HashMap<String, (Int) -> Unit>()

    private lateinit var mtlfxStatus: TextView
    private val mtlfxState = IntArray(6)
    private lateinit var fgStatus: TextView
    private lateinit var gameFgStatus: TextView
    private lateinit var exitBtn: Button
    private var exitArmedMs = 0L
    private var syncMtlfx: (Int) -> Unit = {}
    private var syncFpsBar: () -> Unit = {}
    private var syncAdpf: (Int) -> Unit = {}
    private var syncPopBar: () -> Unit = {}

    val root: FrameLayout = FrameLayout(activity).apply {
        visibility = View.GONE
        // Scrim: a touch outside the panel closes it (and never reaches the controller underneath).
        isClickable = true
        setOnClickListener { hide() }
    }

    val isShown: Boolean get() = root.visibility == View.VISIBLE

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- sections

    private fun buildTitle(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(TextView(activity).apply {
            text = tr("설정", "НАСТРОЙКИ")
            setTextColor(Cyber.YELLOW)
            textSize = 18f
            typeface = Cyber.SANS_COND
            letterSpacing = 0.08f
        })
        addView(TextView(activity).apply {
            text = tr("// 게임 내", "  // В ИГРЕ")
            setTextColor(Cyber.RED)
            textSize = 11f
            typeface = Cyber.MONO_BOLD
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(activity).apply {
            text = "✕"
            setTextColor(Cyber.TEXT)
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(4), dp(4), dp(4))
            setOnClickListener { hide() }
        })
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(ui.divider())
        parent.addView(ui.label(title, Cyber.CYAN, 11f, top = 4))
    }

    /** The game's own MetalFX upscaler: which implementation runs it (0.1.237). */
    private fun buildMtlfxUpscaler(parent: LinearLayout) {
        section(parent, tr("MetalFX 업스케일러 (게임)", "Апскейлер MetalFX (игры)"))
        mtlfxStatus = ui.body("", Cyber.MUTED, 11f)
        parent.addView(mtlfxStatus)
        val (seg, selMfx) = ui.segmented(LiveSettings.MTLFX_LABELS, live.mtlfxUpscaler, Cyber.CYAN) { i ->
            live.mtlfxUpscaler = i
            CyPortJni.nativeSetMtlfxUpscaler(i)
            live.save(activity)
            refreshStatus()
        }
        syncMtlfx = selMfx
        parent.addView(seg, ui.full(seg, 8))
        parent.addView(ui.body(tr("게임 그래픽 메뉴에서 MetalFX 업스케일러를 선택했을 때 적용됩니다. 자체 구현은 선명화가 포함된 시간적 업스케일러입니다. SGSR 2는 모바일 GPU용 Qualcomm 업스케일러이며 선명화가 없습니다. 즉시 전환되며 몇 프레임 뒤 화면이 안정됩니다. 로그의 MetalFX temporal upscale 항목으로 비교할 수 있습니다.",
            "Работает, когда в графическом меню игры выбран апскейлер MetalFX. НАШ — временной апскейлер " +
            "порта с резкостью. SGSR 2 — Snapdragon Game Super Resolution 2 (Qualcomm), сделан для GPU телефонов, " +
            "без резкости. Переключается сразу; картинка устаканивается за несколько кадров. Сравнить цену — строки " +
            "«MetalFX temporal upscale» в GPU-профиле лога."), Cyber.DIM, 10.5f))
    }

    private fun buildWidescreen(parent: LinearLayout) {
        section(parent, tr("와이드 화면", "Широкий экран"))
        lateinit var sw: Switch
        val (row, s) = ui.toggle(tr("화면 너비 전체 사용", "На всю ширину экрана"),
            tr("기기의 화면 비율로 시야를 넓히고 검은 여백을 없앱니다. 몇 초 뒤에도 바뀌지 않으면 게임이 실시간 변경을 받지 못한 상태이며 다음 실행에 적용됩니다.",
                "Игра получает экран с пропорциями телефона (шире обзор, без чёрных полос). Если за пару секунд картинка " +
                "не изменилась — игра не подхватила смену на лету; настройка сохранена и сработает при следующем запуске."),
            live.widescreen) { on ->
            if (onWidescreen(on)) {
                live.widescreen = on
                live.save(activity)
            } else if (sw.isChecked != live.widescreen) {
                sw.isChecked = live.widescreen
            }
        }
        sw = s
        parent.addView(row)
    }

    private fun buildFpsLimit(parent: LinearLayout) {
        section(parent, tr("FPS 제한", "Лимит FPS"))
        val (fpsBox, fpsSeek) = ui.slider(tr("실제 게임 FPS", "Кадров игры в секунду"), LiveSettings.FPS_SLIDER_OFF, LiveSettings.FPS_LIMIT_MAX,
            LiveSettings.fpsToSlider(live.fpsLimit), { LiveSettings.fpsSliderText(it) },
            onChange = { pos ->
                live.fpsLimit = LiveSettings.fpsFromSlider(pos)
                CyPortJni.nativeSetFpsLimit(live.fpsLimit)
            },
            onDone = { live.save(activity) },
            step = LiveSettings.FPS_STEP,
        )
        syncFpsBar = {
            fpsSeek.progress = ui.sliderProgress(LiveSettings.fpsToSlider(live.fpsLimit),
                LiveSettings.FPS_SLIDER_OFF, LiveSettings.FPS_LIMIT_MAX, LiveSettings.FPS_STEP)
        }
        parent.addView(fpsBox)
        parent.addView(ui.body(tr("프레임 간격을 일정하게 해 발열과 끊김을 줄입니다. 프레임 생성 사용 시 안정적으로 유지되는 FPS보다 제한을 조금 낮추세요. 생성 프레임은 이 값의 2배 또는 3배가 됩니다.",
            "Ровный темп кадров: меньше нагрев и рывки. С генерацией кадров ставьте лимит чуть " +
            "ниже того, что игра держит стабильно, — вставные кадры удвоят или утроят именно его."), Cyber.DIM, 10.5f))
    }

    private fun buildFrameGen(parent: LinearLayout) {
        section(parent, tr("프레임 생성", "Генерация кадров"))
        fgStatus = ui.body("", Cyber.MUTED, 11f)
        parent.addView(fgStatus)
        if (!frameGenLaunched) {
            fgStatus.text = tr("현재 실행에서는 사용할 수 없습니다. LSFG는 게임 시작 전에 런처에서 Lossless.dll을 선택해야 합니다. 셰이더 사전 준비 중에는 게임 화면이 나오지 않습니다.",
                "Недоступна в этом запуске: LSFG нужен Lossless.dll, выбранный в лаунчере до запуска игры (прогрев " +
                "шейдеров игру не показывает).")
            return
        }
        fun apply() {
            CyPortJni.nativeSetFrameGen(live.frameGen, live.fgFlow, live.fgPerformance)
            live.save(activity)
        }
        parent.addView(ui.label(tr("프레임 배수", "Множитель кадров"), top = 4))
        val (mult, _) = ui.segmented(LiveSettings.FRAME_GEN_LABELS,
            LiveSettings.FRAME_GEN_VALUES.indexOf(live.frameGen).coerceAtLeast(0), Cyber.CYAN) { i ->
            live.frameGen = LiveSettings.FRAME_GEN_VALUES[i]
            apply()
        }
        parent.addView(mult, ui.full(mult, 8))
        parent.addView(ui.label(tr("움직임 분석 해상도 (Flow Scale, LSFG)", "Разрешение поля движения (Flow Scale, LSFG)"), top = 10))
        val (flow, _) = ui.segmented(LiveSettings.FG_FLOW_VALUES.map { "$it %" },
            LiveSettings.FG_FLOW_VALUES.indexOf(live.fgFlow).coerceAtLeast(0)) { i ->
            live.fgFlow = LiveSettings.FG_FLOW_VALUES[i]
            apply()
        }
        parent.addView(flow)
        parent.addView(ui.label(tr("모드", "Режим"), top = 10))
        val (perf, _) = ui.segmented(listOf("PERFORMANCE", "QUALITY"), if (live.fgPerformance) 0 else 1) { i ->
            live.fgPerformance = i == 0
            apply()
        }
        parent.addView(perf)
        parent.addView(ui.body(tr("실제 프레임 두 장 사이에 프레임을 생성해 움직임을 부드럽게 합니다. 입력 반응은 게임 한 프레임만큼 늦어지고 GPU 연산이 추가됩니다. 성능 또는 품질 모드를 선택할 수 있습니다.",
            "Вставные кадры строятся между двумя настоящими: картинка плавнее, но отклик " +
            "позже на один кадр игры, а сама генерация занимает время GPU. Режим: цепочка производительности или " +
            "качества LSFG."), Cyber.DIM, 10.5f))
    }

    /** The game's own frame generation (its "Frame Generation: MetalFX" setting): the generator. */
    private fun buildGameFg(parent: LinearLayout) {
        section(parent, tr("게임 프레임 생성 (MetalFX)", "Генерация кадров игры (MetalFX)"))
        gameFgStatus = ui.body("", Cyber.MUTED, 11f)
        parent.addView(gameFgStatus)
        val (seg, _) = ui.segmented(LiveSettings.GAME_FG_LABELS, LiveSettings.gameFgIndex(live.gameFgEngine),
            Cyber.CYAN) { i ->
            live.gameFgEngine = LiveSettings.GAME_FG_CHOICES[i]
            CyPortJni.nativeSetGameFg(live.gameFgEngine)
            live.save(activity)
            refreshStatus()
        }
        parent.addView(seg, ui.full(seg, 8))
        parent.addView(ui.body(tr("게임의 그래픽 → 프레임 생성 → MetalFX에서 켭니다. UI를 제외한 프레임을 실제 프레임 사이에 만들고 새 프레임 전에 표시하며 UI는 게임이 그립니다. METALFX는 모션 벡터와 깊이를 사용하며 벡터가 없으면 카메라를 사용합니다. CAMERA는 카메라 움직임만 반영합니다. LSFG는 별도 Lossless.dll이 필요합니다. 변경은 즉시 적용됩니다.",
            "Включается в меню игры: Графика → Генерация кадров → MetalFX. Кадр без интерфейса " +
            "строится здесь — между двумя настоящими, показывается перед новым (как в MetalFX); интерфейс игра " +
            "рисует сама. METALFX — как задумано в игре: по векторам движения игры (когда включён апскейлер MetalFX) " +
            "и глубине, без них по камере. КАМЕРА — только по движению камеры (движущиеся объекты стоят на месте). " +
            "LSFG — на кадре без интерфейса (нужен Lossless.dll, выбранный в лаунчере). Меняется сразу."), Cyber.DIM, 10.5f))
    }

    private fun buildGpu(parent: LinearLayout) {
        section(parent, "GPU Turbo (Adreno)")
        lateinit var select: (Int) -> Unit
        val (seg, sel) = ui.segmented(LiveSettings.TURBO_LABELS, live.gpuTurbo, Cyber.RED) { i ->
            if (CyPortJni.nativeSetGpuTurbo(i)) {
                live.gpuTurbo = i
                live.save(activity)
            } else {
                Toast.makeText(activity, tr("커널이 GPU Turbo 요청을 거부했습니다 (로그 참고)", "Ядро отклонило запрос GPU Turbo (см. лог)"), Toast.LENGTH_SHORT).show()
                // What is in effect after a refusal (gpu_turbo.cpp): a refused AWAKE leaves the previous mode, a refused
                // MAX CLOCK leaves the GPU without a request.
                if (i == LiveSettings.TURBO_MAX_CLOCK) {
                    live.gpuTurbo = LiveSettings.TURBO_OFF
                    live.save(activity)
                }
                select(live.gpuTurbo)
            }
        }
        select = sel
        parent.addView(seg, ui.full(seg, 8))
        parent.addView(ui.body(tr("최대 클럭은 온도와 배터리가 허용하는 최대 GPU 클럭을 유지하고 메모리 클럭은 자동 조절합니다. 화면 유지는 GPU 전원 차단과 주파수 제어를 끄는 이전 GPU Turbo 방식으로, 일부 상황에서는 느릴 수 있습니다. 두 모드 모두 발열이 늘며 즉시 적용됩니다.",
            "МАКС. ЧАСТОТА: пока идут кадры, GPU держит самую высокую частоту, какую ещё позволяют нагрев и батарея; " +
            "частота памяти подстраивается как обычно. НЕ СПАТЬ: GPU не выключается, управление частотой отключено " +
            "(старый GPU Turbo; в части тестов медленнее). Оба режима греют сильнее. Работает сразу."), Cyber.DIM, 10.5f))
    }

    private fun buildLowLatency(parent: LinearLayout) {
        section(parent, tr("지연 시간", "Задержка"))
        val (row, _) = ui.toggle(tr("저지연", "Низкая задержка (Low latency)"),
            tr("프레임 생성이 꺼져 있으면 GPU가 준비될 때 다음 게임 프레임을 시작해 입력 지연을 줄입니다. GPU 성능이 한계인 경우 약 6FPS가 줄 수 있습니다. 즉시 적용됩니다.",
                "Без генерации кадров следующий кадр игры начинается, только когда GPU готов его взять: отклик быстрее. " +
                "Когда упор в GPU, стоит ~6 fps. Работает сразу."),
            live.lowLatency) { on ->
            live.lowLatency = on
            CyPortJni.nativeSetLowLatency(on)
            live.save(activity)
        }
        parent.addView(row)
        val (unlockRow, _) = ui.toggle(tr("화면 주사율 제한 해제 (수직 동기화 끄기)", "Снять лок частоты экрана (без vsync)"),
            tr("화면 갱신을 기다리지 않고 프레임을 전달합니다. FSR 3 프레임 생성에서는 이 설정을 끄면 실제 게임 FPS가 주사율의 절반으로 제한됩니다 (120Hz에서 60FPS, 60Hz에서 30FPS). 대기 중인 프레임을 새 프레임으로 교체하므로 일부 프레임은 생략되며 화면 찢어짐은 발생하지 않습니다. 즉시 적용됩니다.",
                "Кадры уходят на экран, не дожидаясь его обновления. С генерацией кадров FSR 3 в игре иначе лок — " +
                "половина частоты экрана в кадрах игры (60 при 120 Гц, 30 при 60 Гц). Без разрывов: новый кадр " +
                "заменяет ждущий, часть показанных кадров пропускается. Работает сразу."),
            live.unlockRefresh) { on ->
            live.unlockRefresh = on
            CyPortJni.nativeSetPresentUnlocked(on)
            live.save(activity)
        }
        parent.addView(unlockRow)
    }

    private fun buildAdpf(parent: LinearLayout) {
        section(parent, tr("ADPF (Android performance hints)", "ADPF (подсказки Android)"))
        val (seg, selAdpf) = ui.segmented(LiveSettings.ADPF_LABELS, live.adpf, Cyber.CYAN) { i ->
            live.adpf = i
            CyPortJni.nativeSetAdpf(i)
            live.save(activity)
        }
        syncAdpf = selAdpf
        parent.addView(seg, ui.full(seg, 8))
        parent.addView(ui.body(tr("Android가 프레임 처리에 필요한 CPU 시간을 학습해 클럭과 발열을 줄입니다. 절전은 Android 15 이상에서 추가 절전을 요청합니다. 즉시 적용되며 로그의 ADPF 항목에서 확인할 수 있습니다.",
            "Android узнаёт, сколько времени кадра нужно CPU, и может снижать частоты ядер, пока " +
            "CPU успевает за GPU: меньше нагрев. «Эконом» — ещё и просьба беречь энергию (Android 15+). " +
            "Работает сразу; в логе строки «ADPF»."), Cyber.DIM, 10.5f))
    }

    private fun buildCpu(parent: LinearLayout) {
        section(parent, tr("게임에 사용할 CPU 코어", "Ядра CPU для игры"))
        val status = ui.body("", Cyber.MUTED, 11f)
        fun apply() {
            val refused = CyPortJni.nativeSetCpuAffinity(live.effectiveCpuMask())
            live.save(activity)
            status.text = when {
                refused > 0 -> tr("코어: ${live.cpuSummary()} · 일부 요청 거부 ($refused 스레드, 로그 참고)",
                    "Ядра: ${live.cpuSummary()} — система отклонила часть запросов ($refused потоков, см. лог)")
                else -> tr("게임 사용 코어: ${live.cpuSummary()}", "Игре доступны ядра: ${live.cpuSummary()}")
            }
            status.setTextColor(if (refused > 0) Cyber.YELLOW else Cyber.MUTED)
        }
        status.text = tr("게임 사용 코어: ${live.cpuSummary()}", "Игре доступны ядра: ${live.cpuSummary()}")
        parent.addView(status)
        var repaint: () -> Unit = {}
        val (grid, paint) = ui.chips(LiveSettings.coreLabels(), 4, isOn = { live.coreEnabled(it) }) { i ->
            if (live.toggleCore(i)) apply()
            else Toast.makeText(activity, tr("코어를 하나 이상 켜야 합니다", "Должно остаться хотя бы одно ядро"), Toast.LENGTH_SHORT).show()
        }
        repaint = paint
        parent.addView(grid, ui.full(grid, 8))
        parent.addView(ui.ghost(tr("모든 코어", "Все ядра"), Cyber.CYAN) {
            live.cpuMask = 0L
            apply()
            repaint()
        }, ui.full(grid, 8))
        parent.addView(ui.body(tr("표시된 클럭은 코어의 최대 클럭입니다. 고성능 코어는 빠른 대신 발열이 큽니다. 모든 게임 스레드에 즉시 적용됩니다.",
            "Частота — максимум ядра (большие ядра быстрее и горячее). Действует сразу на все " +
            "потоки игры."), Cyber.DIM, 10.5f))
    }

    private fun buildPad(parent: LinearLayout) {
        section(parent, tr("터치 조작", "Сенсорное управление"))
        parent.addView(ui.label(tr("조작 방식", "Схема"), top = 4))
        val schemeHint = ui.body("", Cyber.MUTED, 11f)
        fun hint() {
            schemeHint.text = if (live.controlScheme == LiveSettings.SCHEME_TOUCH)
                tr("터치를 마우스와 키보드로 사용합니다. 스틱은 WASD, 밀기는 시점 이동, 메뉴에서 누르기는 클릭입니다.",
                    "Касания работают как мышь и клавиатура: стик = WASD, свайп = обзор, в меню касание = щелчок.")
            else tr("A virtual Xbox controller.", "Виртуальный геймпад Xbox.")
        }
        hint()
        val (scheme, _) = ui.segmented(LiveSettings.SCHEME_LABELS, live.controlScheme) { i ->
            live.controlScheme = i
            live.save(activity)
            hint()
            onPadChanged()
        }
        parent.addView(scheme)
        parent.addView(schemeHint)
        parent.addView(ui.slider(tr("시점 감도 (터치)", "Чувствительность обзора (касания)"),
            LiveSettings.LOOK_SENS_MIN, LiveSettings.LOOK_SENS_MAX, live.lookSens, { "$it %" },
            onChange = { v ->
                live.lookSens = v
                onPadChanged()
            },
            onDone = { live.save(activity) },
            step = 10,
        ).first)
        parent.addView(ui.ghost(tr("배치 편집", "Изменить раскладку"), Cyber.YELLOW) { onEditLayout() },
            ui.full(View(activity), top = 8))
        parent.addView(ui.toggle(tr("표시", "Показывать"), tr("끄면 화면에 설정 버튼만 표시됩니다.", "Выкл — на экране остаётся только шестерёнка."), live.padEnabled) { on ->
            live.padEnabled = on
            live.save(activity)
            onPadChanged()
        }.first)
        parent.addView(ui.label(tr("터치하지 않으면 자동 숨김", "Автоскрытие без касаний"), top = 6))
        val (hide, _) = ui.segmented(LiveSettings.AUTO_HIDE_LABELS,
            LiveSettings.AUTO_HIDE_SECONDS.indexOf(live.padAutoHideSec).coerceAtLeast(0)) { i ->
            live.padAutoHideSec = LiveSettings.AUTO_HIDE_SECONDS[i]
            live.save(activity)
            onPadChanged()
        }
        parent.addView(hide)
        parent.addView(ui.slider(tr("불투명도", "Непрозрачность"), 20, 100, live.padOpacity, { "$it %" },
            onChange = { v ->
                live.padOpacity = v
                onPadChanged()
            },
            onDone = { live.save(activity) },
            step = 5,
        ).first)
    }

    private fun buildHud(parent: LinearLayout) {
        section(parent, tr("게임 위에 HUD 표시", "HUD поверх игры"))
        val (seg, _) = ui.segmented(LiveSettings.HUD_LABELS, live.hudMode) { i ->
            live.hudMode = i
            live.save(activity)
            onHudChanged()
        }
        parent.addView(seg, ui.full(seg, 8))
    }

    // ---------------------------------------------------------------- the game's graphics groups

    private fun applyOptPresetLive(preset: Int, label: String) {
        live.applyOptPreset(preset)
        live.save(activity)
        CyPortJni.nativeSetMtlfxUpscaler(live.mtlfxUpscaler)
        CyPortJni.nativeSetFpsLimit(live.fpsLimit)
        CyPortJni.nativeSetAdpf(live.adpf)
        for (g in GameGraphics.groups) GameGraphics.apply(g, live.gfxLevel(g))
        GameGraphics.applyPopulation(live.population)
        syncMtlfx(live.mtlfxUpscaler)
        syncFpsBar()
        syncAdpf(live.adpf)
        syncPopBar()
        refreshGraphics()
        refreshStatus()
        Toast.makeText(activity, label, Toast.LENGTH_SHORT).show()
    }

    private fun buildGraphics(parent: LinearLayout) {
        gfxStatus = ui.body("", Cyber.MUTED, 11f)
        parent.addView(gfxStatus)
        parent.addView(ui.label(tr("원터치 발열·성능 프리셋", "Быстрые профили"), top = 4))
        parent.addView(ui.row(
            ui.ghost(tr("균형 저발열\n(추천)", "Баланс\n(реком.)"), Cyber.GREEN) {
                applyOptPresetLive(LiveSettings.PRESET_BALANCED_COOL, tr("균형 저발열 프리셋 적용됨", "Профиль баланса применён"))
            },
            ui.ghost(tr("최대 성능\n초저발열", "Макс FPS\nхолод"), Cyber.CYAN) {
                applyOptPresetLive(LiveSettings.PRESET_MAX_COOL, tr("최대 성능·초저발열 프리셋 적용됨", "Макс. FPS применён"))
            },
            ui.ghost(tr("원본\n(울트라)", "Оригинал\n(Ультра)"), Cyber.YELLOW) {
                applyOptPresetLive(LiveSettings.PRESET_ULTRA, tr("원본(울트라) 복원됨", "Ультра восстановлен"))
            },
        ))
        parent.addView(ui.body(tr("게임 엔진 자체 설정입니다. 즉시 변경되며 설정을 저장합니다.",
            "Переключатели самого движка игры, меняются на лету и запоминаются."),
            Cyber.DIM, 10.5f))
        for (g in GameGraphics.groups) {
            section(parent, g.title)
            val hint = ui.body("", Cyber.MUTED, 10.5f)
            val (seg, select) = ui.segmented(g.levels.map { it.label }, live.gfxLevel(g), Cyber.CYAN) { i ->
                live.setGfxLevel(g, i)
                live.save(activity)
                applyGroup(g)
            }
            gfxSelectors[g.id] = select
            gfxHints[g.id] = hint
            parent.addView(seg, ui.full(seg, 6))
            parent.addView(hint)
        }
        section(parent, tr("군중과 교통량", "Толпа и транспорт"))
        val (popBox, popSeek) = ui.slider(tr("인구 밀도", "Население"), 0, 100, live.population, { if (it == 0) tr("끄기", "выкл") else "$it %" },
            onChange = { v -> live.population = v },
            onDone = {
                live.save(activity)
                GameGraphics.applyPopulation(live.population)
            },
            step = 5,
        )
        syncPopBar = {
            popSeek.progress = ui.sliderProgress(live.population, 0, 100, 5)
        }
        parent.addView(popBox)
        parent.addView(ui.body(tr("0%는 보행자와 차량 없음, 100%는 게임 기본값입니다. 중간 값은 주차 차량 비율과 생성 한도를 줄이지만 효과의 크기는 검증되지 않았습니다. 기존 인물·차량이 아닌 새로 생성되는 대상에 적용됩니다.",
            "0 % — прохожих и машин нет; 100 % — как задала игра. Между ними уменьшается доля " +
            "припаркованных машин и лимит появления; насколько лимит заметен, не проверено. Действует на тех, кто " +
            "появляется заново, а не на уже стоящих."), Cyber.DIM, 10.5f))
    }

    private fun applyGroup(g: GameGraphics.Group) {
        val level = live.gfxLevel(g)
        val missing = GameGraphics.apply(g, level)
        val lv = g.levels[level]
        gfxHints[g.id]?.apply {
            text = when {
                missing < 0 -> tr("${lv.hint} · 게임을 불러오면 적용", "${lv.hint} — применится, когда игра загрузится")
                missing > 0 -> tr("${lv.hint} · 게임이 $missing 개 변수의 변경을 거부했습니다 (로그 참고)",
                    "${lv.hint} — $missing перем. игра не дала изменить (см. лог)")
                else -> lv.hint
            }
            setTextColor(if (missing > 0) Cyber.RED else Cyber.MUTED)
        }
    }

    private fun refreshGraphics() {
        val ready = CyPortJni.nativeGameVarsReady()
        gfxStatus.text = if (ready) tr("게임 준비 완료: 변경 사항을 즉시 적용합니다", "Игра доступна: изменения применяются сразу")
        else tr("게임 설정이 아직 없습니다. 불러온 뒤 선택 사항을 적용합니다",
            "Игра ещё не создала свои настройки — выбор применится после загрузки")
        gfxStatus.setTextColor(if (ready) Cyber.GREEN else Cyber.MUTED)
        for (g in GameGraphics.groups) {
            gfxSelectors[g.id]?.invoke(live.gfxLevel(g))
            gfxHints[g.id]?.text = g.levels[live.gfxLevel(g)].hint
        }
    }

    private fun buildActions(parent: LinearLayout) {
        parent.addView(ui.divider())
        exitBtn = ui.ghost(tr("런처로 나가기", "Выйти в лаунчер"), Cyber.RED) {
            // Two taps within 3 s: the game is not saved by this.
            val now = SystemClock.elapsedRealtime()
            if (now - exitArmedMs < 3000L) {
                onExit()
            } else {
                exitArmedMs = now
                exitBtn.text = tr("한 번 더 누르면 게임을 종료합니다", "НАЖМИТЕ ЕЩЁ РАЗ — ИГРА ЗАКРОЕТСЯ")
                handler.postDelayed({ exitBtn.text = tr("런처로 나가기", "ВЫЙТИ В ЛАУНЧЕР") }, 3000L)
            }
        }
        parent.addView(ui.row(ui.ghost(tr("계속", "Продолжить"), Cyber.CYAN) { hide() }, exitBtn))
        parent.addView(ui.body(tr("종료하면 셰이더 캐시와 로그를 저장합니다. 게임 진행 상황은 게임 자체에서 저장하므로 먼저 게임 메뉴에서 저장하세요.",
            "Выход сохраняет кэш шейдеров и лог. Прогресс игры сохраняет сама игра — " +
            "сначала сохранитесь в её меню."), Cyber.DIM, 10.5f))
    }

    // ---------------------------------------------------------------- state

    private val statusUpdater = object : Runnable {
        override fun run() {
            if (!isShown) return
            refreshStatus()
            handler.postDelayed(this, 500L)
        }
    }

    private fun refreshStatus() {
        CyPortJni.nativeGetMtlfxState(mtlfxState)
        val (mActive, mImpl, mw, mh, mow, moh) = mtlfxState
        val implName = LiveSettings.MTLFX_LABELS[if (mImpl == LiveSettings.MTLFX_SGSR2) 1 else 0]
        mtlfxStatus.text = when {
            mActive == 0 -> tr("미사용: 현재 게임의 업스케일러가 MetalFX가 아닙니다",
                "Не используется: игра сейчас не масштабирует через MetalFX")
            mImpl != live.mtlfxUpscaler -> tr("현재: $implName (SGSR 2 사용 불가, 로그 참고), $mw×$mh → $mow×$moh",
                "Сейчас: $implName (SGSR 2 здесь невозможен, см. лог), $mw×$mh → $mow×$moh")
            else -> tr("현재: $implName, $mw×$mh → $mow×$moh", "Сейчас: $implName, $mw×$mh → $mow×$moh")
        }
        mtlfxStatus.setTextColor(when {
            mActive == 0 -> Cyber.MUTED
            mImpl != live.mtlfxUpscaler -> Cyber.YELLOW
            else -> Cyber.GREEN
        })
        if (frameGenLaunched) {
            val st = CyPortJni.nativeGetFrameGenStatus()
            fgStatus.text = st
            fgStatus.setTextColor(if (st.startsWith("!")) Cyber.RED else Cyber.MUTED)
        }
        val gst = CyPortJni.nativeGetGameFgStatus()
        gameFgStatus.text = gst.ifEmpty { tr("현재 비활성 (게임에서 끄거나 MetalFX를 선택하지 않음)",
            "Не работала в этом запуске (в игре выключена или не выбрана MetalFX)") }
        // ". <engine>: <why>" = the chosen engine made no frame (game_fg_status_text, metal_runtime_mtlfx.inl).
        val fgWhy = gst.contains("LSFG:")
        gameFgStatus.setTextColor(if (gst.isEmpty()) Cyber.MUTED else if (fgWhy) Cyber.YELLOW else Cyber.GREEN)
    }

    fun show() {
        if (isShown) return
        root.visibility = View.VISIBLE
        root.bringToFront()
        refreshStatus()
        handler.postDelayed(statusUpdater, 500L)
    }

    fun hide() {
        if (!isShown) return
        root.visibility = View.GONE
        handler.removeCallbacks(statusUpdater)
        onClosed()
    }

    // The initializer block is the last thing in the class on purpose: Kotlin runs property initializers and init
    // blocks in the order they are written, so a page built here may use any property declared above. Twice
    // (0.1.107 and 0.1.114) a map declared below this block was still null when a page was built, and the game
    // activity crashed at launch.
    init {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        content.addView(buildTitle())
        // Two pages: the port's own settings and the game's graphics groups.
        val portPage = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val gfxPage = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val (tabs, _) = ui.segmented(listOf(tr("포트", "ПОРТ"), tr("그래픽", "ГРАФИКА")), 0, Cyber.YELLOW) { i ->
            portPage.visibility = if (i == 0) View.VISIBLE else View.GONE
            gfxPage.visibility = if (i == 1) View.VISIBLE else View.GONE
            if (i == 1) refreshGraphics()
        }
        content.addView(tabs, ui.full(tabs, 8))
        buildMtlfxUpscaler(portPage)
        buildWidescreen(portPage)
        buildFpsLimit(portPage)
        buildLowLatency(portPage)
        buildFrameGen(portPage)
        buildGameFg(portPage)
        buildGpu(portPage)
        buildAdpf(portPage)
        buildCpu(portPage)
        buildPad(portPage)
        buildHud(portPage)
        buildGraphics(gfxPage)
        content.addView(portPage)
        content.addView(gfxPage)
        buildActions(content)

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setBackgroundColor(0xF00B0E14.toInt())
            // Swallow touches on the panel's own empty areas (they must not close it through the scrim).
            isClickable = true
            addView(content)
        }
        val screenW = activity.resources.displayMetrics.widthPixels
        val width = minOf(dp(400), (screenW * 0.48f).toInt()).coerceAtLeast(dp(260))
        root.addView(View(activity).apply { setBackgroundColor(Cyber.YELLOW) },
            FrameLayout.LayoutParams(dp(2), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END).apply {
                rightMargin = width
            })
        root.addView(scroll, FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END))
    }
}

private operator fun IntArray.component6(): Int = this[5]
