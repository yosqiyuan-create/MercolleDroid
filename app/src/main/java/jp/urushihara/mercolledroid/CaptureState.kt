package jp.urushihara.mercolledroid

import android.os.Handler
import android.os.Looper

/** 撮影の状態。画面（MainActivity）と浮動ボタンがこれを見て表示を変える */
object CaptureState {
    enum class Phase { IDLE, STARTING, RUNNING, DONE, STOPPED, ERROR }

    @Volatile var phase: Phase = Phase.IDLE
        private set
    @Volatile var count: Int = 0
        private set
    @Volatile var folder: String = ""
        private set
    @Volatile var error: String? = null
        private set
    /** 撮り始めた時刻・撮り終えた時刻（System.currentTimeMillis。0＝まだ） */
    @Volatile var startedAt: Long = 0
        private set
    @Volatile var endedAt: Long = 0
        private set

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }

    private fun notifyAll_() {
        main.post { listeners.toList().forEach { it() } }
    }

    fun starting(folder: String) {
        this.folder = folder
        count = 0
        error = null
        startedAt = 0
        endedAt = 0
        phase = Phase.STARTING
        notifyAll_()
    }

    fun running() { startedAt = System.currentTimeMillis(); phase = Phase.RUNNING; notifyAll_() }
    fun shot(n: Int) { count = n; notifyAll_() }
    fun finished(byEnd: Boolean) {
        if (startedAt > 0 && endedAt == 0L) endedAt = System.currentTimeMillis()
        phase = if (byEnd) Phase.DONE else Phase.STOPPED
        notifyAll_()
    }
    fun failed(text: String) {
        if (startedAt > 0 && endedAt == 0L) endedAt = System.currentTimeMillis()
        error = text; phase = Phase.ERROR; notifyAll_()
    }

    /** 撮っている（撮った）時間（ミリ秒）。撮り始める前は 0 */
    fun elapsedMs(): Long = when {
        startedAt == 0L -> 0
        endedAt > 0 -> endedAt - startedAt
        else -> System.currentTimeMillis() - startedAt
    }

    /** 1分あたりの枚数 */
    fun perMinute(): Double {
        val ms = elapsedMs()
        return if (ms <= 0) 0.0 else count * 60000.0 / ms
    }

    /** 浮動ボタン用の短い時間：0:52、1:02:03 */
    fun clock(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    /** 結果の時間：19分30秒、1時間2分3秒 */
    fun duration(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "${h}時間${m}分${sec}秒" else "${m}分${sec}秒"
    }

    /** 結果の一行：撮影終了 279枚 19分30秒（14.3枚/分） */
    fun summary(): String {
        val head = when (phase) {
            Phase.DONE -> "撮影終了"
            Phase.STOPPED -> "撮影を止めました"
            Phase.ERROR -> "撮影が止まりました"
            else -> "撮影中"
        }
        return "$head ${count}枚 ${duration(elapsedMs())}（${"%.1f".format(perMinute())}枚/分）"
    }

    val isActive: Boolean get() = phase == Phase.STARTING || phase == Phase.RUNNING
}
