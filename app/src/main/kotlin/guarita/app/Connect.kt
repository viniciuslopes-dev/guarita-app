package guarita.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import guarita.core.*

object Connect {
    private fun onWifi(c: Context): Boolean {
        val m = c.getSystemService(ConnectivityManager::class.java)
        val n = m.getNetworkCapabilities(m.activeNetwork ?: return false) ?: return false
        return n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || n.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
    fun search(c: Context, serial: String? = null): List<Found> {
        val lock = c.applicationContext.getSystemService(WifiManager::class.java).createMulticastLock("guarita")
        lock.acquire()
        return try { Discovery.search(if (serial == null) 3000 else 2500, serial) } finally { lock.release() }
    }
    /** Em casa vai direto; fora, pelo numero de serie. Bloqueia. */
    fun open(c: Context, cam: Saved, stage: (String) -> Unit = {}): Camera {
        var link: Link? = null
        if (onWifi(c)) {
            stage("Procurando na rede de casa")
            // Primeiro o endereco que funcionou da ultima vez; a busca na rede as vezes falha e o caminho remoto e bem mais lento.
            val memory = c.getSharedPreferences("rede", Context.MODE_PRIVATE)
            memory.getString(cam.id, null)?.let { known ->
                runCatching { Camera(TcpLink(known.substringBefore(':'), known.substringAfter(':').toInt(), 1200)) }.getOrNull()?.let { camera ->
                    try { stage("Entrando"); camera.login(cam.user, cam.password); return camera } catch (e: Exception) { camera.close(); memory.edit().remove(cam.id).apply() }
                }
            }
            if (cam.serial.isNotEmpty()) search(c, cam.serial).firstOrNull()?.let { f -> link = runCatching { TcpLink(f.host, f.port, 2500) }.getOrNull(); if (link != null) memory.edit().putString(cam.id, "${f.host}:${f.port}").apply() }
        }
        if (link == null && cam.host.isNotEmpty()) {
            val port = cam.host.substringAfter(':', "34567").toIntOrNull() ?: 34567
            link = try { TcpLink(cam.host.substringBefore(':'), port, 2500) } catch (e: CameraException) { if (cam.serial.isEmpty()) throw e else null }
        }
        val path = link ?: RemoteLink(cam.serial, onStage = stage)
        stage("Entrando")
        val camera = Camera(path)
        try { camera.login(cam.user, cam.password) } catch (e: Exception) { camera.close(); throw e }
        return camera
    }

    /**
     * Troca a senha da camera e confirma entrando com a nova. Bloqueia.
     * Passo 1: conecta com a senha atual de [cam] (vazia, no modo sem senha) e troca.
     * Passo 2: reconecta com a senha nova; se isso falhar, a troca nao "pegou".
     * So retorna sem erro quando a senha nova realmente funciona.
     */
    fun defineNewPassword(c: Context, cam: Saved, newPass: String, stage: (String) -> Unit = {}) {
        require(newPass.length in 1..31) { "senha invalida" }
        stage("Conectando \u00e0 c\u00e2mera")
        open(c, cam, stage).use { camera ->
            stage("Definindo a senha")
            val ret = camera.setPassword(newPass)
            if (ret != 100) throw CameraException(Failure.REJECTED, "A c\u00e2mera recusou trocar a senha (c\u00f3digo $ret)", ret)
        }
        Thread.sleep(800)
        stage("Confirmando a senha nova")
        try { open(c, cam.copy(password = newPass), stage).close() }
        catch (e: CameraException) {
            throw CameraException(e.failure, "A troca n\u00e3o foi aceita pela c\u00e2mera (a senha antiga ainda vale). Nada foi alterado no app.", e.code)
        }
    }
}
