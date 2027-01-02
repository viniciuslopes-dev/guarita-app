package guarita.app

import android.accounts.Account
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.android.gms.auth.api.identity.*
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import guarita.core.*
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Copia dos trechos com movimento no Google Drive do dono. Tudo aqui bloqueia, menos as preferencias. */
object Cloud {
    /** Precisa que a pessoa escolha a conta ou autorize na tela do Google. */
    class NeedsUser(val ask: android.app.PendingIntent?) : Exception("Autorize o Google Drive")
    /** Telas de gravacoes abertas: elas baixam por outra conexao, e a camera nao aguenta dois downloads juntos. */
    val viewing = java.util.concurrent.atomic.AtomicInteger()
    val SIZES = listOf(2, 5, 10)
    private val scopes = listOf(Scope("https://www.googleapis.com/auth/drive.file")) // so os arquivos criados pelo app
    private fun prefs(c: Context) = c.getSharedPreferences("nuvem", Context.MODE_PRIVATE)
    fun isOn(c: Context, cam: String) = prefs(c).getBoolean("on$cam", false)
    fun set(c: Context, cam: String, on: Boolean) = prefs(c).edit().putBoolean("on$cam", on).apply()
    fun limit(c: Context) = prefs(c).getInt("limite", 10)
    fun setLimit(c: Context, gb: Int) = prefs(c).edit().putInt("limite", gb).apply()
    /** Guardar so os trechos em que aparece pessoa (o normal) ou todo movimento. */
    fun onlyPeople(c: Context) = prefs(c).getBoolean("sopessoas", true)
    fun setOnlyPeople(c: Context, on: Boolean) = prefs(c).edit().putBoolean("sopessoas", on).apply()
    fun email(c: Context) = prefs(c).getString("conta", null)
    fun used(c: Context) = prefs(c).getLong("usado", 0)
    fun oldest(c: Context): LocalDateTime? = prefs(c).getString("antigo", null)?.let(LocalDateTime::parse)
    fun note(c: Context) = prefs(c).getString("nota", null)
    private fun note(c: Context, text: String?) = prefs(c).edit().putString("nota", text).apply()
    /** Identifica a camera sem mandar o numero de serie dela para fora. */
    fun tag(cam: Saved) = java.security.MessageDigest.getInstance("SHA-256").digest("guarita ${cam.serial.ifEmpty { cam.host }}".toByteArray()).take(6).joinToString("") { "%02x".format(it) }

    private fun request(c: Context) = AuthorizationRequest.builder().setRequestedScopes(scopes).apply { email(c)?.let { setAccount(Account(it, "com.google")) } }.build()
    private fun token(c: Context): String {
        val r = Tasks.await(Identity.getAuthorizationClient(c).authorize(request(c)), 40, TimeUnit.SECONDS)
        if (r.hasResolution()) throw NeedsUser(r.pendingIntent)
        return r.accessToken ?: throw NeedsUser(null)
    }
    /** Executa com um acesso valido; se o Google disser que venceu, pede outro uma vez. */
    fun <T> drive(c: Context, work: (Drive) -> T): T { val t = token(c)
        return try { work(Drive(t)) } catch (e: Drive.Refused) { if (e.code != 401) throw e
            Tasks.await(Identity.getAuthorizationClient(c).clearToken(ClearTokenRequest.builder().setToken(t).build()), 20, TimeUnit.SECONDS); work(Drive(token(c))) } }
    /** Confirma o acesso e guarda qual conta foi escolhida. */
    fun connect(c: Context) { val a = drive(c) { it.account() }; prefs(c).edit().putString("conta", a.email.ifEmpty { null }).apply(); note(c, null) }
    fun leave(c: Context) { email(c)?.let { m -> runCatching { Tasks.await(Identity.getAuthorizationClient(c).revokeAccess(RevokeAccessRequest.builder().setAccount(Account(m, "com.google")).setScopes(scopes).build()), 20, TimeUnit.SECONDS) } }
        val e = prefs(c).edit(); prefs(c).all.keys.filter { it.startsWith("on") || it in listOf("conta", "usado", "antigo", "nota", "enviados", "sempessoa", "compessoa", "presenca") }.forEach { e.remove(it) }; e.apply() }
    fun copies(c: Context, cam: Saved): List<Copy> = drive(c) { it.copies() }.filter { it.cam == tag(cam) }

    fun explain(e: Throwable): String = when {
        e is NeedsUser -> "O Google pediu para autorizar de novo."
        e is Drive.Refused && e.reason == "storageQuotaExceeded" -> "Seu Google Drive est\u00e1 cheio."
        e is Drive.Refused && e.reason == "accessNotConfigured" -> "O Google Drive ainda n\u00e3o foi ativado no projeto do app."
        e is java.util.concurrent.ExecutionException && (e.cause as? com.google.android.gms.common.api.ApiException)?.statusCode == 10 -> "O Google ainda n\u00e3o reconhece este app. Falta o cadastro no Google Cloud."
        e is Drive.Refused -> "O Google Drive recusou (${e.code} ${e.reason})."
        e is CameraException -> e.message!!
        else -> "Sem resposta do Google Drive agora."
    }
    /** So no Wi-Fi sem limite de dados. */
    internal fun freeWifi(c: Context): Boolean { val m = c.getSystemService(ConnectivityManager::class.java); val n = m.getNetworkCapabilities(m.activeNetwork ?: return false) ?: return false
        return n.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) && n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
    private val HOUR = DateTimeFormatter.ofPattern("dd/MM '\u00e0s' HH:mm")
    private val FILE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss")
    /** A camera ou o app precisaram da vez. */
    private class Halt : Exception()
    private val tries = HashMap<String, Int>()
    private val tight = HashMap<String, Long>() // videos que sairam maiores que o lugar disponivel

    /**
     * Uma rodada: ve o que falta, abre espaco e envia, do mais novo para o mais antigo. Usa a conexao dos avisos.
     * [stop] interrompe na hora o que envolve a camera. Devolve em quantos ms voltar.
     */
    fun round(c: Context, cam: Saved, link: Camera, stop: () -> Boolean): Long {
        if (link.remote || !freeWifi(c)) { android.util.Log.i("Guarita", "nuvem: espera o Wi-Fi de casa, remoto=${link.remote}"); return 5 * 60_000L }
        if (stop()) { android.util.Log.i("Guarita", "nuvem: camera em uso, espera"); return 30_000L }
        val tag = tag(cam); val now = LocalDateTime.now(); val p = prefs(c)
        return try { drive(c) { d ->
            var kept = d.copies(); val account = d.account(); val cap = Backup.room(limit(c) * Backup.GB, kept.sumOf { it.bytes }, account.free)
            fun remember() { p.edit().putLong("usado", kept.sumOf { it.bytes }).putString("antigo", kept.lastOrNull()?.begin?.toString()).apply() }
            // Enviados ficam anotados: se a pessoa apagar um video no Drive, ele nao volta.
            val floor = Backup.key("", now.minusDays(30)).trim(); fun known(name: String) = p.getStringSet(name, emptySet())!!.filter { it.substringAfter(' ') >= floor }.toHashSet()
            val sent = known("enviados"); val empty = known("sempessoa"); val people = onlyPeople(c)
            val waiting = ArrayList<Clip>()
            for (back in 0L..14L) { if (stop()) return@drive 30_000L; val day = link.events(LocalDate.now().minusDays(back)); if (day.isEmpty() && back > 1) break; waiting += day }
            // Espera a folga depois do movimento existir no cartao.
            val open = waiting.filter { it.end < now.minusSeconds(Backup.AFTER + 15) && it.seconds > 0 && Backup.key(tag, it.begin) !in sent && !Backup.covered(kept, tag, it) }.sortedByDescending { it.begin }
            val plan = Backup.plan(kept, tag, open.filter { !(people && Backup.key(tag, it.begin) in empty) }, cap) { if (people) (it.seconds + Backup.BEFORE + Backup.AFTER) * Backup.RATE else it.bytes }
            // Aqui so sai o que passou do limite. Lugar para video novo se abre depois que ele subiu: o recorte ainda pode nao ter pessoa.
            val over = Backup.plan(kept, tag, emptyList(), cap).drop
            for (x in over) { d.drop(x.id); kept = kept - x }
            remember()
            android.util.Log.i("Guarita", "nuvem: ${kept.size} no Drive, ${plan.send.size} para conferir ou enviar, ${over.size} apagados, limite ${cap / 1_000_000} MB")
            if (plan.send.isEmpty()) { note(c, if (cap < 200_000_000L) "Pouco espa\u00e7o livre no Google Drive." else null); return@drive 5 * 60_000L }
            val home = d.folder(); var pending = false; val start = System.currentTimeMillis()
            fun off() = stop() || !isOn(c, cam.id)
            /** Baixa [parts] e monta o video. Falso: veio com falhas, fica para outra rodada. Nulo: interrompido. */
            fun fetch(parts: List<Clip>, key: String, expected: Long, mp4: File): Boolean? = ClipFile(File.createTempFile("nuvem", ".bin", c.cacheDir)).use { f ->
                val whole = try { parts.all { x -> link.download(x) { b -> f.add(b); !off() } } && f.lengthUs / 1_000_000 >= expected * 8 / 10 } catch (e: CameraException) { if (e.failure != Failure.REJECTED) throw e; false }
                if (off()) return@use null
                val n = (tries[key] ?: 0) + 1; tries[key] = n
                if (!whole && n < 3) { pending = true; return@use false } // na terceira vez aceita o que houver
                if (f.videoCount > 0) f.saveMp4(mp4); tries.remove(key); true }
            fun <T> temp(work: (File) -> T): T { val t = File.createTempFile("nuvem", ".mp4", c.cacheDir); return try { work(t) } finally { t.delete() } }
            fun keep(name: String, all: Set<String>) = p.edit().putStringSet(name, HashSet(all)).apply()
            // "chave|primeiro|ultimo": segundos em que a pessoa aparece no recorte.
            val sure = known("presenca")
            /** Quando ha pessoa nesta cena; nulo se nao ha, ou se ainda nao deu para saber. */
            fun person(clip: Clip): Backup.Presence? { val key = Backup.key(tag, clip.begin)
                sure.firstOrNull { it.startsWith("$key|") }?.split('|')?.let { return Backup.Presence(it[1].toLong(), it[2].toLong()) }; if (key in empty) return null
                return temp { mp4 -> if (!(fetch(listOf(clip), key, 0, mp4) ?: throw Halt())) return@temp null
                    val told = Snaps.seenPerson(c, cam.id, clip)
                    val x = (if (mp4.length() == 0L) null else Snaps.personIn(c, clip, mp4) { if (off()) throw Halt() }) ?: if (told) Backup.Presence(0, clip.seconds) else null
                    android.util.Log.i("Guarita", "nuvem: ${clip.begin} de ${clip.seconds} s, " + if (x == null) "sem pessoa" else "pessoa de ${x.first} a ${x.last} s")
                    if (x != null) { sure += "$key|${x.first}|${x.last}"; keep("presenca", sure) } else { empty += key; keep("sempessoa", empty) }; x } }
            for (clip in plan.send) {
                if (off() || !freeWifi(c)) return@drive 30_000L
                // Refaz as contas de tempos em tempos: chegou coisa nova e os dispensados abriram espaco.
                if (System.currentTimeMillis() - start > 5 * 60_000L) return@drive 1_000L
                if (Backup.key(tag, clip.begin) in sent) continue // ja foi junto com outra cena
                val scene = if (people) Backup.scene(clip, person(clip) ?: continue, open.filter { it.begin < clip.begin && Backup.key(tag, it.begin) !in sent }, ::person)
                else Backup.Scene(clip.begin, clip.end, listOf(clip))
                val parts = if (people) link.stretch(scene.from, scene.to).ifEmpty { scene.clips.reversed() } else scene.clips
                val key = Backup.key(tag, clip.begin); val length = parts.sumOf { it.seconds }
                if (Backup.makeRoom(kept, parts[0].begin, maxOf(length * Backup.RATE, tight[key] ?: 0), cap) == null) { android.util.Log.i("Guarita", "nuvem: sem lugar para ${clip.begin}"); return@drive 5 * 60_000L }
                val ok = temp { mp4 -> val r = fetch(parts, "$key cena", length, mp4) ?: return@temp null
                    if (r && mp4.length() > 0) { val leave = Backup.makeRoom(kept, parts[0].begin, mp4.length(), cap) ?: run { tight[key] = mp4.length(); return@temp false }
                        val x = d.send(mp4, home, "${parts[0].begin.format(FILE)} ${cam.name}.mp4", tag, parts[0].begin, length, people || Snaps.seenPerson(c, cam.id, clip), scene.clips.last().begin, clip.end)
                        for (o in leave) { d.drop(o.id); kept = kept - o; android.util.Log.i("Guarita", "nuvem: apagado ${o.begin} para abrir lugar") }
                        kept = (kept + x).sortedByDescending { it.begin }; android.util.Log.i("Guarita", "nuvem: enviado ${x.begin}, $length s, ${scene.clips.size} cenas, ${x.bytes / 1024} KB")
                        p.edit().putString("nota", "\u00daltimo envio em ${LocalDateTime.now().format(HOUR)}").apply() }
                    r } ?: return@drive 30_000L
                if (ok) { scene.clips.forEach { sent += Backup.key(tag, it.begin) }; keep("enviados", sent); remember() }
            }
            if (pending) 60_000L else 5_000L
        } } catch (e: Halt) { 30_000L }
    }
    fun failed(c: Context, e: Throwable) = note(c, explain(e))
}
