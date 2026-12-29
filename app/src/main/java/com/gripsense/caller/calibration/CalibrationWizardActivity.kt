package com.gripsense.caller.calibration

import android.annotation.SuppressLint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.gripsense.caller.R
import com.gripsense.caller.data.PrefsRepository
import com.gripsense.caller.engine.PosturePrototypeModel
import com.gripsense.caller.statemachine.CallRuntime
import com.gripsense.caller.statemachine.HandSide
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 极简且准确的个人握姿校准（替代旧版 7 步易丢样本向导）：
 * - 流程仅 3 屏：① 左手自然握稳自动采集 → ② 右手自然握稳自动采集 → ③ 当场不摸屏验证（准了才保存）。
 * - 提示全部用大白话，实时告诉用户当前处于「拿起中 / 太平放 / 请稳住 / 正在采第几秒 / 晃动暂停保留进度」哪一步。
 * - 采样只用三轴陀螺仪模长与线加速度模长判定稳态的重力向量样本；不超时强跳、不丢已采进度。
 * - 保存时「整体替换」对应手的模板（清除旧坏模板残留），直接写入主进程运行时内存并立即生效。
 */
class CalibrationWizardActivity : AppCompatActivity() {

    private enum class Stage { INTRO, LEFT, RIGHT, VERIFY }

    private lateinit var prefs: PrefsRepository
    private var sensorManager: SensorManager? = null
    private var registeredSensors = false
    private val handler = Handler(Looper.getMainLooper())

    private var stage: Stage = Stage.INTRO
    private var exited = false

    private val leftCapture = GripPoseCapture(targetStableSec = 1.8f)
    private val rightCapture = GripPoseCapture(targetStableSec = 1.8f)

    private var leftResult: GripPoseCapture.CaptureResult? = null
    private var rightResult: GripPoseCapture.CaptureResult? = null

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

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val now = SystemClock.elapsedRealtime()
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    // 与运行时 ImuFeatureModel 同一滤波定义（tau=0.095s，按真实 dt），
                    // 保证校准模板角度与来电判定角度同尺度（v9）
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
                        // 线加速度用更新前的重力估计计算，避免残差被系统性缩小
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
                    // 有陀螺仪时过期数据禁止采样；无陀螺仪设备回退到加速度计稳定性估计（linMag + 重力变化率）
                    val gyroEffective = if (hasGyro) {
                        if (lastGyroMs > 0L && now - lastGyroMs <= 150L) gyroMagNow else 9f
                    } else {
                        maxOf(linMagNow * 0.45f, gDeltaRate * 0.15f)
                    }

                    if (stage == Stage.LEFT && leftCapture.state != GripPoseCapture.State.DONE) {
                        leftCapture.onFrame(now, gX, gY, gZ, gyroEffective, linMagNow)
                        if (leftCapture.state == GripPoseCapture.State.DONE) {
                            val res = leftCapture.buildResult()
                            if (res != null) {
                                leftResult = res
                                scheduleAutoNext(if (rightResult != null) Stage.VERIFY else Stage.RIGHT, 1100L)
                            } else {
                                Toast.makeText(this@CalibrationWizardActivity, "左手样本太散（可能中途换手或握姿漂移），请用左手自然握稳重录", Toast.LENGTH_LONG).show()
                                leftCapture.reset()
                            }
                        }
                    } else if (stage == Stage.RIGHT && rightCapture.state != GripPoseCapture.State.DONE) {
                        rightCapture.onFrame(now, gX, gY, gZ, gyroEffective, linMagNow)
                        if (rightCapture.state == GripPoseCapture.State.DONE) {
                            val res = rightCapture.buildResult()
                            if (res != null) {
                                rightResult = res
                                scheduleAutoNext(Stage.VERIFY, 1100L)
                            } else {
                                Toast.makeText(this@CalibrationWizardActivity, "右手样本太散（可能中途换手或握姿漂移），请用右手自然握稳重录", Toast.LENGTH_LONG).show()
                                rightCapture.reset()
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
                    gyroMagNow = sqrt(gx * gx + gy * gy + gz * gz)
                    lastGyroMs = now
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibration)
        prefs = PrefsRepository(this)
        sensorManager = getSystemService(SensorManager::class.java)

        findViewById<View>(R.id.btnSkipStep).setOnClickListener { onPrimaryLeftButton() }
        findViewById<View>(R.id.btnSecondary).setOnClickListener { onSecondaryButton() }
        findViewById<View>(R.id.btnFinish).setOnClickListener { onFinishButton() }
        findViewById<View>(R.id.btnCancel).setOnClickListener { finish() }

        val restoredStage = savedInstanceState?.getString(KEY_STAGE)?.let {
            try { Stage.valueOf(it) } catch (_: IllegalArgumentException) { null }
        }
        val initialStage = when (restoredStage) {
            Stage.LEFT, Stage.RIGHT -> restoredStage
            else -> Stage.INTRO
        }
        enterStage(initialStage)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_STAGE, stage.name)
    }

    override fun onResume() {
        super.onResume()
        registerImuSensors()
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
    }

    override fun onPause() {
        // 切后台/来电打断时停止采样、停止 UI 刷新与自动跳步，避免在用户没握着时继续推进校准（v9）
        handler.removeCallbacks(uiTick)
        cancelAutoAdvance()
        try {
            sensorManager?.unregisterListener(sensorListener)
        } catch (_: Throwable) {
        }
        registeredSensors = false
        gravityInit = false
        lastAccMs = 0L
        lastGyroMs = 0L
        super.onPause()
    }

    private fun registerImuSensors() {
        if (registeredSensors) return
        val sm = sensorManager ?: return
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(sensorListener, it, 20_000, handler) }
        val gyroSensor = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        hasGyro = gyroSensor != null
        gyroSensor?.let { sm.registerListener(sensorListener, it, 20_000, handler) }
        registeredSensors = true
    }

    private fun cancelAutoAdvance() {
        autoAdvanceRunnable?.let { handler.removeCallbacks(it) }
        autoAdvanceRunnable = null
    }

    private fun scheduleAutoNext(target: Stage, delayMs: Long) {
        cancelAutoAdvance()
        val fromStage = stage
        val r = Runnable {
            if (!exited && stage == fromStage) enterStage(target)
        }
        autoAdvanceRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun enterStage(s: Stage, clearResult: Boolean = false) {
        cancelAutoAdvance()
        stage = s
        if (s == Stage.LEFT) {
            leftCapture.reset()
            if (clearResult) leftResult = null
        }
        if (s == Stage.RIGHT) {
            rightCapture.reset()
            if (clearResult) rightResult = null
        }
        if (s == Stage.VERIFY) prepareVerifyModel()
        renderUi()
    }

    private fun prepareVerifyModel() {
        verifyModel.clear()
        leftResult?.let { verifyModel.replaceSamplesForHand(HandSide.LEFT, it.templatePoints) }
        rightResult?.let { verifyModel.replaceSamplesForHand(HandSide.RIGHT, it.templatePoints) }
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

        // 验证阈值与运行时对齐（v9）：旧版 pConf>=0.16 就算识别，低于来电融合真正能切换的水平，
        // 校准页显示“准了”、来电却不切。现要求 pConf>=0.22 且方向明确。
        val rawSide = if (gyroFresh && pConf >= 0.22f && abs(pDir) >= 0.30f) {
            if (pDir < 0f) HandSide.LEFT else HandSide.RIGHT
        } else null

        if (rawSide != verifyCandidateSide) {
            verifyCandidateSide = rawSide
            verifyCandidateMs = nowMs
        } else if (rawSide != null && nowMs - verifyCandidateMs >= 180L) {
            verifyCommittedSide = rawSide
        }
        // 证据丢失后旧结论必须失效（v9）：旧版证据变弱时 committed 不清，靠旧侧继续刷满验证
        if (rawSide == null) {
            if (verifyEvidenceLostSinceMs == 0L) verifyEvidenceLostSinceMs = nowMs
            if (nowMs - verifyEvidenceLostSinceMs > 300L) verifyCommittedSide = null
        } else {
            verifyEvidenceLostSinceMs = 0L
        }

        // 按持续时间累计（不是帧数），且必须当前证据与结论一致、机身平稳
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
            Stage.INTRO -> enterStage(Stage.LEFT, clearResult = true)
            Stage.LEFT -> enterStage(Stage.LEFT, clearResult = true)
            Stage.RIGHT -> enterStage(Stage.RIGHT, clearResult = true)
            Stage.VERIFY -> enterStage(Stage.LEFT, clearResult = true)
        }
    }

    private fun onSecondaryButton() {
        when (stage) {
            // 不再允许跳过某一只手（v9）：单侧模板无法可靠判另一只手，
            // 旧版“跳过后靠在线学习补”正是左右识别长期不准的来源之一。
            Stage.VERIFY -> enterStage(Stage.RIGHT, clearResult = true)
            else -> Unit
        }
    }

    private fun onFinishButton() {
        when (stage) {
            Stage.INTRO -> finish()
            Stage.VERIFY -> saveAndReturn()
            else -> Unit // 采集页不提供半途完成，必须采满并通过质量检查
        }
    }

    private fun saveAndReturn() {
        val l = leftResult
        val r = rightResult
        if (l == null || r == null) {
            Toast.makeText(this, "左右手都要采集完成才能保存，单侧模板无法可靠识别另一只手", Toast.LENGTH_LONG).show()
            return
        }
        val separation = GripPoseCapture.postureDistance(
            l.medianRoll to l.medianPitch, r.medianRoll to r.medianPitch
        )
        if (separation < 0.035f) {
            Toast.makeText(
                this,
                "两手握姿角度太接近（仅 ${"%.1f".format(Math.toDegrees(separation.toDouble()))}°），保存了也会经常判反。请按平时最自然的握姿分别重录左右手",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (!verifyPassL || !verifyPassR) {
            Toast.makeText(this, "请先在验证页分别用左手、右手握稳，看到两侧都验证通过后再保存", Toast.LENGTH_LONG).show()
            return
        }

        // 重力中点直接由左右校准样本中位数 roll 计算（v9）：
        // 旧版用完成瞬间单帧 gx 和任意分母 5.0 反推，偏差可达数度，接近左右手全部角度差。
        val rollDiff = r.medianRoll - l.medianRoll
        val gravityMid: Triple<Float, Float, Boolean>? = if (abs(rollDiff) >= 0.035f) {
            Triple((l.medianRoll + r.medianRoll) / 2f, if (rollDiff > 0f) 1f else -1f, true)
        } else null

        CallRuntime.replaceCalibratedHandSamples(l.templatePoints, r.templatePoints, gravityMid)
        prefs.calibrationDone = true
        CallRuntime.refreshCalibrationTuning()

        Toast.makeText(this, "校准已保存并立即生效！返回首页试试左手、右手拿着手机。", Toast.LENGTH_LONG).show()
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

        when (stage) {
            Stage.INTRO -> {
                tvTitle.text = "左右手握姿校准（只需两步）"
                tvCountdown.text = "约 10 秒完成 · 不用滑屏 · 当场验证准不准"
                tvInstruction.text = "为什么要校准一次？每个人的左手、右手拿手机时的机身倾角不同，先让 App 记住你本人的两种握姿，之后不摸屏幕也能准确识别。\n\n" +
                    "怎么做（就两步）：\n" +
                    "1. 用【左手】像平时刷手机一样自然拿稳手机，放稳后自动采集 2 秒；\n" +
                    "2. 换【右手】自然拿稳手机，自动采集 2 秒；\n" +
                    "3. 当场分别用左手、右手拿着试试（手指不用点屏幕），准了再点保存。"
                tvPadHint.text = "接下来手指不用点屏幕\n只管正常拿稳手机就行"
                tvCounter.text = "准备好了就点开始"
                tvCounter.setTextColor(getColor(R.color.brand_green))
                progress.progress = 0
                tvResult.visibility = View.GONE
                btnLeft.text = "开始校准"
                btnMid.visibility = View.GONE
                btnFinish.visibility = View.VISIBLE
                btnFinish.text = "取消"
            }

            Stage.LEFT -> {
                val c = leftCapture
                tvTitle.text = "第 1 步：用【左手】自然握稳"
                tvCountdown.text = "进度只按「机身稳住的时长」累计 · 永不超时强跳"
                tvInstruction.text = "请现在换到【左手】，像平时单手刷手机那样自然拿着（屏幕斜对着自己，手指放哪都行，不用刻意摆角度）。\n握稳不动后系统会自动采集，进度条满了自动进入下一步。"
                tvPadHint.text = c.statusText()
                val pct = (c.progress * 100).toInt()
                tvCounter.text = "左手采集进度 $pct%"
                tvCounter.setTextColor(getColor(R.color.brand_green))
                progress.progress = (c.progress * 1000).toInt()
                tvResult.visibility = View.GONE
                btnLeft.text = "重录左手"
                btnMid.visibility = View.GONE
                btnFinish.visibility = View.GONE
            }

            Stage.RIGHT -> {
                val c = rightCapture
                tvTitle.text = "第 2 步：换【右手】自然握稳"
                tvCountdown.text = "像平时右手刷手机那样握着 · 晃动了也别慌，进度保留"
                tvInstruction.text = "左手模板已经记好了！现在请换到【右手】，像平时右手单手拿着手机那样自然握稳（和左手姿势自然一些即可，不需要夸张地歪手机）。\n进度满后自动进入验证。"
                var status = c.statusText()
                if (leftResult != null && (c.state == GripPoseCapture.State.CAPTURING || c.state == GripPoseCapture.State.DONE)) {
                    val d = GripPoseCapture.postureDistance(
                        leftResult!!.medianRoll to leftResult!!.medianPitch,
                        c.lastRollRad to c.lastPitchRad
                    )
                    val deg = Math.toDegrees(d.toDouble())
                    if (deg < 2.2) {
                        status += "\n（小提示：当前角度与左手几乎一样，确认已换到右手即可）"
                    }
                }
                tvPadHint.text = status
                val pct = (c.progress * 100).toInt()
                tvCounter.text = "右手采集进度 $pct%"
                tvCounter.setTextColor(getColor(R.color.brand_green))
                progress.progress = (c.progress * 1000).toInt()
                tvResult.visibility = View.GONE
                btnLeft.text = "重录右手"
                btnMid.visibility = View.GONE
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
                tvCounter.setTextColor(if (cur == HandSide.LEFT) 0xFF007AFF.toInt() else if (cur == HandSide.RIGHT) 0xFF34A853.toInt() else 0xFF8E8E93.toInt())

                tvInstruction.text = when {
                    verifyPassL && verifyPassR -> "太好了！左手拿着认左手、右手拿着认右手都已经验证通过。\n点右下角【保存并返回】即可永久生效。"
                    cur == HandSide.LEFT -> "现在识别为【左手】，而且握得很稳！\n请接着换到【右手】自然拿着手机（不用点屏幕），看它会不会切成右手。"
                    cur == HandSide.RIGHT -> "现在识别为【右手】，而且握得很稳！\n请接着换到【左手】自然拿着手机（不用点屏幕），看它会不会切成左手。"
                    else -> "请先用【左手】自然握着手机静止 2 秒看看大字准不准，然后再换【右手】试 2 秒。"
                }
                val liveRollDeg = Math.toDegrees(atan2(gX.toDouble(), abs(gY).toDouble().coerceAtLeast(1.0)))
                tvPadHint.text = "实时滚转角 ${"%.1f".format(liveRollDeg)}° · 陀螺仪平稳度 ${"%.2f".format(gyroMagNow)}"
                progress.progress = ((verifyGoodMsL.coerceAtMost(1200L) + verifyGoodMsR.coerceAtMost(1200L)) * 1000L / 2400L).toInt()

                val lDeg = leftResult?.let { Math.toDegrees(it.medianRoll.toDouble()) } ?: Double.NaN
                val rDeg = rightResult?.let { Math.toDegrees(it.medianRoll.toDouble()) } ?: Double.NaN
                val sepText = if (leftResult != null && rightResult != null) {
                    val d = GripPoseCapture.postureDistance(
                        leftResult!!.medianRoll to leftResult!!.medianPitch,
                        rightResult!!.medianRoll to rightResult!!.medianPitch
                    )
                    val deg = Math.toDegrees(d.toDouble())
                    val quality = when {
                        deg >= 4.0 -> "清晰（很好区分）"
                        deg >= 2.3 -> "可分（正常识别）"
                        else -> "偏接近（若常混滑建议按平时最自然的握姿重录）"
                    }
                    "两手姿态差异：${"%.1f".format(deg)}° —— $quality"
                } else "（左右手都要采集完成才能保存）"

                tvResult.visibility = View.VISIBLE
                tvResult.text = buildString {
                    appendLine(sepText)
                    append("左手已录：${if (leftResult != null) "✓（${"%.1f".format(lDeg)}°）" else "未录"}  ")
                    append("右手已录：${if (rightResult != null) "✓（${"%.1f".format(rDeg)}°）" else "未录"}")
                }

                btnLeft.text = "重录左手"
                btnMid.visibility = View.VISIBLE
                btnMid.text = "重录右手"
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
        private const val KEY_STAGE = "calibration_stage"
    }
}
