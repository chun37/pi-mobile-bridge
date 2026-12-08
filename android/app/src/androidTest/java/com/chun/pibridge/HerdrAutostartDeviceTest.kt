package com.chun.pibridge

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in: adb-reversed, isolated SSH fixture only. Never saves profile changes. */
@RunWith(AndroidJUnit4::class)
class HerdrAutostartDeviceTest {
    @Test fun connectStartsIsolatedHerdrAndReconnectReusesIt() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val profileId = args.getString("profileId") ?: error("Pass an owned profileId")
        val port = args.getString("fixturePort")?.toInt() ?: error("Pass isolated fixturePort")
        require(port in 1024..65535)
        require(args.getString("isolatedHerdr") == "true") { "Explicit isolated fixture required" }
        val saved = Profiles(context).all().first { it.id == profileId }
        val profile = saved.copy(host = "127.0.0.1", port = port, addresses = emptyList(), autoSelect = false)
        val pem = Identity(context).privatePem()
        val proof = JSONArray()
        repeat(2) { attempt ->
            val client = BridgeClient()
            val start = SystemClock.elapsedRealtime()
            client.connect(profile, pem)
            val reader = launch(Dispatchers.IO) { runCatching { client.readLoop() } }
            try {
                val hello = client.request("hello", JSONObject().put("protocol", 1))
                assertEquals(1, hello.getInt("protocol"))
                assertEquals(BuildConfig.VERSION_NAME, hello.getString("relayVersion"))
                assertTrue(hello.getString("herdrVersion").isNotEmpty())
                val sessions = client.request("sessions.list").getJSONArray("sessions")
                for (i in 0 until sessions.length()) {
                    assertFalse("Only a new, isolated Herdr may be used", sessions.getJSONObject(i).optBoolean("bridge"))
                }
                proof.put(JSONObject().put("attempt", attempt)
                    .put("connectedMs", SystemClock.elapsedRealtime() - start)
                    .put("herdrVersion", hello.getString("herdrVersion"))
                    .put("relayVersion", hello.getString("relayVersion"))
                    .put("sessions", sessions.length()).put("messagesSent", 0))
            } finally {
                client.close()
                reader.cancelAndJoin()
            }
        }
        assertEquals(saved, Profiles(context).all().first { it.id == profileId })
        File(context.filesDir, "herdr-autostart-proof.json").writeText(proof.toString(2))
    }
}
