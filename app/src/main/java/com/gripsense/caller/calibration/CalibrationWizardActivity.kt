package com.gripsense.caller.calibration

import android.annotation.SuppressLint
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.gripsense.caller.R
import com.gripsense.caller.data.PrefsRepository
import com.gripsense.caller.engine.PosturePrototypeModel
import com.gripsense.caller.statemachine.CallRuntime
import com.gripsense.caller.statemachine.HandSide
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 个人握姿校准向导（支持标准快速 2 轮 & 高级多场景 8 轮）：
 * - 标准模式（默认）：1 组日常自然竖握（左手 + 右手）+ 当场不摸屏验证（约 10 秒）。
 * - 高级模式（EXTRA_ADVANCED_MODE = true）：4 组高频真实场景（日常竖握 / 低头浏览 / 举高直视 / 仰躺侧靠）
 *   × 左右手共 8 轮，写入多达 12 组显式 kNN 模板，大幅提升全姿态识别准确率；支持跳过任意可选场景。
 */
class CalibrationWizardActivity : AppCompatActivity() {

    private enum class Stage { INTRO, LEFT, RIGHT, VERIFY }

    private data class CalibScene(
        val name: String,
        val shortTag: String,
        val leftTip: String,
        val rightTip: String,
        val allowLying: Boolean = false
    )

    private lateinit var prefs: PrefsRepository
    private var sensorManager: SensorManager? = null
    private var registeredSensors = false
    private val handler = Handler(Looper.getMainLooper())

    private var advancedMode: Boolean = false
    private lateinit var scenes: List<CalibScene>
    private var sceneIndex: Int = 0
    private var stage: Stage = Stage.INTRO
    private var exited = false

    private var activeCapture: GripPoseCapture = GripPoseCapture(targetStableSec = 1.8f)
    private lateinit var leftResults: MutableList<GripPoseCapture.CaptureResult?>
    private lateinit var rightResults: MutableList<GripPoseCapture.CaptureResult?>

    private var autoAdvanceRunnable: Runnable? = null

    // 传感器状态
    private var gX = 0f
    private var gY = 0f
    private var gZ = 9.8f
    private var prevGx = 0f
    private var prevGy = 0f
    private var prevGz = 9.8f
    private var gravityInit = false
    private var hasGyro = true
    private var gyroMagNow = 0f
    private var linMagNow = 0f
    private var lastAccMs = 0L
    private var lastGyroMs = 0L

    // 当场验证用独立模型（满意点保存前绝不污染正式模板）
    private val verifyModel = PosturePrototypeModel()
    private var verifyCommittedSide: HandSide? = null
    private var verifyCandidateSide: HandSide? = null
    private var verifyCandidateMs: Long = 0L
    private var verifyGoodMsL: Long = 0L
    private var verifyGoodMsR: Long = 0L
    private var verifyLastFrameMs: Long = 0L
    private var verifyEvidenceLostSinceMs: Long = 0L
    private var verifyPassL = false
    private var verifyPassR = false
    private var verifyConfEma = 0f

    private val uiTick = object : Runnable {
        override fun run() {
            if (exited) return
            renderUi()
            handler.postDelayed(this, 80L)
        }
    }

    private fun currentScene(): CalibScene = scenes[sceneIndex.coerceIn(0, scenes.lastIndex)]

    private fun allLeftResults(): List<GripPoseCapture.CaptureResult> = leftResults.filterNotNull()
    private fun allRightResults(): List<GripPoseCapture.CaptureResult> = rightResults.filterNotNull()

    private fun createCaptureForCurrentScene(): GripPoseCapture {
        val sc = currentScene()
        val sec = if (advancedMode) 1.5f else 1.8f
        return GripPoseCapture(targetStableSec = sec, allowLying = sc.allowLying)
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val now = SystemClock.elapsedRealtime()
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return
                    // 与运行时 ImuFeatureModel 同一滤波定义（tau=0.095s，按真实 dt）
                    val dtSec = if (lastAccMs > 0L) ((now - lastAccMs).coerceIn(2L, 120L)) / 1000f else 0.02f
                    lastAccMs = now
                    val gDeltaRate: Float
                    if (!gravityInit) {
                        gX = ax; gY = ay; gZ = az
                        prevGx = ax; prevGy = ay; prevGz = az
                        gravityInit = true
                        linMagNow = 0f
                        gDeltaRate = 0f
                    } else {
                        val lx = ax - gX
                        val ly = ay - gY
                        val lz = az - gZ
                        linMagNow = sqrt(lx * lx + ly * ly + lz * lz)
                        val keep = kotlin.math.exp((-dtSec / 0.095f).toDouble()).toFloat()
                        gX = keep * gX + (1f - keep) * ax
                        gY = keep * gY + (1f - keep) * ay
                        gZ = keep * gZ + (1f - keep) * az
                        val dgx = gX - prevGx
                        val dgy = gY - prevGy
                        val dgz = gZ - prevGz
                        gDeltaRate = sqrt(dgx * dgx + dgy * dgy + dgz * dgz) / dtSec.coerceAtLeast(0.002f)
                        prevGx = gX; prevGy = gY; prevGz = gZ
                    }
                    val gyroEffective = if (hasGyro) {
                        if (lastGyroMs > 0L && now - lastGyroMs <= 150L) gyroMagNow else 9f
                    } else {
                        maxOf(linMagNow * 0.45f, gDeltaRate * 0.15f)
                    }

                    if (stage == Stage.LEFT && activeCapture.state != GripPoseCapture.State.DONE) {
                        activeCapture.onFrame(now, gX, gY, gZ, gyroEffective, linMagNow)
                        if (activeCapture.state == GripPoseCapture.State.DONE) {
                            val res = activeCapture.buildResult()
                            if (res != null) {
                                leftResults[sceneIndex] = res
                                if (!advancedMode) {
                                    // 普通校准：录完左手不自动跳转，等待用户换好右手后手动点击「下一步」
                                    handler.post { if (!exited) renderUi() }
                                } else {
                                    scheduleAutoNext(Stage.RIGHT, sceneIndex, 950L)
                                }
                            } else {
                                Toast.makeText(
                                    this@CalibrationWizardActivity,
                                    "左手样本太散（可能中途换手或握姿漂移），请用左手自然握稳重录",
                                    Toast.LENGTH_LONG
                                ).show()
                                activeCapture.reset()
                            }
                        }
                    } else if (stage == Stage.RIGHT && activeCapture.state != GripPoseCapture.State.DONE) {
                        activeCapture.onFrame(now, gX, gY, gZ, gyroEffective, linMagNow)
                        if (activeCapture.state == GripPoseCapture.State.DONE) {
                            val res = activeCapture.buildResult()
                            if (res != null) {
                                rightResults[sceneIndex] = res
                                if (sceneIndex < scenes.lastIndex) {
                                    scheduleAutoNext(Stage.LEFT, sceneIndex + 1, 950L)
                                } else {
                                    scheduleAutoNext(Stage.VERIFY, sceneIndex, 950L)
                                }
                            } else {
                                Toast.makeText(
                                    this@CalibrationWizardActivity,
                                    "右手样本太散（可能中途换手或握姿漂移），请用右手自然握稳重录",
                                    Toast.LENGTH_LONG
                                ).show()
                                activeCapture.reset()
                            }
                        }
                    } else if (stage == Stage.VERIFY) {
                        runVerifyFrame(now, gyroEffective)
                    }
                }
                Sensor.TYPE_GYROSCOPE -> {
                    val gx = event.values[0]
                    val gy = event.values[1]
                    val gz = event.values[2]
                    if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite()) return
                    gyroMagNow = sqrt(gx * gx + gy * gy + gz * gz)
                    lastGyroMs = now
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.gripsense.caller.ui.UiStyle.applyTheme(this)
        super.onCreate(savedInstanceState)
        setupEdgeToEdge()
        setContentView(R.layout.activity_calibration)
        val rootView = findViewById<View>(R.id.calibrationRoot)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(rootView)

        prefs = PrefsRepository(this)
        sensorManager = getSystemService(SensorManager::class.java)
        advancedMode = intent.getBooleanExtra(EXTRA_ADVANCED_MODE, false)
        scenes = buildScenes(advancedMode)
        leftResults = MutableList(scenes.size) { null }
        rightResults = MutableList(scenes.size) { null }
        sceneIndex = 0

        findViewById<View>(R.id.btnSkipStep).setOnClickListener { onPrimaryLeftButton() }
        findViewById<View>(R.id.btnSecondary).setOnClickListener { onSecondaryButton() }
        findViewById<View>(R.id.btnFinish).setOnClickListener { onFinishButton() }
        findViewById<View>(R.id.btnCancel).setOnClickListener { finish() }

        // 校准页已锁竖屏；若发生异常重建，统一回到 INTRO 防止丢失前序样本导致半残状态
        enterStage(Stage.INTRO, targetSceneIndex = 0, clearResult = false)
    }

    private fun buildScenes(advanced: Boolean): List<CalibScene> {
        if (!advanced) {
            return listOf(
                CalibScene(
                    name = "日常自然竖握",
                    shortTag = "日常竖握",
                    leftTip = "请用【左手】像平时单手刷手机那样自然拿着（屏幕斜对着自己，手指放哪都行，不用刻意摆角度）。\n握稳不动后系统会自动采集，进度条满后点击「下一步」再开始录右手。",
                    rightTip = "左手模板已经记好了！现在请换到【右手】，像平时右手单手拿着手机那样自然握稳（不需要夸张地歪手机）。\n进度满后自动进入验证。",
                    allowLying = false
                )
            )
        }
        return listOf(
            CalibScene(
                name = "场景 1/4 · 日常竖握（刷手机）",
                shortTag = "日常竖握",
                leftTip = "【场景 1/4 · 日常竖握】请用【左手】像平时坐着刷微信/信息那样自然握稳手机（约 45°–65° 后仰）。",
                rightTip = "【场景 1/4 · 日常竖握】请换【右手】保持同样的日常刷手机握姿稳住。",
                allowLying = false
            ),
            CalibScene(
                name = "场景 2/4 · 低头浏览（低角度）",
                shortTag = "低头浏览",
                leftTip = "【场景 2/4 · 低头浏览】请用【左手】拿手机，略微放低放平（约 20°–40°，类似放在腿上或桌面低头看屏）。",
                rightTip = "【场景 2/4 · 低头浏览】请换【右手】保持同样的低角度浏览握姿稳住。",
                allowLying = false
            ),
            CalibScene(
                name = "场景 3/4 · 举高直视（站立/行走）",
                shortTag = "举高直视",
                leftTip = "【场景 3/4 · 举高直视】请用【左手】将手机略微立直举高（约 70°–85°，类似站着或走路单手看屏）。",
                rightTip = "【场景 3/4 · 举高直视】请换【右手】保持同样的直立举高握姿稳住。",
                allowLying = false
            ),
            CalibScene(
                name = "场景 4/4 · 仰躺/侧靠（睡前躺看）",
                shortTag = "躺姿握持",
                leftTip = "【场景 4/4 · 躺姿握持】请用【左手】模拟仰靠或躺看时的握姿（手机可举在脸前略向下倾；若当前不方便躺姿，可点下方「跳过此场景」）。",
                rightTip = "【场景 4/4 · 躺姿握持】请换【右手】模拟同样的仰靠/躺看握姿稳住。",
                allowLying = true
            )
        )
    }

    private fun setupEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val night = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    override fun onResume() {
        super.onResume()
        registerSensors()
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
    }

    override fun onPause() {
        super.onPause()
        cancelAutoAdvance()
        handler.removeCallbacks(uiTick)
        unregisterSensors()
    }

    private fun registerSensors() {
        if (registeredSensors) return
        val sm = sensorManager ?: return
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        hasGyro = gyro != null
        val accOk = acc != null && sm.registerListener(sensorListener, acc, SensorManager.SENSOR_DELAY_GAME)
        if (gyro != null) sm.registerListener(sensorListener, gyro, SensorManager.SENSOR_DELAY_GAME)
        registeredSensors = accOk
    }

    private fun unregisterSensors() {
        if (!registeredSensors) return
        try {
            sensorManager?.unregisterListener(sensorListener)
        } catch (_: Throwable) {
        }
        registeredSensors = false
    }

    private fun scheduleAutoNext(next: Stage, nextSceneIndex: Int, delayMs: Long) {
        cancelAutoAdvance()
        val r = Runnable {
            if (!exited) enterStage(next, targetSceneIndex = nextSceneIndex, clearResult = false)
        }
        autoAdvanceRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun cancelAutoAdvance() {
        autoAdvanceRunnable?.let { handler.removeCallbacks(it) }
        autoAdvanceRunnable = null
    }

    private fun enterStage(s: Stage, targetSceneIndex: Int = sceneIndex, clearResult: Boolean = false) {
        cancelAutoAdvance()
        sceneIndex = targetSceneIndex.coerceIn(0, scenes.lastIndex)
        stage = s
        if (s == Stage.LEFT) {
            activeCapture = createCaptureForCurrentScene()
            if (clearResult) leftResults[sceneIndex] = null
        }
        if (s == Stage.RIGHT) {
            activeCapture = createCaptureForCurrentScene()
            if (clearResult) rightResults[sceneIndex] = null
        }
        if (s == Stage.VERIFY) prepareVerifyModel()
        renderUi()
    }

    private fun prepareVerifyModel() {
        verifyModel.clear()
        val allL = allLeftResults().flatMap { it.templatePoints }
        val allR = allRightResults().flatMap { it.templatePoints }
        if (allL.isNotEmpty()) verifyModel.replaceSamplesForHand(HandSide.LEFT, allL)
        if (allR.isNotEmpty()) verifyModel.replaceSamplesForHand(HandSide.RIGHT, allR)
        verifyCommittedSide = null
        verifyCandidateSide = null
        verifyCandidateMs = 0L
        verifyGoodMsL = 0L
        verifyGoodMsR = 0L
        verifyLastFrameMs = 0L
        verifyEvidenceLostSinceMs = 0L
        verifyPassL = false
        verifyPassR = false
        verifyConfEma = 0f
    }

    private fun runVerifyFrame(nowMs: Long, gyroEffective: Float) {
        val roll = atan2(gX.toDouble(), abs(gY).toDouble().coerceAtLeast(1.0)).toFloat()
        val pitch = atan2(gZ.toDouble(), abs(gY).toDouble().coerceAtLeast(1.0)).toFloat()
        val gyroFresh = if (hasGyro) (lastGyroMs > 0L && nowMs - lastGyroMs <= 150L) else (lastAccMs > 0L && nowMs - lastAccMs <= 200L)
        val (pDir, pConf) = verifyModel.estimate(roll, pitch, if (gyroFresh) gyroEffective else 9f)
        verifyConfEma = verifyConfEma * 0.85f + pConf * 0.15f

        val rawSide = if (gyroFresh && pConf >= 0.22f && abs(pDir) >= 0.30f) {
            if (pDir < 0f) HandSide.LEFT else HandSide.RIGHT
        } else null

        if (rawSide != verifyCandidateSide) {
            verifyCandidateSide = rawSide
            verifyCandidateMs = nowMs
        } else if (rawSide != null && nowMs - verifyCandidateMs >= 180L) {
            verifyCommittedSide = rawSide
        }
        if (rawSide == null) {
            if (verifyEvidenceLostSinceMs == 0L) verifyEvidenceLostSinceMs = nowMs
            if (nowMs - verifyEvidenceLostSinceMs > 300L) verifyCommittedSide = null
        } else {
            verifyEvidenceLostSinceMs = 0L
        }

        val dtMs = if (verifyLastFrameMs > 0L) (nowMs - verifyLastFrameMs).coerceIn(0L, 100L) else 0L
        verifyLastFrameMs = nowMs
        if (gyroFresh && gyroEffective < 0.55f && rawSide != null && rawSide == verifyCommittedSide) {
            if (rawSide == HandSide.LEFT) {
                verifyGoodMsL += dtMs
                if (verifyGoodMsL >= 1200L) verifyPassL = true
            } else {
                verifyGoodMsR += dtMs
                if (verifyGoodMsR >= 1200L) verifyPassR = true
            }
        }
    }

    private fun onPrimaryLeftButton() {
        when (stage) {
            Stage.INTRO -> enterStage(Stage.LEFT, targetSceneIndex = 0, clearResult = true)
            Stage.LEFT -> enterStage(Stage.LEFT, targetSceneIndex = sceneIndex, clearResult = true)
            Stage.RIGHT -> enterStage(Stage.RIGHT, targetSceneIndex = sceneIndex, clearResult = true)
            Stage.VERIFY -> {
                if (advancedMode) {
                    // 高级模式从头重录全部场景
                    for (i in scenes.indices) {
                        leftResults[i] = null
                        rightResults[i] = null
                    }
                    enterStage(Stage.LEFT, targetSceneIndex = 0, clearResult = true)
                } else {
                    enterStage(Stage.LEFT, targetSceneIndex = 0, clearResult = true)
                }
            }
        }
    }

    private fun onSecondaryButton() {
        when (stage) {
            Stage.LEFT, Stage.RIGHT -> {
                // 高级模式允许跳过第 2~4 组可选场景（确保至少已有 1 组完整的左右手样本）
                if (advancedMode && canSkipCurrentScene()) {
                    leftResults[sceneIndex] = null
                    rightResults[sceneIndex] = null
                    if (sceneIndex < scenes.lastIndex) {
                        enterStage(Stage.LEFT, targetSceneIndex = sceneIndex + 1, clearResult = false)
                    } else {
                        enterStage(Stage.VERIFY, targetSceneIndex = sceneIndex, clearResult = false)
                    }
                }
            }
            Stage.VERIFY -> {
                if (!advancedMode) {
                    enterStage(Stage.RIGHT, targetSceneIndex = 0, clearResult = true)
                }
            }
            else -> Unit
        }
    }

    private fun canSkipCurrentScene(): Boolean {
        return advancedMode && sceneIndex >= 1 && allLeftResults().isNotEmpty() && allRightResults().isNotEmpty()
    }

    private fun onFinishButton() {
        when (stage) {
            Stage.INTRO -> enterStage(Stage.LEFT, targetSceneIndex = 0, clearResult = true)
            Stage.LEFT -> {
                if (!advancedMode && leftResults[sceneIndex] != null) {
                    val nextStage = if (rightResults[sceneIndex] != null) Stage.VERIFY else Stage.RIGHT
                    enterStage(nextStage, targetSceneIndex = sceneIndex, clearResult = false)
                }
            }
            Stage.VERIFY -> saveAndReturn()
            else -> Unit
        }
    }

    private fun computeCrossSeparation(
        leftList: List<GripPoseCapture.CaptureResult>,
        rightList: List<GripPoseCapture.CaptureResult>
    ): Float {
        if (leftList.isEmpty() || rightList.isEmpty()) return 0f
        // 使用跨类最近邻平均分离度，避免多俯仰角场景下全局质心失真
        val crossL = leftList.map { l ->
            rightList.minOf { r ->
                GripPoseCapture.postureDistance(l.medianRoll to l.medianPitch, r.medianRoll to r.medianPitch)
            }
        }.average().toFloat()
        val crossR = rightList.map { r ->
            leftList.minOf { l ->
                GripPoseCapture.postureDistance(r.medianRoll to r.medianPitch, l.medianRoll to l.medianPitch)
            }
        }.average().toFloat()
        return (crossL + crossR) * 0.5f
    }

    private fun saveAndReturn() {
        val leftList = allLeftResults()
        val rightList = allRightResults()
        if (leftList.isEmpty() || rightList.isEmpty()) {
            Toast.makeText(this, "左右手都要至少采集完成一组才能保存", Toast.LENGTH_LONG).show()
            return
        }
        val separation = computeCrossSeparation(leftList, rightList)
        if (separation < 0.035f) {
            Toast.makeText(
                this,
                "两手握姿角度太接近（仅 ${"%.1f".format(Math.toDegrees(separation.toDouble()))}°），保存了也会经常判反。请按平时最自然的握姿重录",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (!verifyPassL || !verifyPassR) {
            Toast.makeText(this, "请先在验证页分别用左手、右手握稳，看到两侧都验证通过后再保存", Toast.LENGTH_LONG).show()
            return
        }

        val allLeftPoints = leftList.flatMap { it.templatePoints }
        val allRightPoints = rightList.flatMap { it.templatePoints }
        val avgLeftRoll = leftList.map { it.medianRoll }.average().toFloat()
        val avgRightRoll = rightList.map { it.medianRoll }.average().toFloat()
        val rollDiff = avgRightRoll - avgLeftRoll
        val gravityMid: Triple<Float, Float, Boolean>? = if (abs(rollDiff) >= 0.035f) {
            Triple((avgLeftRoll + avgRightRoll) / 2f, if (rollDiff > 0f) 1f else -1f, true)
        } else null

        CallRuntime.replaceCalibratedHandSamples(allLeftPoints, allRightPoints, gravityMid)
        prefs.calibrationDone = true
        CallRuntime.refreshCalibrationTuning()

        val msg = if (advancedMode) {
            "高级校准已保存（${leftList.size} 组场景 · 左 ${allLeftPoints.size} / 右 ${allRightPoints.size} 模板），已立即生效！"
        } else {
            "校准已保存并立即生效！返回首页试试左手、右手拿着手机。"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }

    @SuppressLint("SetTextI18n")
    private fun renderUi() {
        val tvTitle = findViewById<TextView>(R.id.tvStepTitle)
        val tvCountdown = findViewById<TextView>(R.id.tvCountdown)
        val tvInstruction = findViewById<TextView>(R.id.tvInstruction)
        val tvPadHint = findViewById<TextView>(R.id.tvPadHint)
        val tvCounter = findViewById<TextView>(R.id.tvCounter)
        val tvResult = findViewById<TextView>(R.id.tvResult)
        val progress = findViewById<ProgressBar>(R.id.progressBarStep)
        val btnLeft = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSkipStep)
        val btnMid = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSecondary)
        val btnFinish = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFinish)
        val finishLp = btnFinish.layoutParams as? LinearLayout.LayoutParams
        val wantFinishMarginStart = if (stage == Stage.INTRO) 0 else (8 * resources.displayMetrics.density).toInt()
        if (finishLp != null && finishLp.marginStart != wantFinishMarginStart) {
            finishLp.marginStart = wantFinishMarginStart
            btnFinish.layoutParams = finishLp
        }

        val totalSteps = scenes.size * 2
        val currentStepNumber = sceneIndex * 2 + (if (stage == Stage.RIGHT) 2 else 1)

        when (stage) {
            Stage.INTRO -> {
                if (advancedMode) {
                    tvTitle.text = "高级多场景校准（4 场景 8 轮）"
                    tvCountdown.text = "约 30 秒完成 · 4 大真实场景多模板 · 极高识别率"
                    tvInstruction.text = "高级校准会依次采集你在 4 种真实使用姿态下的左右手倾角，生成最多 12 组个人专属 kNN 模板：\n\n" +
                        "1. 日常竖握（正握刷手机）\n" +
                        "2. 低头浏览（放低前倾阅读）\n" +
                        "3. 举高直视（站立/行走单手）\n" +
                        "4. 仰躺/侧靠（睡前躺看，支持跳过）\n\n" +
                        "全程不用点屏幕，稳住手机自动采满后进入当场验证。"
                    btnFinish.text = "开始高级校准"
                } else {
                    tvTitle.text = "左右手握姿校准（只需两步）"
                    tvCountdown.text = "约 10 秒完成 · 录完左手点击「下一步」再录右手"
                    tvInstruction.text = "为什么要校准一次？每个人的左手、右手拿手机时的机身倾角不同，先让 App 记住你本人的两种握姿，之后不摸屏幕也能准确识别。\n\n" +
                        "怎么做（就两步）：\n" +
                        "1. 用【左手】像平时刷手机一样自然拿稳手机，采满后点击「下一步」；\n" +
                        "2. 换【右手】自然拿稳手机，自动采集 2 秒；\n" +
                        "3. 当场分别用左手、右手拿着试试（手指不用点屏幕），准了再点保存。"
                    btnFinish.text = "开始校准"
                }
                tvPadHint.text = "接下来手指不用点屏幕\n只管正常拿稳手机就行"
                tvCounter.text = "准备好了就点开始"
                tvCounter.setTextColor(ContextCompat.getColor(this, R.color.brand_green))
                progress.progress = 0
                tvResult.visibility = View.GONE
                btnLeft.visibility = View.GONE
                btnMid.visibility = View.GONE
                btnFinish.visibility = View.VISIBLE
            }

            Stage.LEFT -> {
                val c = activeCapture
                val sc = currentScene()
                val leftDoneWaitingNext = !advancedMode && c.state == GripPoseCapture.State.DONE && leftResults[sceneIndex] != null
                if (leftDoneWaitingNext) {
                    tvTitle.text = "第 1 步完成：左手已录入 ✓"
                    tvCountdown.text = "请换到【右手】拿好手机，准备好后点「下一步」"
                    tvInstruction.text = "左手模板已记好了！不用着急，请先从容换到【右手】自然握持手机，确认拿稳后再点击下方「下一步」开始录入右手。"
                    tvPadHint.text = "✓ 左手采集已完成\n换好右手后点击「下一步」"
                    tvCounter.text = "左手采集完成 100%"
                    tvCounter.setTextColor(ContextCompat.getColor(this, R.color.brand_green))
                    progress.progress = 1000
                    tvResult.visibility = View.GONE
                    btnLeft.visibility = View.VISIBLE
                    btnLeft.text = "重录左手"
                    btnMid.visibility = View.GONE
                    btnFinish.visibility = View.VISIBLE
                    btnFinish.text = if (rightResults[sceneIndex] != null) "下一步" else "下一步"
                } else {
                    tvTitle.text = if (advancedMode) {
                        "第 $currentStepNumber/$totalSteps 步 · 左手（${sc.shortTag}）"
                    } else {
                        "第 1 步：用【左手】自然握稳"
                    }
                    tvCountdown.text = if (advancedMode) {
                        "${sc.name} · 稳住自动采样"
                    } else {
                        "进度只按「机身稳住的时长」累计 · 永不超时强跳"
                    }
                    tvInstruction.text = sc.leftTip
                    tvPadHint.text = c.statusText()
                    val pct = (c.progress * 100).toInt()
                    tvCounter.text = "左手采集进度 $pct%"
                    tvCounter.setTextColor(ContextCompat.getColor(this, R.color.brand_green))
                    progress.progress = (c.progress * 1000).toInt()
                    tvResult.visibility = View.GONE
                    btnLeft.visibility = View.VISIBLE
                    btnLeft.text = "重录本步"
                    if (canSkipCurrentScene()) {
                        btnMid.visibility = View.VISIBLE
                        btnMid.text = "跳过此场景"
                    } else {
                        btnMid.visibility = View.GONE
                    }
                    btnFinish.visibility = View.GONE
                }
            }

            Stage.RIGHT -> {
                val c = activeCapture
                val sc = currentScene()
                tvTitle.text = if (advancedMode) {
                    "第 $currentStepNumber/$totalSteps 步 · 右手（${sc.shortTag}）"
                } else {
                    "第 2 步：换【右手】自然握稳"
                }
                tvCountdown.text = if (advancedMode) {
                    "${sc.name} · 晃动保留进度"
                } else {
                    "像平时右手刷手机那样握着 · 晃动了也别慌，进度保留"
                }
                tvInstruction.text = sc.rightTip
                var status = c.statusText()
                val sameSceneLeft = leftResults[sceneIndex]
                if (sameSceneLeft != null && (c.state == GripPoseCapture.State.CAPTURING || c.state == GripPoseCapture.State.DONE)) {
                    val d = GripPoseCapture.postureDistance(
                        sameSceneLeft.medianRoll to sameSceneLeft.medianPitch,
                        c.lastRollRad to c.lastPitchRad
                    )
                    val deg = Math.toDegrees(d.toDouble())
                    if (deg < 2.2) {
                        status += "\n（小提示：当前角度与本场景左手几乎一样，确认已换到右手即可）"
                    }
                }
                tvPadHint.text = status
                val pct = (c.progress * 100).toInt()
                tvCounter.text = "右手采集进度 $pct%"
                tvCounter.setTextColor(ContextCompat.getColor(this, R.color.brand_green))
                progress.progress = (c.progress * 1000).toInt()
                tvResult.visibility = View.GONE
                btnLeft.visibility = View.VISIBLE
                btnLeft.text = "重录本步"
                if (canSkipCurrentScene()) {
                    btnMid.visibility = View.VISIBLE
                    btnMid.text = "跳过此场景"
                } else {
                    btnMid.visibility = View.GONE
                }
                btnFinish.visibility = View.GONE
            }

            Stage.VERIFY -> {
                val cur = verifyCommittedSide
                tvTitle.text = "当场验证：左手、右手拿着试试"
                tvCountdown.text = when {
                    verifyPassL && verifyPassR -> "✓ 左右手不摸屏测试都已验证通过！"
                    cur != null -> "当前匹配置信度 ${(verifyConfEma * 100).toInt()}%"
                    else -> "请自然握稳手机（手指不用点屏幕）"
                }
                tvCounter.text = when (cur) {
                    HandSide.LEFT -> "当前传感器判断：左手"
                    HandSide.RIGHT -> "当前传感器判断：右手"
                    else -> "当前：观察你的握姿中…"
                }
                tvCounter.setTextColor(
                    when (cur) {
                        HandSide.LEFT -> ContextCompat.getColor(this, R.color.apple_blue)
                        HandSide.RIGHT -> ContextCompat.getColor(this, R.color.apple_green)
                        else -> ContextCompat.getColor(this, R.color.text_secondary)
                    }
                )

                tvInstruction.text = when {
                    verifyPassL && verifyPassR -> "太好了！左手拿着认左手、右手拿着认右手都已经验证通过。\n点右下角【保存并返回】即可永久生效。"
                    cur == HandSide.LEFT -> "现在识别为【左手】，而且握得很稳！\n请接着换到【右手】自然拿着手机（不用点屏幕），看它会不会切成右手。"
                    cur == HandSide.RIGHT -> "现在识别为【右手】，而且握得很稳！\n请接着换到【左手】自然拿着手机（不用点屏幕），看它会不会切成左手。"
                    else -> "请先用【左手】自然握着手机静止 2 秒看看大字准不准，然后再换【右手】试 2 秒。"
                }
                val liveRollDeg = Math.toDegrees(atan2(gX.toDouble(), abs(gY).toDouble().coerceAtLeast(1.0)))
                tvPadHint.text = "实时滚转角 ${"%.1f".format(liveRollDeg)}° · 陀螺仪平稳度 ${"%.2f".format(gyroMagNow)}"
                progress.progress = ((verifyGoodMsL.coerceAtMost(1200L) + verifyGoodMsR.coerceAtMost(1200L)) * 1000L / 2400L).toInt()

                val leftList = allLeftResults()
                val rightList = allRightResults()
                val sepText = if (leftList.isNotEmpty() && rightList.isNotEmpty()) {
                    val d = computeCrossSeparation(leftList, rightList)
                    val deg = Math.toDegrees(d.toDouble())
                    val quality = when {
                        deg >= 4.0 -> "清晰（很好区分）"
                        deg >= 2.3 -> "可分（正常识别）"
                        else -> "偏接近（若常混滑建议按平时最自然的握姿重录）"
                    }
                    "两手姿态差异：${"%.1f".format(deg)}° —— $quality"
                } else "（左右手都要采集完成才能保存）"

                val totalLTemplates = leftList.sumOf { it.templatePoints.size }
                val totalRTemplates = rightList.sumOf { it.templatePoints.size }
                tvResult.visibility = View.VISIBLE
                tvResult.text = buildString {
                    appendLine(sepText)
                    if (advancedMode) {
                        append("已采场景：${leftList.size}/${scenes.size} 组（左 $totalLTemplates 模板 · 右 $totalRTemplates 模板）")
                    } else {
                        val lDeg = leftList.firstOrNull()?.let { Math.toDegrees(it.medianRoll.toDouble()) } ?: Double.NaN
                        val rDeg = rightList.firstOrNull()?.let { Math.toDegrees(it.medianRoll.toDouble()) } ?: Double.NaN
                        append("左手已录：${if (leftList.isNotEmpty()) "✓（${"%.1f".format(lDeg)}°）" else "未录"}  ")
                        append("右手已录：${if (rightList.isNotEmpty()) "✓（${"%.1f".format(rDeg)}°）" else "未录"}")
                    }
                }

                btnLeft.visibility = View.VISIBLE
                btnLeft.text = if (advancedMode) "全部重录" else "重录左手"
                if (advancedMode) {
                    btnMid.visibility = View.GONE
                } else {
                    btnMid.visibility = View.VISIBLE
                    btnMid.text = "重录右手"
                }
                btnFinish.visibility = View.VISIBLE
                btnFinish.text = "保存并返回"
            }
        }
    }

    override fun onDestroy() {
        exited = true
        cancelAutoAdvance()
        handler.removeCallbacksAndMessages(null)
        try {
            sensorManager?.unregisterListener(sensorListener)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ADVANCED_MODE = "advanced_mode"
    }
}
