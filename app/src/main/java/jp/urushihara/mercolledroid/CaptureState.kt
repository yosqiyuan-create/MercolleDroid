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
        phase = Phase.STARTING
        notifyAll_()
    }

    fun running() { phase = Phase.RUNNING; notifyAll_() }
    fun shot(n: Int) { count = n; notifyAll_() }
    fun finished(byEnd: Boolean) { phase = if (byEnd) Phase.DONE else Phase.STOPPED; notifyAll_() }
    fun failed(text: String) { error = text; phase = Phase.ERROR; notifyAll_() }

    val isActive: Boolean get() = phase == Phase.STARTING || phase == Phase.RUNNING
}
