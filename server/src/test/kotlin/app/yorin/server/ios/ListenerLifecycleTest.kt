package app.yorin.server.ios

import app.yorin.server.ServerConfig
import app.yorin.server.YorinServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/** The listener's life on the phone: stop and start again, a dead listener replaced, the status call. */
class ListenerLifecycleTest {
    private val dir: File = Files.createTempDirectory("listener").toFile()
    private var server: YorinServer? = null

    @After
    fun tearDown() {
        server?.stopListener()
        dir.deleteRecursively()
    }

    private fun newServer() = YorinServer(ServerConfig(port = 0, dataDir = dir, engines = emptySet(), mdns = false)).start().also { server = it }

    private fun yorinJson(port: Int): JSONObject {
        val c = URL("http://127.0.0.1:$port/yorin.json").openConnection() as HttpURLConnection
        return JSONObject(c.inputStream.bufferedReader().readText())
    }

    @Test
    fun stopThenRebindListensAgainOnTheSamePort() {
        val s = newServer()
        val port = s.port
        assertTrue(s.isListening)
        s.stopListener()
        s.stopListener() // idempotent
        assertFalse(s.isListening)
        s.rebind()
        assertTrue(s.isListening)
        assertEquals(port, s.port)
        assertEquals(s.identity.serverId, yorinJson(s.port).getString("serverId"))
    }

    @Test
    fun rebindReplacesADeadListenerAndLeavesALiveOne() {
        val s = newServer()
        val port = s.port
        s.rebind()
        assertEquals(port, s.port)
        s.stopListener() // what a closed socket after an iOS suspension looks like
        assertFalse(s.isListening)
        assertTrue(s.rebind().isListening)
    }

    @Test
    fun theInfoNamesTheVersionAndRuntime() {
        val s = newServer()
        val info = yorinJson(s.port)
        assertNotNull(info.getString("version"))
        assertTrue(info.has("runtime"))
    }

    @Test
    fun statusWithoutAServerSaysNotRunning() {
        val result = JSONObject(IosServer.status("{}")).getJSONObject("result")
        assertFalse(result.getBoolean("running"))
        assertFalse(result.getBoolean("listening"))
        assertFalse(result.getBoolean("busy"))
    }
}
