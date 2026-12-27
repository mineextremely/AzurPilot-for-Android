package com.azurpilot.ghio.core.runtime

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.*
import org.junit.Test

class DroidspacesRuntimeTest {
    private class FakeRoot(
        private val startCode: Int = 0,
        private val modeOutput: String = "daemon",
        private val requirementsMet: Int = 1,
    ) : RootShell {
        val commands = java.util.Collections.synchronizedList(mutableListOf<String>())
        @Volatile var running = false
        override suspend fun exec(command: String): RootResult {
            commands += command
            return when {
                command == "id -u" -> RootResult(0, "0", "")
                command == "droidspaces mode" -> RootResult(0, modeOutput, "")
                command == "droidspaces check --json" -> RootResult(0, """{"root":1,"requirements_met":$requirementsMet}""", "")
                command.endsWith("'start'") -> { if (startCode == 0) running = true; RootResult(startCode, "started", "") }
                command.endsWith("'stop'") -> { running = false; RootResult(0, "stopped", "") }
                command.endsWith("'pid'") -> if (running) RootResult(0, "4242", "") else RootResult(1, "NONE", "")
                else -> RootResult(1, "", "unknown")
            }
        }
    }

    private fun launch(dir: File, health: URI = URI("http://127.0.0.1:1/healthz")): LaunchSpec {
        val rootfs = File(dir, "rootfs").apply { mkdirs() }
        val ds = DroidspacesLaunch(
            containerName = "azurpilot",
            rootfs = rootfs,
            init = "/opt/azurpilot/android-container-init.sh",
            hostname = "azurpilot",
            binds = listOf(DroidspacesBind("/tmp/a", "/opt/a")),
            environment = mapOf("AZURPILOT_ROOT" to "/opt/azurpilot", "AZURPILOT_ANDROID_TOKEN" to "secret"),
            envFile = File(dir, "ds.env"),
        )
        return LaunchSpec(listOf("unused"), dir, emptyMap(), health, File(dir, "runtime.log"), 1000, ds)
    }

    @Test fun `shell quote escapes single quotes`() {
        assertEquals("'a'\\''b'", DroidspacesRuntime.shellQuote("a'b"))
    }

    @Test fun `usable requires root and a responding binary`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val runtime = DroidspacesRuntime(scope, FakeRoot(), { true })
            assertTrue(runtime.isUsable())
            val absent = DroidspacesRuntime(scope, FakeRoot(), { false })
            assertFalse(absent.isUsable())
            val broken = DroidspacesRuntime(scope, FakeRoot(modeOutput = "broken"), { true })
            assertFalse(broken.isUsable())
        } finally { scope.cancel() }
    }

    @Test fun `usable requires droidspaces dependency probes to pass`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val missing = DroidspacesRuntime(scope, FakeRoot(requirementsMet = 0), { true })
            assertFalse(missing.isUsable())
        } finally { scope.cancel() }
    }

    @Test fun `dependency probe requires root and requirements_met to be one`() {
        assertTrue(DroidspacesRuntime.dependenciesSatisfied("""{"root":1,"requirements_met":1}"""))
        assertFalse(DroidspacesRuntime.dependenciesSatisfied("""{"root":1,"requirements_met":0}"""))
        assertFalse(DroidspacesRuntime.dependenciesSatisfied("""{"root":0,"requirements_met":1}"""))
        assertFalse(DroidspacesRuntime.dependenciesSatisfied("not json"))
    }

    @Test fun `start writes env file builds host-net command and stop tears container down`(): Unit = runBlocking {
        val dir = Files.createTempDirectory("ds-start").toFile()
        val root = FakeRoot()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/healthz") { it.sendResponseHeaders(200, -1); it.close() }
        server.start()
        try {
            val spec = launch(dir, URI("http://127.0.0.1:${server.address.port}/healthz"))
            val runtime = DroidspacesRuntime(scope, root, { true })
            try {
                runtime.start(spec)
                assertEquals(RuntimeState.Ready, runtime.state.value)
                val env = File(dir, "ds.env").readText()
                assertTrue(env.contains("AZURPILOT_ROOT=/opt/azurpilot"))
                val start = root.commands.first { it.endsWith("'start'") }
                assertTrue(start, start.contains("'--net=host'"))
                assertTrue(start, start.contains("'--reset'"))
                assertTrue(start, start.contains("'--bind=/tmp/a:/opt/a'"))
                assertTrue(start, start.contains("'--init=/opt/azurpilot/android-container-init.sh'"))
                runtime.stop()
                assertEquals(RuntimeState.Stopped, runtime.state.value)
                assertTrue(root.commands.any { it.endsWith("'stop'") })
            } finally { runtime.stop() }
        } finally { server.stop(0); scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun `failed container start retries three times then fails`(): Unit = runBlocking {
        val dir = Files.createTempDirectory("ds-fail").toFile()
        val root = FakeRoot(startCode = 1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/healthz") { it.sendResponseHeaders(200, -1); it.close() }
        server.start()
        try {
            val spec = launch(dir, URI("http://127.0.0.1:${server.address.port}/healthz"))
            val runtime = DroidspacesRuntime(scope, root, { true })
            var failed = false
            try { withTimeout(20_000) { runtime.start(spec) } } catch (_: Exception) { failed = true }
            assertTrue(failed)
            assertTrue(runtime.state.value is RuntimeState.Failed)
            assertEquals(3, root.commands.count { it.endsWith("'start'") })
        } finally { server.stop(0); scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun `auto mode falls back to proot when container start fails`(): Unit = runBlocking {
        val dir = Files.createTempDirectory("ds-fallback").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val proot = RecordingRuntime()
            val container = DroidspacesRuntime(scope, FakeRoot(startCode = 1), { true })
            val adaptive = AdaptiveRuntime(scope, proot, container) { RuntimeBackend.AUTO }
            adaptive.start(launch(dir))
            assertEquals(1, proot.started)
            assertEquals(RuntimeState.Ready, adaptive.state.value)
            adaptive.stop()
            assertEquals(1, proot.stopped)
            assertEquals(RuntimeState.Stopped, adaptive.state.value)
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun `forced droidspaces mode never falls back`(): Unit = runBlocking {
        val dir = Files.createTempDirectory("ds-forced").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val proot = RecordingRuntime()
            val container = DroidspacesRuntime(scope, FakeRoot(startCode = 1, modeOutput = "broken"), { true })
            val adaptive = AdaptiveRuntime(scope, proot, container) { RuntimeBackend.DROIDSPACES }
            var failed = false
            try { adaptive.start(launch(dir)) } catch (_: Exception) { failed = true }
            assertTrue(failed)
            assertEquals(0, proot.started)
        } finally { scope.cancel(); dir.deleteRecursively() }
    }
}

private class RecordingRuntime : RuntimePort {
    private val _state = MutableStateFlow<RuntimeState>(RuntimeState.Stopped)
    override val state: StateFlow<RuntimeState> = _state
    var started = 0
    var stopped = 0
    override suspend fun start(spec: LaunchSpec) { started++; _state.value = RuntimeState.Ready }
    override suspend fun stop() { stopped++; _state.value = RuntimeState.Stopped }
}
