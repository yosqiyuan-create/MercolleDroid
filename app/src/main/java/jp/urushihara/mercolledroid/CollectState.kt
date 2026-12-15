package jp.urushihara.mercolledroid

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** v1.2.0 裏の文字で集めた結果とログ。メモリに持ち、終わった時に結果をファイルへ保存する（Collector） */
object CollectState {
    enum class Phase { IDLE, RUNNING, DONE }

    class CItem(val name: String, val price: Int, val mark: String, val site: String, val word: String, val at: Long)

    @Volatile var phase = Phase.IDLE
        private set
    @Volatile var site = ""
        private set
    @Volatile var word = ""
        private set
    @Volatile var startedAt = 0L
        private set
    @Volatile var endedAt = 0L
        private set
    @Volatile var dup = 0
    @Volatile var excluded = 0
    @Volatile var savedPath: String? = null
    /** 表示を作り直すかどうかの目印（増えたら変わった） */
    @Volatile var version = 0
        private set

    private val items = ArrayList<CItem>()
    private val log = ArrayList<String>()

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() {
        version++
        main.post { listeners.toList().forEach { it() } }
    }

    private val timeFmt get() = SimpleDateFormat("HH:mm:ss", Locale.JAPAN)
    private val dateFmt get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN)

    fun begin(site: String, word: String) {
        synchronized(this) { items.clear(); log.clear() }
        this.site = site
        this.word = word
        dup = 0
        excluded = 0
        savedPath = null
        startedAt = System.currentTimeMillis()
        endedAt = 0
        phase = Phase.RUNNING
        changed()
    }

    fun add(name: String, price: Int, mark: String, itemSite: String = "") {
        synchronized(this) { items += CItem(name, price, mark, itemSite.ifEmpty { site }, word, System.currentTimeMillis()) }
    }

    fun count(): Int = synchronized(this) { items.size }

    fun log(line: String) {
        val t = timeFmt.format(Date())
        synchronized(this) { line.split('\n').forEach { log += "$t $it" } }
        changed()
    }

    fun finish() {
        endedAt = System.currentTimeMillis()
        phase = Phase.DONE
        changed()
    }

    fun elapsedMs(): Long = when {
        startedAt == 0L -> 0
        endedAt > 0 -> endedAt - startedAt
        else -> System.currentTimeMillis() - startedAt
    }

    fun perMinute(): Double {
        val ms = elapsedMs()
        return if (ms <= 0) 0.0 else count() * 60000.0 / ms
    }

    /** 新規12件 重複3件 除外2件 3分12秒 45.0件/分 */
    fun summary(): String {
        val (normal, sold, auc) = synchronized(this) {
            Triple(items.count { it.mark.isEmpty() }, items.count { "売り切れ" in it.mark || "落札" in it.mark }, items.count { "オークション" in it.mark })
        }
        return "新規${count()}件(通常$normal 売切$sold オク$auc) 重複${dup}件 除外${excluded}件 ${CaptureState.duration(elapsedMs())} ${"%.1f".format(perMinute())}件/分"
    }

    /** 画面に出す一覧（商品名 / 値段 / 印 / サイト / 検索ワード） */
    fun listText(): String = synchronized(this) {
        items.joinToString("\n") { "${it.name} / ¥${"%,d".format(it.price)} / ${it.mark.ifEmpty { "-" }} / ${it.site} / ${it.word}" }
    }

    /** 1件1行・タブ区切り（商品名、値段、売り切れ、サイト、検索ワード、日時）。コピーとファイル保存で同じ */
    fun tsv(): String = synchronized(this) {
        items.joinToString("") { "${clean(it.name)}\t${it.price}\t${it.mark}\t${it.site}\t${clean(it.word)}\t${dateFmt.format(Date(it.at))}\n" }
    }

    fun logText(): String = synchronized(this) { log.joinToString("\n") }

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
}
