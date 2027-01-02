package guarita.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import guarita.core.*
import java.time.format.DateTimeFormatter

fun alertText(kind: String) = when {
    kind.contains("Human", true) || kind.contains("Person", true) -> "Pessoa detectada"
    kind.contains("Motion", true) || kind.contains("Move", true) -> "Movimento detectado"
    kind.contains("Loss", true) -> "Imagem perdida"
    kind.contains("Blind", true) -> "C\u00e2mera coberta"
    else -> "Aviso da c\u00e2mera"
}

/** Fica ligado a camera e avisa na hora, sem servidor intermediario de notificacoes. */
class AlertService : Service() {
    private val threads = HashMap<String, Watcher>()
    private var wake: PowerManager.WakeLock? = null
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ligado", "Vigil\u00e2ncia ligada", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel("avisos", "Pessoa na c\u00e2mera", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel("outros", "Outros movimentos (sem som)", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, "ligado").setSmallIcon(R.drawable.aviso).setContentTitle("Guarita atenta").setContentText("Avisa quando aparecer pessoa").setContentIntent(open()).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(1, note)
        val wanted = Store(this).load().filter { it.alerts }
        if (wanted.isEmpty()) { stopSelf(); return START_NOT_STICKY }
        if (wake == null) wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "guarita:avisos").apply { @Suppress("WakelockTimeout") acquire() }
        (threads.keys - wanted.map { it.id }.toSet()).forEach { threads.remove(it)?.finish() }
        wanted.forEach { cam -> if (threads[cam.id]?.cam != cam) { threads.remove(cam.id)?.finish(); threads[cam.id] = Watcher(cam).also { it.start() } } }
        i?.getStringExtra("testar")?.let { threads[it]?.rehearse() }
        return START_STICKY
    }
    private fun open(cam: String? = null, at: String? = null, photo: String? = null) = PendingIntent.getActivity(this, "$cam$at".hashCode(), Intent(this, MainActivity::class.java).putExtra("camera", cam).putExtra("quando", at).putExtra("foto", photo), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private inner class Watcher(val cam: Saved) : Thread("guarita-avisos") {
        @Volatile private var running = true
        private var lastShown = 0L; private var lastLit = 0L; private var lastStay = 0L; private val loiter = Loiter(); private var told: java.time.LocalDateTime? = null
        @Volatile private var live: Camera? = null
        private val queued = java.util.concurrent.atomic.AtomicBoolean()
        private val judge = java.util.concurrent.Executors.newSingleThreadExecutor()
        fun finish() { running = false; judge.shutdownNow(); uploads.shutdownNow(); interrupt() }
        private val uploads = java.util.concurrent.Executors.newSingleThreadExecutor(); private val uploading = java.util.concurrent.atomic.AtomicBoolean(); private val pressing = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var nextCopy = 0L; private var askedAgain = 0L
        @Volatile private var nextLook = 0L; private var copied = true
        private fun taken() = !running || pressing.get() > 0 || keeping || Keeper.watching > 0 || Cloud.viewing.get() > 0
        /** Deixa as cenas ja conferidas para quando a tela de gravacoes abrir. */
        private fun catchUp(link: Camera) { nextLook = System.currentTimeMillis() + try { Snaps.catchUp(this@AlertService, cam.id, link, ::taken) } catch (e: InterruptedException) { 60_000L } catch (e: Throwable) { android.util.Log.w("Guarita", "conferencia", e); 5 * 60_000L } finally { if (pressing.get() == 0) Vision.release() } }
        /** Copia na nuvem. Aviso, conferencia de posicao, video ao vivo e tela de gravacoes tem prioridade sobre ela. */
        private fun backUp(link: Camera) { val c = this@AlertService
            val wait = try { Cloud.round(c, cam, link, ::taken) }
                catch (e: InterruptedException) { 60_000L } catch (e: Throwable) { android.util.Log.w("Guarita", "nuvem", e); Cloud.failed(c, e); val now = System.currentTimeMillis()
                    if (e is Cloud.NeedsUser && now - askedAgain > 24 * 3_600_000L) { askedAgain = now; post(cam.id.hashCode() + 8, "C\u00f3pia no Google Drive parada", "O Google pediu para autorizar de novo. Abra Ajustar e toque em Conectar.", "outros") }
                    10 * 60_000L }
                finally { if (pressing.get() == 0) Vision.release() }
            nextCopy = System.currentTimeMillis() + wait
        }
        override fun run() {
            var pause = 5_000L
            while (running) {
                var link: Camera? = null
                try {
                    link = Connect.open(this@AlertService, cam)
                    val down = java.util.concurrent.CountDownLatch(1)
                    link.onLost = { down.countDown() }; val l = link; live = l
                    // Uma conferencia na fila basta: ela olha todas as fotos desde o seu aviso, sem atrasar os proximos.
                    link.onAlert = { a -> val someone = alertText(a.kind) == "Pessoa detectada"; if (someone) { alarm = System.currentTimeMillis(); due = maxOf(due, alarm + back + 60_000) }
                        if (!(keeping && !someone) && queued.compareAndSet(false, true)) { pressing.incrementAndGet(); judge.execute { try { queued.set(false); runCatching { check(l, a) }; Vision.release() } finally { pressing.decrementAndGet(); nextCopy = minOf(nextCopy, System.currentTimeMillis() + 90_000) } } } }
                    link.watchAlerts(); pause = 5_000L; back = runCatching { l.follow().backAfter * 1000L }.getOrDefault(300_000L); due = System.currentTimeMillis() + 90_000; nextCopy = System.currentTimeMillis() + 20_000
                    while (!down.await(30, java.util.concurrent.TimeUnit.SECONDS)) { val t = System.currentTimeMillis(); val look = t >= nextLook; val copy = Cloud.isOn(this@AlertService, cam.id) && t >= nextCopy && !(look && copied) // as duas em fila: uma vez cada
                        if ((copy || look) && uploading.compareAndSet(false, true)) uploads.execute { try { copied = copy; if (copy) backUp(l) else catchUp(l) } finally { uploading.set(false) } }
                        if (due in 1..System.currentTimeMillis() && Keeper.watching == 0 && Keeper.isOn(this@AlertService, cam.id)) { due = 0; judge.execute { keep(l) } } }
                } catch (e: InterruptedException) { } catch (e: CameraException) {
                    // Insistir com senha errada bloquearia a conta na camera.
                    if (e.failure == Failure.WRONG_LOGIN || e.failure == Failure.LOCKED) { problem(e.message!!); running = false }
                } catch (e: Exception) { } finally { live = null; runCatching { link?.close() } }
                if (running) { runCatching { sleep(pause) }; pause = minOf(pause * 2, 300_000L) }
            }
        }
        @Volatile private var alarm = 0L; @Volatile private var due = 0L; @Volatile private var back = 300_000L; @Volatile private var keeping = false; private var told7 = 0L
        /** Com a rua calma, confere se a posicao principal ainda e a da foto. Uma pessoa na camera interrompe. */
        private fun keep(link: Camera) { val c = this@AlertService; val from = System.currentTimeMillis(); keeping = true
            try {
                val g = Keeper.peek(c, cam.id, link); val calm = g != null && Realign.fine(g)
                android.util.Log.i("Guarita", "vigia: $g deixada ${Keeper.parked(c, cam.id)}")
                // Olhar de tempos em tempos ensina a mesma vista em cada luz, do escuro ao dia claro.
                if (calm) { Keeper.park(c, cam.id, false); due = maxOf(due, from + 25 * 60_000L); return }
                // Virada de proposito pelo app: fica como a pessoa deixou.
                if (Keeper.parked(c, cam.id)) return
                val r = Keeper.realign(c, cam.id, link, search = Light.mayBeDark(java.time.LocalTime.now()).not()) { alarm > from || Keeper.watching > 0 || !running }
                if (r.end == Realign.End.FIXED) post(cam.id.hashCode() + 7, "Posi\u00e7\u00e3o principal corrigida", "${cam.name} tinha sa\u00eddo do lugar. As outras posi\u00e7\u00f5es podem precisar de Realinhar pelas fotos.", "outros")
                else if (r.end == Realign.End.LOST) { due = from + 3 * 3_600_000L
                    if (r.bright && from - told7 > 24 * 3_600_000L) { told7 = from; post(cam.id.hashCode() + 7, "Confira a posi\u00e7\u00e3o principal", "N\u00e3o reconheci a vista de ${cam.name}. Se mudou, defina a principal de novo.", "outros") } }
            } catch (e: Keeper.Interrupted) { due = maxOf(due, System.currentTimeMillis() + back + 60_000) } catch (e: InterruptedException) { } catch (e: Exception) { due = System.currentTimeMillis() + 600_000; android.util.Log.w("Guarita", "vigia", e) } finally { keeping = false }
        }
        private fun problem(text: String) = post(cam.id.hashCode() + 1, "Avisos parados: ${cam.name}", text)
        /** Confere nas fotos da camera se e mesmo gente antes de tocar o celular. */
        private fun check(link: Camera, a: Alert) {
            val recent = System.currentTimeMillis() - lastShown < 30_000
            // Pessoa ja avisada: so continua se a luz ainda nao acendeu para ela.
            if (recent && (System.currentTimeMillis() - lastLit < 60_000 || !Light.isOn(this@AlertService, cam.id) || !Light.mayBeDark(a.time.toLocalTime()))) return
            val hour = a.time.format(DateTimeFormatter.ofPattern("HH:mm:ss")); val day = a.time.format(DateTimeFormatter.ofPattern("dd/MM '\u00e0s' HH:mm:ss"))
            val title = alertText(a.kind)
            if (title == "Imagem perdida" || title == "C\u00e2mera coberta") { post(cam.id.hashCode() + 2, title, "${cam.name}, \u00e0s $hour"); return }
            // Tudo que demora comeca junto: modelo, cena da luz e busca da foto.
            val start = System.currentTimeMillis(); val c = this@AlertService
            Thread { runCatching { Vision.warm(c) } }.start()
            val lamp = if (Light.isOn(c, cam.id) && Light.mayBeDark(a.time.toLocalTime())) Light.Ready(c) else null
            val zoned = Areas.isOn(c, cam.id); if (zoned) Thread { runCatching { Areas.warm(c, cam.id) } }.start()
            var passer: Seen? = null; var where: String? = null; val calm = HashSet<java.time.LocalDateTime>()
            // So passou na calcada: nao avisa, mas continua olhando, porque a pessoa pode entrar.
            // Parado no portao so conta no escuro: de dia costuma ser alguem conversando ou de passagem.
            val zones = if (zoned) Areas.zones(c, cam.id) else emptyList(); var night: Boolean? = null; var stayed = false; var lit = false; var until = 0L; var checked = 0L
            fun staying(x: Seen, g: Areas.Result) { val now = System.currentTimeMillis()
                if (night == null) night = Light.dark(x.photo!!, x.at!!.toLocalTime()); if (night != true) return
                val long = loiter.see(now, g.feet, zones); if (loiter.watching(now)) until = minOf(now + 8_000, start + 180_000)
                if (!long || now - lastStay < 300_000) return
                lastStay = now; stayed = true; val kept = Snaps.keep(c, cam.id, x); person(kept, "Parado no port\u00e3o"); android.util.Log.i("Guarita", "parado no portao")
                if (lamp != null && !lit) { lit = lamp.fire(); if (lit) lastLit = now; Light.note(c, if (lit) "\u00daltima vez: $day, algu\u00e9m parado no port\u00e3o" else "\u00daltima vez: $day, o NovaDigital n\u00e3o respondeu") } }
            fun passing(x: Seen, live: Boolean = false): Boolean { if (!zoned) return false; val t = System.currentTimeMillis(); val g = Areas.judge(c, cam.id, x)
                android.util.Log.i("Guarita", "area: ${g.ground} ${g.name} angulo ${g.found} em ${System.currentTimeMillis() - t} ms")
                where = g.name; if (g.ground != Ground.CALM) return false; if (live) staying(x, g); x.at?.let(calm::add); if (passer == null) passer = Snaps.keep(c, cam.id, x); return true }
            val before = told; var best: Seen? = null; var failed: Exception? = null; var limit = start + 15_000; var warned = recent
            var votes = 0; var round = 0; var looks = 0; var top = 0f; val counted = HashSet<String>(); var maybe: Seen? = null; var animal = false
            // A foto do cartao pode sair borrada ou no escuro; por isso olha tambem o que a camera ve agora, varias vezes.
            while (System.currentTimeMillis() < maxOf(limit, until)) {
                try {
                    val live = runCatching { Snaps.now(c, link, java.time.LocalDateTime.now()) }.onFailure { if (it is InterruptedException) throw it; failed = it as? Exception }.getOrNull()
                    if (live != null) { looks++; if (live.kind == Kind.ANIMAL) animal = true; if (live.kind == Kind.PERSON) top = maxOf(top, live.verdict!!.score); if (live.kind == Kind.ANIMAL && best == null) best = live }
                    // Ao vivo sao muitas fotos, com mais chance de um cachorro enganar em uma: exige mais certeza.
                    val sure = live?.takeIf { it.kind == Kind.PERSON }?.verdict?.score ?: 0f
                    if (live != null) votes = if (sure >= LIGHT_SURE) votes + 1 else 0
                    var s = live?.takeIf { votes >= 2 || sure >= LIGHT_ALONE }
                    if (s == null && (round++ % 3 == 0 || live == null)) {
                        val card = Snaps.judge(c, link, link.snapshotsSince(a.time.minusSeconds(3)).filter { p -> p.begin !in calm && (before?.let { p.begin > it } ?: true) }.sortedBy { it.begin }, if (lamp != null) LIGHT_SURE else 0f)
                        if (card.photo != null) best = card; failed = null
                        if (card.kind == Kind.PERSON && counted.add(card.photo!!.name)) {
                            // Foto duvidosa (um cachorro passa de 0,50): espera a imagem ao vivo confirmar antes de tocar.
                            if (card.verdict!!.score >= LIGHT_SURE || looks == 0) s = card else if (maybe == null && !passing(card)) maybe = card
                        }
                    }
                    // Depois de confirmada, basta uma certeza menor para seguir quem esta no portao.
                    if (s == null && night == true && live != null && sure >= .60f && System.currentTimeMillis() - checked > 1500) { checked = System.currentTimeMillis(); val g = Areas.judge(c, cam.id, live); if (g.ground == Ground.CALM) staying(live, g) }
                    if (s != null && passing(s, s === live)) { s = null; best = best?.takeIf { it.kind != Kind.PERSON } }
                    if (s != null) {
                        if (!warned) { warned = true; lastShown = System.currentTimeMillis(); val kept = Snaps.keep(c, cam.id, s); told = kept.at; best = kept; person(kept, where?.let { "Pessoa em: $it" } ?: "Pessoa detectada"); limit = lastShown + 15_000 }
                        if (lamp == null || lit || !Light.dark(s.photo!!, s.at!!.toLocalTime())) break
                        if (s === live || s.verdict!!.score >= LIGHT_ALONE) {
                            lit = lamp.fire(); val took = (System.currentTimeMillis() - start) / 1000f; if (lit) lastLit = System.currentTimeMillis()
                            android.util.Log.i("Guarita", "luz: $lit em $took s")
                            Light.note(c, if (lit) "\u00daltima vez: $day, comando enviado %.1f s depois do aviso da c\u00e2mera".format(took) else "\u00daltima vez: $day, o NovaDigital n\u00e3o respondeu")
                            if (!lit) post(cam.id.hashCode() + 5, "A luz n\u00e3o acendeu", "O NovaDigital n\u00e3o respondeu. Abra Ajustar e toque em Testar luz.", "outros")
                            break
                        }
                    }
                    sleep(if (live == null) 1000 else 150)
                } catch (e: InterruptedException) { return } catch (e: Exception) { failed = e; runCatching { sleep(500) }.onFailure { return } }
            }
            // Ninguem confirmou, mas tambem nao havia bicho: na duvida, avisa.
            maybe?.let { m -> if (!warned && !animal) { warned = true; lastShown = System.currentTimeMillis(); told = m.at; best = m; person(m) } }
            android.util.Log.i("Guarita", "ao vivo: $looks fotos, pessoa ate $top, votos $votes")
            android.util.Log.i("Guarita", "aviso ${a.kind} $hour: ${best?.kind} ${best?.verdict?.score} $failed")
            val b = best
            when {
                warned || stayed -> {}
                passer != null -> passer!!.let { p -> post(cam.id.hashCode() + 6, "Passou: ${where ?: "\u00e1rea de passagem"}", "${cam.name}, \u00e0s $hour", "outros", p, p.at ?: a.time) }
                animal || b?.kind == Kind.ANIMAL -> {}
                // Sem foto para conferir: se a camera disse pessoa, melhor avisar a toa do que deixar passar.
                b == null && title == "Pessoa detectada" -> { lastShown = System.currentTimeMillis(); post(cam.id.hashCode(), title, "${cam.name}, \u00e0s $hour (sem foto)", at = a.time) }
                else -> post(cam.id.hashCode() + 3, "Movimento", "${cam.name}, \u00e0s $hour", "outros", b, b?.at ?: a.time)
            }
        }
        private fun person(b: Seen, start: String = "Pessoa detectada") = post("${cam.id}${b.at}".hashCode(), start, "${cam.name}, \u00e0s ${b.at!!.format(DateTimeFormatter.ofPattern("HH:mm:ss"))}. Toque para ver o v\u00eddeo", picture = b, at = b.at)
        /** Manda um aviso igual ao real, com a ultima pessoa que passou hoje. */
        fun rehearse() { judge.execute { runCatching {
            val link = live; val id = cam.id.hashCode() + 4
            if (link == null) { post(id, "Teste de aviso", "Ainda conectando em ${cam.name}. Tente de novo em instantes."); return@runCatching }
            val today = java.time.LocalDate.now(); val photos = link.snapshots(today)
            val s = link.events(today).sortedByDescending { it.begin }.take(40).firstNotNullOfOrNull { e -> Snaps.judge(this@AlertService, link, Snaps.of(photos, e)).takeIf { it.kind == Kind.PERSON } }
            Vision.release()
            if (s == null) post(id, "Teste de aviso", "Os avisos est\u00e3o funcionando. Ningu\u00e9m apareceu hoje ainda.") else person(s, "Teste: pessoa detectada")
        }.onFailure { android.util.Log.w("Guarita", "teste", it); runCatching { post(cam.id.hashCode() + 4, "Teste de aviso", "N\u00e3o consegui buscar a foto na c\u00e2mera. Tente de novo.") } } } }
        private fun post(id: Int, title: String, text: String, channel: String = "avisos", picture: Seen? = null, at: java.time.LocalDateTime? = null) {
            val n = Notification.Builder(this@AlertService, channel).setSmallIcon(R.drawable.aviso).setContentTitle(title).setContentText(text).setContentIntent(open(cam.id, at?.toString(), picture?.photo?.path)).setAutoCancel(true)
            picture?.let { runCatching { Snaps.closeUp(it) }.getOrNull() }?.let { b -> n.setLargeIcon(b); n.setStyle(Notification.BigPictureStyle().bigPicture(b)) }
            getSystemService(NotificationManager::class.java).notify(id, n.build())
        }
    }
    override fun onDestroy() { threads.values.forEach { it.finish() }; threads.clear(); wake?.release(); wake = null }
    companion object {
        /**
         * Para a luz exige mais certeza que para o aviso: a noite, um cachorro escuro sentado de costas chega a 0,79
         * de "pessoa", e gente de verdade passa de 0,80 em alguma foto da cena.
         */
        private const val LIGHT_SURE = .80f
        /** Acima disto uma foto basta; entre os dois limites, precisa de duas seguidas. */
        private const val LIGHT_ALONE = .86f
        fun sync(c: Context, all: List<Saved>) {
        val i = Intent(c, AlertService::class.java)
        if (all.any { it.alerts }) runCatching { c.startForegroundService(i) } else c.stopService(i)
    }
        fun rehearse(c: Context, cam: String) { c.startForegroundService(Intent(c, AlertService::class.java).putExtra("testar", cam)) }
    }
}

/** Religa a vigilancia depois de reiniciar o celular ou atualizar o app. */
class Restart : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = AlertService.sync(c, Store(c).load()) }
