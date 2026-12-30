package dev.sof.messenger.core

/** Простейший лог без платформенных зависимостей: sink ставит UI/файл, кольцевой буфер — для экрана «Диагностика». */
object Logx {

    private const val MAX_LINES = 400
    private val lines = ArrayDeque<String>()

    @Volatile
    var sink: ((String) -> Unit)? = null

    @Volatile
    var enabled: Boolean = true

    fun i(tag: String, message: String) {
        if (!enabled) return
        val line = "%tH:%tM:%tS %s: %s".format(System.currentTimeMillis(), System.currentTimeMillis(), System.currentTimeMillis(), tag, message)
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        sink?.invoke(line)
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun clear() = synchronized(lines) { lines.clear() }
}
