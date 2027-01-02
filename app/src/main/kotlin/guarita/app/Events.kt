package guarita.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import guarita.core.Backup
import guarita.core.Camera
import guarita.core.Clip
import guarita.core.CameraException
import guarita.core.Failure
import java.io.ByteArrayOutputStream
import java.io.File

/** Uma cena ja analisada: o que apareceu e a melhor foto. */
class Seen(val kind: Kind, val photo: File?, val verdict: Verdict?, val at: java.time.LocalDateTime? = null)

/** Prints da camera, guardados so neste celular. Tudo aqui bloqueia. */
object Snaps {
    private fun cached(context: Context, clip: Clip) = File(context.cacheDir, "snap2_${clip.file.replace(Regex("[^A-Za-z0-9.\\-]"), "_")}.jpg")
    private fun store(target: File, write: (File) -> Unit): File { val t = File(target.path + ".tmp"); write(t); t.renameTo(target); return target }

    /** Foto que a camera tirou na deteccao. */
    fun photo(context: Context, link: Camera, photo: Clip): File {
        val f = cached(context, photo); if (f.length() > 0) return f
        val buf = ByteArrayOutputStream()
        for (round in 0 until 3) { buf.reset(); if (link.download(photo, 6_000) { buf.write(it); buf.size() < 4_000_000 }) break }
        val d = buf.toByteArray()
        fun find(b: Int, range: IntProgression) = range.firstOrNull { d[it] == 0xFF.toByte() && d[it + 1] == b.toByte() }
        val from = find(0xD8, 0..d.size - 2); val to = find(0xD9, d.size - 2 downTo 0)
        if (from == null || to == null || to < from) throw CameraException(Failure.REJECTED, "Foto incompleta")
        return store(f) { it.writeBytes(d.copyOfRange(from, to + 2)) }
    }

    /** O que a camera ve neste instante. So guarda a foto quando ha pessoa ou animal. */
    fun now(context: Context, link: Camera, at: java.time.LocalDateTime): Seen {
        val d = link.picture(); val b = BitmapFactory.decodeByteArray(d, 0, d.size) ?: throw CameraException(Failure.REJECTED, "Foto incompleta")
        val v = Vision.see(context, b); if (v.kind == Kind.NOTHING) return Seen(v.kind, null, v, at)
        return Seen(v.kind, store(File(context.cacheDir, "snap2_agora.jpg")) { it.writeBytes(d) }, v, at)
    }
    private val STAMP = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
    /** Guarda a foto na hora que confirmou uma pessoa: serve ao aviso e a lista de gravacoes. */
    fun keep(context: Context, cam: String, s: Seen): Seen = s.photo?.takeIf { it.name == "snap2_agora.jpg" }?.let { p ->
        Seen(s.kind, p.copyTo(File(context.cacheDir, "visto_${cam.hashCode()}_${s.at!!.format(STAMP)}.jpg"), true), s.verdict, s.at) } ?: s
    /** Pessoa ja confirmada ao vivo durante esta cena, mesmo que as fotos do cartao tenham saido ruins. */
    fun witness(context: Context, cam: String, clip: Clip): Seen? {
        val start = "visto_${cam.hashCode()}_"; val range = clip.begin.format(STAMP)..clip.end.format(STAMP)
        val f = context.cacheDir.listFiles()?.filter { it.name.startsWith(start) && it.name.removePrefix(start).removeSuffix(".jpg") in range }?.minByOrNull { it.name } ?: return null
        val v = Vision.look(context, f); return if (v.kind == Kind.PERSON) Seen(v.kind, f, v, clip.begin) else null
    }

    /** Os avisos confirmaram uma pessoa durante esta cena? So olha os nomes das fotos guardadas. */
    fun seenPerson(context: Context, cam: String, clip: Clip): Boolean { val start = "visto_${cam.hashCode()}_"; val range = clip.begin.format(STAMP)..clip.end.format(STAMP)
        return context.cacheDir.list()?.any { it.startsWith(start) && it.removePrefix(start).removeSuffix(".jpg") in range } == true }

    /**
     * Procura pessoa nos quadros do proprio video, do comeco ate achar e do fim para tras: a cada 2 s nos primeiros 20 s,
     * onde costuma estar quem causou o movimento, e a cada 5 s depois. Nulo: ninguem. [step] e chamado a cada quadro.
     */
    fun personIn(context: Context, clip: Clip, mp4: File, step: () -> Unit): Backup.Presence? { val r = MediaMetadataRetriever(); val best = Best()
        try { r.setDataSource(mp4.path); val length = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0; var read = 0
            fun there(at: Long): Boolean { step(); val b = r.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return false; read++; return best.add(b, Vision.see(context, b)) == Kind.PERSON }
            val marks = generateSequence(0L) { it + if (it < 20_000) 2_000 else 5_000 }.takeWhile { it <= length }.toList()
            val first = marks.firstOrNull(::there); if (read > 0) keep(context, clip, best)
            if (first == null) return if (read == 0) Backup.Presence(0, length / 1000) else null // nao deu para olhar: na duvida, guarda
            val last = generateSequence(length) { it - if (length - it < 20_000) 2_000 else 5_000 }.takeWhile { it > first }.firstOrNull(::there) ?: first
            return Backup.Presence(first / 1000, last / 1000)
        } finally { r.release() } }

    /** O melhor quadro de uma cena: a primeira pessoa ou, sem pessoa, o animal mais certo. */
    private class Best { var frame: Bitmap? = null; var verdict = Verdict(Kind.NOTHING, 0f, null)
        fun add(b: Bitmap, v: Verdict): Kind { if (verdict.kind != Kind.PERSON && (v.kind == Kind.PERSON || (v.kind == Kind.ANIMAL && v.score > verdict.score))) { frame = b; verdict = v }; return v.kind } }
    private fun result(context: Context, clip: Clip) = File(context.cacheDir, "cena_" + cached(context, clip).name)
    private fun keep(context: Context, clip: Clip, best: Best): Seen { val f = result(context, clip)
        best.frame?.let { b -> store(f) { t -> t.outputStream().use { Bitmap.createScaledBitmap(b, 1280, 1280 * b.height / b.width, true).compress(Bitmap.CompressFormat.JPEG, 85, it) } } }
        Vision.note(context, f.name, best.verdict); return Seen(best.verdict.kind, f.takeIf { best.frame != null }, best.verdict, clip.begin) }
    /** Guarda o que as fotos mostraram: a camera so mantem as ultimas 500 ou pouco mais e apaga as antigas, as vezes no mesmo dia. */
    fun keep(context: Context, clip: Clip, s: Seen) { val v = s.verdict ?: return; if (clip.end > java.time.LocalDateTime.now().minusMinutes(2)) return
        val f = result(context, clip); if (v.kind != Kind.NOTHING) { val p = s.photo ?: return; store(f) { p.copyTo(it, true) } }; Vision.note(context, f.name, v) }
    /** O que ja se sabe desta cena, sem falar com a camera. */
    fun known(context: Context, clip: Clip): Seen? { val f = result(context, clip); val v = Vision.known(context, f.name) ?: return null
        return if (v.kind == Kind.NOTHING) Seen(v.kind, null, v, clip.begin) else if (f.length() > 0) Seen(v.kind, f, v, clip.begin) else null }
    /** Confere cenas pelo video, quando a foto ja saiu do cartao. Enquanto a IA olha uma cena, a seguinte ja vai baixando. */
    class Reel(private val context: Context, val link: Camera, private val on: () -> Boolean) : AutoCloseable {
        private val pool = java.util.concurrent.Executors.newSingleThreadExecutor(); private var ahead: Pair<String, java.util.concurrent.Future<File>>? = null
        @Volatile private var open = true
        private fun wanted() = open && on()
        /** So ate o primeiro minuto e meio da cena. */
        private fun fetch(clip: Clip): File { if (!wanted()) throw java.util.concurrent.CancellationException()
            val mp4 = File.createTempFile("inicio", ".mp4", context.cacheDir)
            try { ClipFile(File.createTempFile("inicio", ".bin", context.cacheDir)).use { f ->
                val whole = link.download(clip) { b -> f.add(b); wanted() && f.lengthUs < 90_000_000 }
                if (!wanted()) throw java.util.concurrent.CancellationException()
                if (!whole && f.lengthUs / 1_000_000 < minOf(clip.seconds, 90) * 6 / 10) throw CameraException(Failure.REJECTED, "V\u00eddeo incompleto")
                f.saveMp4(mp4, sound = false); return mp4 } } catch (e: Throwable) { mp4.delete(); throw e } }
        private fun drop() { val a = ahead ?: return; ahead = null; pool.execute { runCatching { a.second.get().delete() } } }
        /** O que aparece em [clip]. [next]: a proxima cena que sera pedida. */
        fun look(clip: Clip, next: Clip?): Seen { val t0 = System.nanoTime()
            val mine = ahead?.takeIf { it.first == clip.file }?.second.also { if (it != null) ahead = null else drop() } ?: pool.submit<File> { fetch(clip) }
            if (next != null) ahead = next.file to pool.submit<File> { fetch(next) }
            val mp4 = try { mine.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
            val t1 = System.nanoTime(); val r = MediaMetadataRetriever()
            try {
                r.setDataSource(mp4.path); val length = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0; val best = Best(); val views = ArrayList<IntArray>(); var read = 0
                for (at in generateSequence(0L) { it + if (it < 12_000) 4_000 else 8_000 }.takeWhile { it <= length }) {
                    if (!wanted()) throw java.util.concurrent.CancellationException()
                    val b = r.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue; read++
                    val v = view(b); if (views.any { same(it, v) }) continue; views += v
                    if (best.add(b, Vision.see(context, b)) == Kind.PERSON) break
                }
                if (read == 0) throw CameraException(Failure.REJECTED, "Sem imagem")
                return keep(context, clip, best).also { android.util.Log.i("Guarita", "cena ${clip.begin} pelo video: ${it.kind}, ${views.size} de $read quadros, esperou ${(t1 - t0) / 1_000_000} ms, olhou em ${(System.nanoTime() - t1) / 1_000_000} ms") }
            } finally { r.release(); mp4.delete() }
        }
        override fun close() { open = false; drop(); pool.shutdown() }
        /** A cena em 64x36 blocos de cinza: some o ruido, fica o que mudou de lugar. */
        private fun view(b: Bitmap): IntArray { val p = IntArray(256 * 144); Bitmap.createScaledBitmap(b, 256, 144, true).getPixels(p, 0, 256, 0, 0, 256, 144); val g = IntArray(64 * 36)
            for (y in 0 until 144) for (x in 0 until 256) { val c = p[y * 256 + x]; g[y / 4 * 64 + x / 4] += (c shr 16 and 255) + 2 * (c shr 8 and 255) + (c and 255) }
            for (i in g.indices) g[i] /= 64; return g }
        /** Nada mudou em lugar nenhum. O relogio, no alto a direita, nao conta. */
        private fun same(a: IntArray, b: IntArray) = a.indices.all { (it / 64 < 4 && it % 64 >= 44) || kotlin.math.abs(a[it] - b[it]) <= 6 }
    }
    private val missed = HashMap<String, Int>()
    /**
     * Confere aos poucos, com o app fechado, as cenas de hoje e dos dois dias anteriores, para a lista ja abrir pronta.
     * So na rede de casa, no Wi-Fi e carregando. [stop]: a camera ou o app precisaram da vez. Devolve em quantos ms voltar.
     */
    fun catchUp(context: Context, cam: String, link: Camera, stop: () -> Boolean): Long {
        if (link.remote || !Cloud.freeWifi(context) || !context.getSystemService(android.os.BatteryManager::class.java).isCharging) return 5 * 60_000L
        if (stop()) return 30_000L
        val t0 = System.currentTimeMillis(); val now = java.time.LocalDateTime.now(); var done = 0
        try { for (back in 0L..2L) { val day = now.toLocalDate().minusDays(back)
            val open = link.events(day).filter { it.end < now.minusMinutes(2) && it.seconds > 0 && (missed[it.file] ?: 0) < 2 && known(context, it) == null }.sortedByDescending { it.begin }; if (open.isEmpty()) continue
            val photos = link.snapshots(day); val (bare, easy) = open.partition { of(photos, it).isEmpty() }
            Reel(context, link) { !stop() }.use { reel -> for (c in easy + bare) {
                if (stop()) return 30_000L; if (System.currentTimeMillis() - t0 > 3 * 60_000L) return 5_000L
                try { val n = bare.indexOf(c); if (n >= 0) reel.look(c, bare.getOrNull(n + 1)) else keep(context, c, judge(context, link, of(photos, c))); done++ }
                catch (e: java.util.concurrent.CancellationException) { return 30_000L }
                catch (e: Exception) { if (e is CameraException && e.failure != Failure.REJECTED) throw e; missed[c.file] = (missed[c.file] ?: 0) + 1 }
            } }
        } } finally { if (done > 0) android.util.Log.i("Guarita", "conferencia: $done cenas em ${(System.currentTimeMillis() - t0) / 1000} s") }
        return 10 * 60_000L
    }

    private fun start(context: Context, clip: Clip) = File(context.cacheDir, "hora_${clip.begin.format(STAMP)}_" + cached(context, clip).name)
    /** A imagem de [opening], se ja estiver no celular. */
    fun ready(context: Context, clip: Clip): File? = start(context, clip).takeIf { it.length() > 0 }
    /** Imagem de quando a gravacao (ou o pedaco dela, com [Clip.begin] no meio) comeca: baixa so ate o primeiro quadro inteiro. */
    fun opening(context: Context, link: Camera, clip: Clip): File {
        val f = start(context, clip); if (f.length() > 0) return f; val t0 = System.nanoTime()
        val mp4 = File.createTempFile("inicio", ".mp4", context.cacheDir)
        try {
            ClipFile(File.createTempFile("inicio", ".bin", context.cacheDir)).use { part ->
                var got = 0
                link.download(clip, 8_000) { b -> part.add(b); got += b.size; (part.videoCount < 2 || (0 until part.count).none { part.item(it)!!.key }) && got < 3_000_000 }
                part.saveMp4(mp4, sound = false); android.util.Log.i("Guarita", "miniatura ${clip.begin}: ${got / 1024} KB em ${(System.nanoTime() - t0) / 1_000_000} ms")
            }
            val r = MediaMetadataRetriever()
            val frame = try { r.setDataSource(mp4.path); r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } finally { r.release() }
                ?: throw CameraException(Failure.REJECTED, "Sem imagem")
            return store(f) { t -> t.outputStream().use { Bitmap.createScaledBitmap(frame, 640, 640 * frame.height / frame.width, true).compress(Bitmap.CompressFormat.JPEG, 82, it) } }
        } finally { mp4.delete() }
    }

    /** Fotos tiradas durante uma cena. */
    fun of(photos: List<Clip>, clip: Clip) = photos.filter { it.begin >= clip.begin.minusSeconds(1) && it.begin <= clip.end }.sortedBy { it.begin }

    /** Analisa as fotos ate achar uma pessoa com certeza [sure]; sem pessoa, fica com o melhor animal. */
    fun judge(context: Context, link: Camera, photos: List<Clip>, sure: Float = 0f): Seen {
        var best: Seen? = null; var person: Seen? = null
        for (p in photos) {
            val f = photo(context, link, p); val v = Vision.look(context, f)
            if (v.kind == Kind.PERSON) { if (v.score > (person?.verdict?.score ?: 0f)) person = Seen(v.kind, f, v, p.begin); if (v.score >= sure) return person!!; continue }
            if (best == null || (v.kind == Kind.ANIMAL && v.score > (best.verdict?.score ?: 0f))) best = Seen(v.kind, f, v, p.begin)
        }
        return person ?: best ?: Seen(Kind.NOTHING, null, null)
    }

    /** Aproxima a foto de quem apareceu, em 16:9. */
    fun closeUp(seen: Seen): Bitmap? {
        val b = BitmapFactory.decodeFile((seen.photo ?: return null).path) ?: return null
        val box = seen.verdict?.box ?: return b
        val w = (maxOf(box.width() * b.width * 1.6f, box.height() * b.height * 1.3f * 16 / 9, b.width * .45f)).toInt().coerceAtMost(b.width)
        val h = (w * 9 / 16).coerceAtMost(b.height)
        val x = (box.centerX() * b.width - w / 2).toInt().coerceIn(0, b.width - w); val y = (box.centerY() * b.height - h / 2).toInt().coerceIn(0, b.height - h)
        return Bitmap.createBitmap(b, x, y, w, h)
    }

    /** Apaga prints com mais de 15 dias. */
    fun tidy(context: Context) { context.deleteSharedPreferences("visao1"); val old = System.currentTimeMillis() - 15 * 86_400_000L; context.cacheDir.listFiles()?.filter { it.lastModified() < old || it.name.startsWith("inicio") || it.name.startsWith("clipe") || (it.name.startsWith("nuvem") && it.lastModified() < System.currentTimeMillis() - 3_600_000) }?.forEach { it.delete() } }
}
