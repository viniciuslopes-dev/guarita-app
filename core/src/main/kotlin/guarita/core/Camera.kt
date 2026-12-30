package guarita.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

enum class Move(val wire: String) {
    UP("DirectionUp"), DOWN("DirectionDown"), LEFT("DirectionLeft"), RIGHT("DirectionRight"), CLOSER("ZoomTile"), WIDER("ZoomWide");
    fun flipped() = when (this) { LEFT -> RIGHT; RIGHT -> LEFT; else -> this }
}
data class Clip(val file: String, val begin: LocalDateTime, val end: LocalDateTime, val bytes: Long) {
    val seconds get() = java.time.Duration.between(begin, end).seconds
}
/** Posicao gravada na camera. A 100 e a principal: e para ela que a camera volta. */
data class Place(val id: Int, val name: String)
/** Girar atras de quem se move, e em quantos segundos voltar para a posicao principal. [sense]: 0 baixa, 1 media, 2 alta. */
data class Follow(val on: Boolean, val backAfter: Int, val sense: Int)
data class Alert(val kind: String, val time: LocalDateTime)

/** Sessao com uma camera, igual por Wi-Fi ou a distancia. As chamadas bloqueiam: use fora da tela. */
class Camera(private val link: Link, private val channel: Int = 0) : AutoCloseable {
    val remote get() = link.remote
    @Volatile var onSample: ((Sample) -> Unit)? = null
    @Volatile var onAlert: ((Alert) -> Unit)? = null
    @Volatile var onLost: ((CameraException) -> Unit)? = null
    @Volatile private var closed = false
    @Volatile private var lost: CameraException? = null
    private var session = 0
    private var sequence = 0
    private var loggedUser = ""
    private var loggedPassword = ""
    private val waiting = ConcurrentHashMap<Int, LinkedBlockingQueue<JSONObject>>()
    private val parser = MediaParser()
    private val pictures = LinkedBlockingQueue<ByteArray>()
    @Volatile private var playback: LinkedBlockingQueue<Frame>? = null
    private var liveQuality: String? = null; private var lightName: String? = null
    private var aliveMs = 14_000L

    fun login(user: String, password: String) {
        Thread(::read, "guarita-leitura").apply { isDaemon = true; start() }
        val reply = ask(1000, JSONObject().put("EncryptType", "MD5").put("LoginType", "DVRIP-Web").put("UserName", user).put("PassWord", passwordDigest(password)), 15_000)
        when (val ret = reply.optInt("Ret")) {
            100 -> {}
            205, 206 -> throw CameraException(Failure.LOCKED,
                if (password.isEmpty()) "A c\u00e2mera n\u00e3o aceitou entrar sem senha. Toque em Ajustar e informe a senha dela"
                else "Conta bloqueada pela c\u00e2mera (muitas tentativas). Espere alguns minutos", ret)
            104, 105, 106, 202, 203, 204, 207 -> throw CameraException(Failure.WRONG_LOGIN,
                if (password.isEmpty()) "A c\u00e2mera pediu uma senha. Toque em Ajustar e informe a senha dela"
                else "Usu\u00e1rio ou senha da c\u00e2mera incorretos", ret)
            else -> throw CameraException(Failure.REJECTED, "A c\u00e2mera recusou o acesso (c\u00f3digo $ret)", ret)
        }
        session = java.lang.Long.decode(reply.getString("SessionID")).toInt()
        loggedUser = user; loggedPassword = password
        aliveMs = (reply.optLong("AliveInterval", 20).coerceIn(5, 60) * 700)
        Thread(::keepAlive, "guarita-pulso").apply { isDaemon = true; start() }
    }
    private fun sessionText() = "0x%08X".format(session)

    // ---------- mensagens ----------
    @Synchronized private fun post(command: Int, body: ByteArray) { link.send(Frame(session, sequence++, command, body)) }
    private fun post(command: Int, body: JSONObject) {
        if (session != 0) body.put("SessionID", sessionText())
        post(command, body.toString().toByteArray() + byteArrayOf(10, 0))
    }
    private val locks = ConcurrentHashMap<Int, Any>()
    private fun ask(command: Int, body: JSONObject, waitMs: Long = 8000): JSONObject = synchronized(locks.computeIfAbsent(command) { Any() }) {
        val slot = LinkedBlockingQueue<JSONObject>()
        waiting[command + 1] = slot
        try {
            post(command, body)
            val limit = System.nanoTime() + waitMs * 1_000_000
            while (System.nanoTime() < limit) {
                slot.poll(200, TimeUnit.MILLISECONDS)?.let { return it }
                lost?.let { throw it }
                if (closed) throw CameraException(Failure.LOST, "Conex\u00e3o encerrada")
            }
            throw CameraException(Failure.TIMEOUT, "A c\u00e2mera demorou para responder")
        } finally { waiting.remove(command + 1) }
    }
    private fun JSONObject.checked(): JSONObject = also {
        val ret = optInt("Ret")
        if (ret != 100) throw CameraException(Failure.REJECTED, "A c\u00e2mera recusou o pedido (c\u00f3digo $ret)", ret)
    }
    private fun op(name: String, value: Any) = JSONObject().put("Name", name).put(name, value)

    private fun read() {
        try {
            while (!closed) {
                val f = link.receive(500) ?: continue
                when (f.command) {
                    1412 -> parser.feed(f.body) { onSample?.invoke(it) }
                    1426, 1423 -> playback?.put(f)
                    1504 -> json(f)?.let(::alarm)
                    1561 -> pictures.put(f.body)
                    else -> waiting[f.command]?.let { slot -> json(f)?.let(slot::add) }
                }
            }
        } catch (e: Exception) {
            if (closed) return
            val why = e as? CameraException ?: CameraException(Failure.LOST, "Conex\u00e3o perdida")
            lost = why; onLost?.invoke(why)
        }
    }
    private fun json(f: Frame) = runCatching { JSONObject(String(f.body).trim { it <= ' ' }) }.getOrNull()
    private fun keepAlive() {
        while (!closed && lost == null) {
            Thread.sleep(aliveMs)
            if (closed || lost != null) return
            runCatching { ask(1006, JSONObject().put("Name", "KeepAlive")) }
        }
    }

    // ---------- ao vivo ----------
    private fun monitor(action: String, quality: String) = op("OPMonitor", JSONObject().put("Action", action).put("Parameter",
        JSONObject().put("Channel", channel).put("CombinMode", "NONE").put("StreamType", quality).put("TransMode", "TCP")))
    fun startLive(high: Boolean) {
        stopLive()
        // A camera aceita uma reserva por conexao; depois dela, basta pedir o outro fluxo.
        lightName?.let { light -> val name = if (high) "Main" else light; post(1410, monitor("Start", name)); liveQuality = name; return }
        // O nome do fluxo leve muda conforme o firmware.
        val names = if (high) listOf("Main") else listOf("Extra1", "Extra", "Main")
        var error: CameraException? = null
        for (name in names) {
            try {
                ask(1413, monitor("Claim", name)).checked()
                post(1410, monitor("Start", name)); liveQuality = name; lightName = if (high) "Extra1" else name
                return
            } catch (e: CameraException) { if (e.failure != Failure.REJECTED) throw e; error = e }
        }
        throw error!!
    }
    fun stopLive() { liveQuality?.let { q -> liveQuality = null; runCatching { post(1410, monitor("Stop", q)) } } }

    // ---------- movimento ----------
    private fun ptz(command: String, preset: Int, step: Int) = post(1400, op("OPPTZControl", JSONObject().put("Command", command).put("Parameter",
        JSONObject().put("AUX", JSONObject().put("Number", 0).put("Status", "On")).put("Channel", channel).put("MenuOpts", "Enter")
            .put("POINT", JSONObject().put("bottom", 0).put("left", 0).put("right", 0).put("top", 0))
            .put("Pattern", "SetBegin").put("Preset", preset).put("Step", step).put("Tour", 0))))
    fun move(direction: Move, speed: Int = 4) = ptz(direction.wire, 65535, speed.coerceIn(1, 8))
    fun stopMoving(direction: Move) = ptz(direction.wire, -1, 0)
    fun goToPlace(number: Int) = ptz("GotoPreset", number, 0)

    // ---------- posicoes ----------
    private fun preset(command: String, id: Int, name: String? = null) { ask(1400, op("OPPTZControl", JSONObject().put("Command", command).put("Parameter",
        JSONObject().put("Channel", channel).put("Preset", id).apply { name?.let { put("PresetName", it) } }))).checked() }
    /** Posicoes que ja existem. A camera guarda as do iCSee e as deste app no mesmo lugar. */
    fun places(): List<Place> { val a = config("Uart.PTZPreset") as? JSONArray; val rows = a?.optJSONArray(channel) ?: return emptyList()
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.map { Place(it.optInt("Id"), it.optString("PresetName").trim()) }.sortedBy { it.id } }
    /** Grava o que a camera ve agora na posicao [id], por cima do que houver nela. */
    fun savePlace(id: Int, name: String? = null) { preset("SetPreset", id); name?.let { namePlace(id, it) } }
    fun namePlace(id: Int, name: String) = preset("SetPresetName", id, name)
    fun erasePlace(id: Int) { require(id != HOME); preset("ClearPreset", id) }

    // ---------- ajustes ----------
    private fun config(name: String): Any? = ask(1042, JSONObject().put("Name", name)).checked().opt(name)
    fun follow(): Follow = (config("Detect.DetectTrack") as JSONObject).let { Follow(it.optInt("Enable") == 1, it.optInt("ReturnTime"), it.optInt("Sensitivity")) }
    /** Muda so estes campos e confere lendo de volta. */
    fun setFollow(f: Follow): Follow {
        val now = config("Detect.DetectTrack") as JSONObject
        ask(1040, op("Detect.DetectTrack", now.put("Enable", if (f.on) 1 else 0).put("ReturnTime", f.backAfter).put("Sensitivity", f.sense))).checked()
        return follow().also { if (it != f) throw CameraException(Failure.REJECTED, "A c\u00e2mera n\u00e3o guardou o ajuste") }
    }

    // ---------- trocar a senha ----------
    /**
     * Define uma nova senha para o usuario atual na camera. Exige sessao ativa.
     * Devolve o codigo Ret (100 = aceito). Nao salva nada; quem chama deve conferir
     * reconectando com a senha nova antes de confiar.
     */
    fun setPassword(newPassword: String): Int {
        val body = op("ModifyPassword", JSONObject()
            .put("EncryptType", "MD5").put("UserName", loggedUser)
            .put("PassWord", passwordDigest(loggedPassword))
            .put("NewPassWord", passwordDigest(newPassword)))
        return ask(1040, body, 10_000).optInt("Ret", -1)
    }

    // ---------- falar ----------
    // Cada fala precisa de uma conexao so dela: com o ao vivo ja reservado a camera recusa (103), e um segundo
    // Start na mesma conexao e aceito mas nao toca nada. Enquanto fala, a camera desliga o proprio microfone.
    private fun talk(action: String) = op("OPTalk", JSONObject().put("Action", action).put("AudioFormat",
        JSONObject().put("BitRate", 128).put("EncodeType", "G711_ALAW").put("SampleBit", 16).put("SampleRate", 8000)))
    fun startTalking() { ask(1434, talk("Claim")).checked(); post(1430, talk("Start")) }
    /** Exatamente 320 bytes A-law (40 ms). */
    fun say(alaw: ByteArray) {
        require(alaw.size == 320)
        post(1432, byteArrayOf(0, 0, 1, 0xFA.toByte(), 0x0E, 2, 0x40, 1) + alaw)
    }
    fun stopTalking() { runCatching { post(1430, talk("Stop")) } }

    // ---------- foto na hora ----------
    /** JPEG do que a camera ve agora, sem passar pelo cartao (cerca de 0,3 s em casa). */
    fun picture(waitMs: Long = 4000): ByteArray = synchronized(pictures) {
        pictures.clear(); post(1560, op("OPSNAP", JSONObject().put("Channel", channel)))
        val all = java.io.ByteArrayOutputStream(); val limit = System.nanoTime() + waitMs * 1_000_000
        while (System.nanoTime() < limit) {
            lost?.let { throw it }; if (closed) throw CameraException(Failure.LOST, "Conex\u00e3o encerrada")
            val part = pictures.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (all.size() == 0 && part.firstOrNull() == '{'.code.toByte()) throw CameraException(Failure.REJECTED, "A c\u00e2mera n\u00e3o tirou a foto")
            all.write(part); val d = all.toByteArray()
            val from = (0 until d.size - 1).firstOrNull { d[it] == 0xFF.toByte() && d[it + 1] == 0xD8.toByte() } ?: continue
            val to = (d.size - 2 downTo maxOf(from, d.size - 64)).firstOrNull { d[it] == 0xFF.toByte() && d[it + 1] == 0xD9.toByte() } ?: continue
            return d.copyOfRange(from, to + 2)
        }
        throw CameraException(Failure.TIMEOUT, "A c\u00e2mera demorou para mandar a foto")
    }

    // ---------- alertas ----------
    fun watchAlerts() { ask(1500, JSONObject().put("Name", "")).checked() }
    private fun alarm(body: JSONObject) {
        val info = body.optJSONObject(body.optString("Name", "AlarmInfo")) ?: body.optJSONObject("AlarmInfo") ?: return
        if (info.optString("Status") != "Start") return
        val time = runCatching { LocalDateTime.parse(info.optString("StartTime"), STAMP) }.getOrElse { LocalDateTime.now() }
        onAlert?.invoke(Alert(info.optString("Event"), time))
    }

    // ---------- gravacoes ----------
    /** Todas as cenas gravadas do dia. */
    fun clips(day: LocalDate): List<Clip> = query(day, "*", "h264")
    /** So as cenas disparadas por movimento/pessoa. */
    fun events(day: LocalDate): List<Clip> = query(day, "MotionDetect", "h264")
    /** As fotos (JPEG) que a camera salvou no cartao, uma por deteccao. */
    fun snapshots(day: LocalDate): List<Clip> = query(day, "*", "jpg")

    /** Fotos tiradas de [from] em diante, no mesmo dia. */
    fun snapshotsSince(from: LocalDateTime): List<Clip> = query(from.toLocalDate(), "*", "jpg", from)
    /**
     * Gravacao seguida de [from] ate [to]: a camera grava sem parar, em arquivos emendados. Devolve os pedacos em
     * ordem, ja recortados no intervalo; [download] aceita um pedaco como se fosse um arquivo.
     */
    fun stretch(from: LocalDateTime, to: LocalDateTime): List<Clip> = synchronized(downloadLock) { cut(query(from.toLocalDate(), "*", "h264", from, to), from, to) } // no meio de um download ela nao responde a buscas
    /** O mesmo, a partir de uma lista ja carregada. */
    fun cut(all: List<Clip>, from: LocalDateTime, to: LocalDateTime): List<Clip> = all.filter { it.end > from && it.begin < to }.sortedBy { it.begin }
        .map { Clip(it.file, maxOf(it.begin, from), minOf(it.end, to), 0) }.filter { it.seconds > 0 }

    private fun query(day: LocalDate, event: String, type: String, since: LocalDateTime = day.atStartOfDay(), end: LocalDateTime = day.atTime(23, 59, 59)): List<Clip> {
        val found = LinkedHashMap<String, Clip>()
        var from = since
        for (page in 0 until 100) {
            val reply = ask(1440, op("OPFileQuery", JSONObject().put("BeginTime", from.format(STAMP)).put("EndTime", end.format(STAMP)).put("Channel", channel)
                .put("DriverTypeMask", "0x0000FFFF").put("Event", event).put("StreamType", "0x00000000").put("Type", type)), 20_000)
            val ret = reply.optInt("Ret")
            if (ret == 109 || ret == 119) break
            if (ret !in listOf(100, 110, 111)) reply.checked()
            val rows = reply.optJSONArray("OPFileQuery") ?: JSONArray()
            val items = (0 until rows.length()).mapNotNull { i -> runCatching {
                val r = rows.getJSONObject(i)
                Clip(r.getString("FileName"), LocalDateTime.parse(r.getString("BeginTime"), STAMP), LocalDateTime.parse(r.getString("EndTime"), STAMP),
                    java.lang.Long.decode(r.optString("FileLength", "0")) * 1024)
            }.getOrNull() }
            items.forEach { found[it.file] = it }
            val next = items.maxOfOrNull { it.begin }
            if (next == null || ret == 110 || (items.size < 64 && ret != 111) || next <= from) break
            from = next
        }
        return found.values.sortedByDescending { it.begin }
    }

    private fun play(clip: Clip, action: String) = op("OPPlayBack", JSONObject().put("Action", action)
        .put("StartTime", clip.begin.format(STAMP)).put("EndTime", clip.end.format(STAMP)).put("Parameter",
            JSONObject().put("PlayMode", "ByName").put("FileName", clip.file).put("StreamType", 0).put("Value", 0).put("TransMode", "TCP")))
    private val downloadLock = Any()
    private var claimed = false
    /**
     * Baixa um arquivo do cartao. [sink] recebe os bytes na ordem; devolva false para cancelar.
     * Um por vez em cada conexao. A camera aceita um unico Claim por conexao (os seguintes dao 103)
     * e nao responde ao DownloadStart: ja manda os dados.
     */
    fun download(clip: Clip, silenceMs: Long = 20_000, sink: (ByteArray) -> Boolean): Boolean = synchronized(downloadLock) {
        val queue = LinkedBlockingQueue<Frame>(256); playback = queue
        var bytes = 0L; var ended = false
        try {
            if (!claimed) { ask(1424, play(clip, "Claim")).checked(); claimed = true }
            post(1420, play(clip, "DownloadStart"))
            var quiet = 0
            while (true) {
                val f = queue.poll(500, TimeUnit.MILLISECONDS)
                if (f == null) {
                    lost?.let { throw it }
                    if (closed) throw CameraException(Failure.LOST, "Conex\u00e3o encerrada")
                    if (++quiet > silenceMs / 500) throw CameraException(Failure.TIMEOUT, "O v\u00eddeo parou de chegar")
                    continue
                }
                quiet = 0
                if (f.command == 1423 || f.body.isEmpty()) { ended = true; break }
                bytes += f.body.size
                if (!sink(f.body)) return false
                if (f.last) { ended = true; break }
            }
            if (bytes == 0L) throw CameraException(Failure.REJECTED, "A c\u00e2mera n\u00e3o enviou este arquivo")
            // Com outro download ao mesmo tempo a camera pula pedacos sem avisar; o tamanho denuncia.
            bytes >= clip.bytes - 1024
        } finally {
            runCatching { post(1420, play(clip, "DownloadStop")) }
            // Cancelado no meio: descarta o que ainda estava a caminho, senao vazaria para o proximo arquivo.
            if (!ended && !closed && lost == null) runCatching { while (queue.poll(400, TimeUnit.MILLISECONDS) != null) { /* descarta */ } }
            playback = null; queue.clear()
        }
    }

    override fun close() {
        if (closed) return
        stopLive()
        closed = true
        if (link.remote) runCatching { Thread.sleep(150) } // da tempo do "parar" chegar
        link.close()
    }
    companion object { const val HOME = 100; val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss") }
}
