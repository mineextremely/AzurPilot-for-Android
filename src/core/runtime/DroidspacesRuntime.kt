package com.azurpilot.ghio.core.runtime

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import timber.log.Timber

/** 运行时后端选择；auto 在 Droidspaces 实际可用时优先使用真容器。 / Runtime backend; auto prefers Droidspaces when it is actually usable. */
enum class RuntimeBackend(val id: String) {
    AUTO("auto"), PROOT("proot"), DROIDSPACES("droidspaces");

    companion object {
        fun from(raw: String?): RuntimeBackend = entries.firstOrNull { it.id == raw?.trim()?.lowercase() } ?: AUTO
    }
}

/** Droidspaces 自定义绑定：源在宿主，目标在容器内。 / Droidspaces custom bind: host source, guest destination. */
data class DroidspacesBind(val source: String, val target: String, val readOnly: Boolean = false) {
    init {
        require(source.startsWith("/")) { "Bind source must be absolute: $source" }
        require(target.startsWith("/")) { "Bind target must be absolute: $target" }
    }
    fun spec(): String = "$source:$target" + if (readOnly) ":ro" else ""
}

/** Droidspaces 容器启动材料。 / Launch materials for the Droidspaces container backend. */
data class DroidspacesLaunch(
    val containerName: String,
    val rootfs: File,
    val init: String,
    val hostname: String,
    val binds: List<DroidspacesBind>,
    val environment: Map<String, String>,
    val envFile: File,
) {
    init {
        require(containerName.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}"))) { "Invalid container name: $containerName" }
        require(init.startsWith("/")) { "Init must be an absolute guest path: $init" }
        require(rootfs.isDirectory) { "Runtime is not installed: $rootfs" }
        require(envFile.isAbsolute) { "Environment file must be absolute: $envFile" }
    }
    override fun toString() = "DroidspacesLaunch(name=$containerName, binds=${binds.size})"
}

data class RootResult(val code: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = code == 0
    val output: String get() = listOf(stdout, stderr).filter { it.isNotBlank() }.joinToString("\n")
}

/** 以 root 身份执行一条 shell 命令；测试可注入假实现。 / Runs one shell command as root; tests inject a fake. */
fun interface RootShell {
    suspend fun exec(command: String): RootResult
}

object LibsuRootShell : RootShell {
    override suspend fun exec(command: String): RootResult = withContext(Dispatchers.IO) {
        val result = com.topjohnwu.superuser.Shell.cmd(command).exec()
        RootResult(result.code, result.out.joinToString("\n"), result.err.joinToString("\n"))
    }
}

/** 通过 root 守护进程托管 Droidspaces 容器；就绪仍以 HTTP 健康检查为准。 */
class DroidspacesRuntime(
    private val scope: CoroutineScope,
    private val root: RootShell = LibsuRootShell,
    private val binaryPresent: () -> Boolean = { DROIDSPACES_CANDIDATES.any { File(it).exists() } },
) : RuntimePort {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<RuntimeState>(RuntimeState.Stopped)
    override val state: StateFlow<RuntimeState> = _state.asStateFlow()
    private var supervisor: Job? = null

    /**
     * 是否允许启用容器后端：droidspaces 存在、已拿到 root，且 `droidspaces check --json`
     * 判定必需内核依赖（命名空间、pivot_root、procfs/sysfs、seccomp 等）全部满足。
     * 首次调用可能触发 su 授权；任何一项不满足时 auto 模式都会回退 PRoot。
     */
    @Volatile var report = buildJsonObject { put("status", "unchecked") }
        private set

    suspend fun isUsable() = probe()["status"] == JsonPrimitive("ready")

    private val probeLock = Mutex()
    suspend fun probe(): JsonObject = probeLock.withLock {
        val data = mutableMapOf<String, JsonElement>()
        var status = "failed"
        try {
            if (!binaryPresent()) status = "missing"
            else {
                val identity = root.exec("id -u")
                if (!identity.ok || identity.stdout.trim() != "0") status = "denied"
                else {
                    data["authorized"] = JsonPrimitive(true)
                    val check = root.exec("$BINARY check --json")
                    val flags = parseCheck(check.stdout)
                    if (flags != null) {
                        for (key in listOf("version", "requirements_met", "root", "kernel_version", "pid_ns", "mnt_ns", "uts_ns", "ipc_ns", "pivot_root", "procfs", "sysfs", "seccomp", "cgroup2", "user_ns", "overlayfs")) {
                            (flags[key] as? JsonPrimitive)?.let { data[key] = it }
                        }
                        if (dependenciesSatisfied(check.stdout) && check.ok) {
                            val mode = root.exec("$BINARY mode")
                            val name = mode.stdout.trim().lowercase()
                            if (mode.ok && name in listOf("daemon", "direct")) {
                                data["mode"] = JsonPrimitive(name)
                                status = "ready"
                            }
                        } else if (data["requirements_met"] == JsonPrimitive(0)) status = "unsupported"
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { status = "failed" }
        JsonObject(data + ("status" to JsonPrimitive(status))).also { report = it }
    }

    override suspend fun start(spec: LaunchSpec) {
        val launch = requireNotNull(spec.droidspaces) { "Droidspaces launch parameters are missing" }
        mutex.withLock {
            if (supervisor?.isActive == true) return@withLock
            require(spec.directory.isDirectory) { "Runtime is not installed" }
            _state.value = RuntimeState.Starting(0)
            supervisor = scope.launch(Dispatchers.IO) { supervise(spec, launch) }
        }
        when (val result = state.first { it is RuntimeState.Ready || it is RuntimeState.Failed || it is RuntimeState.Stopped }) {
            is RuntimeState.Failed -> error(result.reason)
            RuntimeState.Stopped -> error("Runtime startup was stopped")
            else -> Unit
        }
    }

    override suspend fun stop() = mutex.withLock {
        val job = supervisor
        supervisor = null
        job?.cancelAndJoin()
        _state.value = RuntimeState.Stopped
    }

    private suspend fun supervise(spec: LaunchSpec, launch: DroidspacesLaunch) {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            _state.value = RuntimeState.Starting(failures)
            var wasReady = false
            var readyAt = 0L
            var launched = false
            try {
                writeEnvironment(launch)
                // 上一次 AP 进程退出后容器可能仍在运行；先停掉，用当前环境重建。
                runCatching { root.exec(stopCommand(launch)) }
                val started = root.exec(startCommand(launch))
                val startedOk = started.ok
                if (startedOk) launched = true
                appendLog(spec, "droidspaces start: exit=${started.code} container=${launch.containerName}\n${started.output}\n")
                currentCoroutineContext().ensureActive()
                check(startedOk) { "droidspaces start failed with exit ${started.code}" }
                awaitHealth(spec, launch)
                _state.value = RuntimeState.Ready
                wasReady = true
                readyAt = System.currentTimeMillis()
                while (currentCoroutineContext().isActive && containerRunning(launch)) delay(POLL_INTERVAL_MS)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 具体原因只写入 runtime.log，由宿主快照给出通用失败原因。
            } finally {
                if (launched) {
                    withContext(NonCancellable) {
                        runCatching { root.exec(stopCommand(launch)) }
                            .onFailure { Timber.w(it, "stop droidspaces container failed") }
                    }
                }
            }
            if (wasReady && System.currentTimeMillis() - readyAt >= 10_000L) {
                failures = 0
            } else {
                failures++
                if (failures >= 3) {
                    _state.value = RuntimeState.Failed(if (wasReady) "Runtime exited repeatedly; inspect the runtime log" else "Runtime startup failed; inspect the runtime log")
                    return
                }
            }
            _state.value = RuntimeState.Starting(failures)
            delay(if (failures == 0) 500L else 1000L shl failures)
        }
    }

    private fun writeEnvironment(launch: DroidspacesLaunch) {
        val lines = launch.environment.map { (key, value) ->
            require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment key: $key" }
            require('\n' !in value && '\r' !in value) { "Invalid environment value for $key" }
            "$key=$value"
        }
        val parent = launch.envFile.parentFile ?: return
        parent.mkdirs()
        val temporary = File(parent, launch.envFile.name + ".tmp")
        temporary.writeText(lines.joinToString("\n", postfix = "\n"))
        check(temporary.renameTo(launch.envFile)) { "Cannot write ${launch.envFile.name}" }
    }

    private fun appendLog(spec: LaunchSpec, text: String) {
        runCatching {
            spec.log.parentFile?.mkdirs()
            spec.log.appendText(text)
        }
    }

    private suspend fun awaitHealth(spec: LaunchSpec, launch: DroidspacesLaunch) {
        val deadline = System.nanoTime() + spec.healthTimeoutMs * 1_000_000L
        var checks = 0
        while (currentCoroutineContext().isActive) {
            if (healthy(spec.health)) return
            if (System.nanoTime() >= deadline) error("Runtime health check timed out")
            if (++checks % 4 == 0 && !containerRunning(launch)) error("Container exited before becoming ready")
            delay(250)
        }
    }

    private fun healthy(uri: URI): Boolean = runCatching {
        val connection = uri.toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 750
            connection.readTimeout = 750
            connection.requestMethod = "GET"
            connection.responseCode == 200
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    private suspend fun containerRunning(launch: DroidspacesLaunch): Boolean {
        val result = runCatching { root.exec(pidCommand(launch)) }.getOrNull() ?: return false
        return result.ok && (result.stdout.trim().toLongOrNull() ?: 0L) > 0L
    }

    private fun startCommand(launch: DroidspacesLaunch): String = buildList {
        add(BINARY)
        add("--name=${launch.containerName}")
        add("--rootfs=${launch.rootfs.absolutePath}")
        add("--init=${launch.init}")
        add("--hostname=${launch.hostname}")
        add("--net=host")
        add("--reset")
        launch.binds.forEach { add("--bind=${it.spec()}") }
        add("--env=${launch.envFile.absolutePath}")
        add("start")
    }.joinToString(" ") { shellQuote(it) }

    private fun stopCommand(launch: DroidspacesLaunch): String =
        listOf(BINARY, "--name=${launch.containerName}", "stop").joinToString(" ") { shellQuote(it) }

    private fun pidCommand(launch: DroidspacesLaunch): String =
        listOf(BINARY, "--name=${launch.containerName}", "pid").joinToString(" ") { shellQuote(it) }

    companion object {
        const val BINARY = "droidspaces"
        val DROIDSPACES_CANDIDATES = listOf("/system/bin/droidspaces", "/data/local/Droidspaces/bin/droidspaces")

        /** 解析 `droidspaces check --json`：root 与全部必需依赖探测都为 1 才允许启用容器后端。 */
        private fun parseCheck(stdout: String): JsonObject? = runCatching {
            Json.parseToJsonElement(stdout.substring(stdout.indexOf('{'), stdout.lastIndexOf('}') + 1)).jsonObject
        }.getOrNull()

        internal fun dependenciesSatisfied(stdout: String): Boolean {
            val flags = parseCheck(stdout) ?: return false
            return flags["root"] == JsonPrimitive(1) && flags["requirements_met"] == JsonPrimitive(1)
        }
        private const val POLL_INTERVAL_MS = 2_000L

        internal fun shellQuote(argument: String): String = "'" + argument.replace("'", "'\\''") + "'"
    }
}

/** 在 PRoot 与 Droidspaces 之间选择；auto 模式在容器启动失败时回退 PRoot。 */
class AdaptiveRuntime(
    private val scope: CoroutineScope,
    private val proot: RuntimePort,
    private val container: DroidspacesRuntime,
    private val backend: () -> RuntimeBackend,
) : RuntimePort {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<RuntimeState>(RuntimeState.Stopped)
    override val state: StateFlow<RuntimeState> = _state.asStateFlow()
    private var forwarding: Job? = null
    @Volatile private var active: RuntimePort? = null
    val currentBackend get() = when (active) { container -> "droidspaces"; proot -> "proot"; else -> null }
    val report get() = container.report
    suspend fun probe() = container.probe()

    private fun activate(runtime: RuntimePort) {
        active = runtime
        forwarding?.cancel()
        forwarding = scope.launch { runtime.state.collect { _state.value = it } }
    }

    private suspend fun choose(spec: LaunchSpec): RuntimePort {
        if (spec.droidspaces == null) return proot
        return when (backend()) {
            RuntimeBackend.PROOT -> proot
            RuntimeBackend.DROIDSPACES -> {
                check(container.isUsable()) { "已选择 Droidspaces 后端，但设备上不可用（需要 root 权限与 droidspaces）" }
                container
            }
            RuntimeBackend.AUTO -> if (container.isUsable()) container else proot
        }
    }

    override suspend fun start(spec: LaunchSpec) {
        val selected = mutex.withLock {
            val runtime = choose(spec)
            activate(runtime)
            runtime
        }
        try {
            selected.start(spec)
            _state.value = selected.state.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (selected === container && backend() == RuntimeBackend.AUTO) {
                Timber.w(failure, "Droidspaces runtime failed; falling back to PRoot")
                withContext(NonCancellable) { runCatching { container.stop() } }
                mutex.withLock { activate(proot) }
                proot.start(spec)
                _state.value = proot.state.value
            } else throw failure
        }
    }

    override suspend fun stop() {
        val runtime = mutex.withLock { active ?: proot }
        try { runtime.stop() } finally { mutex.withLock { _state.value = RuntimeState.Stopped } }
    }
}
