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
    fun personIn(context: Context, mp4: File, step: () -> Unit): Backup.Presence? { val r = MediaMetadataRetriever()
        try { r.setDataSource(mp4.path); val length = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0; var read = 0
            fun there(at: Long): Boolean { step(); val b = r.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return false; read++; return Vision.see(context, b).kind == Kind.PERSON }
            val marks = generateSequence(0L) { it + if (it < 20_000) 2_000 else 5_000 }.takeWhile { it <= length }.toList()
            val first = marks.firstOrNull(::there) ?: return if (read == 0) Backup.Presence(0, length / 1000) else null // nao deu para olhar: na duvida, guarda
            val last = generateSequence(length) { it - if (length - it < 20_000) 2_000 else 5_000 }.takeWhile { it > first }.firstOrNull(::there) ?: first
            return Backup.Presence(first / 1000, last / 1000)
        } finally { r.release() } }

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
