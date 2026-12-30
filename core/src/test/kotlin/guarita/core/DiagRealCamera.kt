package guarita.core

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * Diagnosticos contra a camera real. So rodam quando a variavel de ambiente correspondente
 * esta definida, para nunca tocar a camera durante os testes normais.
 */
class DiagRealCamera {

    /** Login + ao vivo pela rede local. CAM_HOST=192.168.0.10 CAM_USER=... CAM_PASS=... (CAM_HD=1 para HD). */
    @Test fun aoVivo() {
        val host = System.getenv("CAM_HOST") ?: run { println("DIAG: sem CAM_HOST, pulando ao vivo"); return }
        val user = System.getenv("CAM_USER") ?: "guarita"
        val pass = System.getenv("CAM_PASS") ?: ""
        val high = System.getenv("CAM_HD") == "1"
        val video = AtomicInteger(); val audio = AtomicInteger(); var info = ""
        println("DIAG ligando em $host como '$user' (${if (high) "HD" else "leve"})")
        val cam = Camera(TcpLink(host))
        cam.onLost = { println("DIAG conexao perdida: ${it.failure} ${it.message}") }
        cam.onSample = { s ->
            when (s) {
                is VideoSample -> { if (video.getAndIncrement() == 0) info = "${s.codec} ${s.width}x${s.height} ${s.fps}fps" }
                is AudioSample -> audio.incrementAndGet()
            }
        }
        try {
            cam.login(user, pass); println("DIAG login OK")
            cam.startLive(high); println("DIAG ao vivo pedido; coletando 6s...")
            Thread.sleep(6000)
            println("DIAG RESULTADO: video=${video.get()} quadros ($info) | audio=${audio.get()} blocos")
            if (video.get() == 0) println("DIAG ATENCAO: nenhum quadro de video chegou")
        } catch (e: CameraException) {
            println("DIAG FALHOU: ${e.failure} - ${e.message} (codigo ${e.code})")
        } finally { cam.close() }
    }

    /** Resposta crua do login a distancia (P2P). CAM_SERIAL=... CAM_USER=... CAM_PASS=... */
    @Test fun loginRemoto() {
        val serial = System.getenv("CAM_SERIAL") ?: run { println("DIAG: sem CAM_SERIAL, pulando remoto"); return }
        val user = System.getenv("CAM_USER") ?: "admin"
        val pass = System.getenv("CAM_PASS") ?: ""
        println("DIAG remoto | usuario='$user'")
        val cam = Camera(RemoteLink(serial) { println("DIAG etapa: $it") })
        cam.onLost = { println("DIAG remoto perdido: ${it.failure} ${it.message}") }
        val video = AtomicInteger()
        cam.onSample = { if (it is VideoSample) video.incrementAndGet() }
        try {
            cam.login(user, pass); println("DIAG login remoto OK")
            cam.startLive(false); Thread.sleep(6000)
            println("DIAG REMOTO RESULTADO: video=${video.get()} quadros")
        } catch (e: CameraException) {
            println("DIAG remoto FALHOU: ${e.failure} - ${e.message} (codigo ${e.code})")
        } finally { cam.close() }
    }

    /** Posicoes da camera de verdade. Usa so a 6, se estiver vazia, e apaga no fim. CAM_HOST, CAM_USER, CAM_PASS e CAM_PLACES=1. */
    @Test fun posicoes() {
        val host = System.getenv("CAM_HOST") ?: return; if (System.getenv("CAM_PLACES") != "1") return
        Camera(TcpLink(host)).use { cam -> cam.login(System.getenv("CAM_USER") ?: "guarita", System.getenv("CAM_PASS") ?: "")
            val before = cam.places(); println("DIAG posicoes: $before"); println("DIAG seguir: ${cam.follow()}"); check(before.none { it.id == 6 })
            try { cam.savePlace(6, "Port\u00e3o e \u00e1rea"); println("DIAG criada: ${cam.places().find { it.id == 6 }}") } finally { cam.erasePlace(6) }
            println("DIAG igual ao inicio: ${cam.places() == before}") }
    }
}
