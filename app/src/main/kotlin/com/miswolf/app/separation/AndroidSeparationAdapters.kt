package com.miswolf.app.separation

import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import com.miswolf.domain.contracts.ModelManifestDto
import com.miswolf.separation.DeviceMemoryInfo
import com.miswolf.separation.DeviceMemoryProvider
import com.miswolf.separation.InferenceRuntimeException
import com.miswolf.separation.InferenceSession
import com.miswolf.separation.InferenceSessionFactory
import com.miswolf.separation.OrtSessionConfig
import com.miswolf.separation.OrtSessionConfigFactory
import com.miswolf.separation.TensorSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.nio.FloatBuffer
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Android implementation of [DeviceMemoryProvider] backed by [ActivityManager.MemoryInfo].
 */
class AndroidDeviceMemoryProvider(
    context: Context,
) : DeviceMemoryProvider {
    private val appContext = context.applicationContext
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    override fun query(): DeviceMemoryInfo {
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)
        return DeviceMemoryInfo(
            totalRamBytes = info.totalMem,
            availRamBytes = info.availMem,
            isLowMemory = info.lowMemory,
        )
    }
}

/**
 * Android [PowerManager] thermal status adapter per DD-5 §6.
 *
 * Implements [ThermalStatusSource] so it can be injected directly into [ThermalGovernor].
 * Registers with duplicate-registration guard on a dedicated single-thread executor and
 * immediately synchronizes [PowerManager.getCurrentThermalStatus].
 */
class AndroidThermalStatusSource(
    context: Context,
) : ThermalStatusSource, Closeable {
    private val powerManager =
        context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val registered = AtomicBoolean(false)
    private var executor: ExecutorService? = null
    private val listeners = CopyOnWriteArraySet<(Int) -> Unit>()

    private val _thermalStatus = MutableStateFlow(PowerManager.THERMAL_STATUS_NONE)
    val thermalStatus: StateFlow<Int> = _thermalStatus.asStateFlow()

    private val listener = PowerManager.OnThermalStatusChangedListener { status ->
        _thermalStatus.value = status
        for (callback in listeners) {
            callback(status)
        }
    }

    override fun currentStatus(): Int = powerManager.currentThermalStatus

    override fun addListener(listener: (Int) -> Unit) {
        listeners.add(listener)
        register()
    }

    override fun removeListener(listener: (Int) -> Unit) {
        listeners.remove(listener)
    }

    fun register() {
        if (!registered.compareAndSet(false, true)) {
            return
        }
        val exec = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "miswolf-thermal-listener").apply { isDaemon = true }
        }
        executor = exec
        powerManager.addThermalStatusListener(exec, listener)
        // Synchronize initial OS thermal state immediately after registration.
        val current = powerManager.currentThermalStatus
        _thermalStatus.value = current
        for (callback in listeners) {
            callback(current)
        }
    }

    fun currentAction(): SeparationThermalAction {
        return mapThermalStatusToAction(_thermalStatus.value)
    }

    override fun close() {
        listeners.clear()
        if (!registered.compareAndSet(true, false)) {
            return
        }
        try {
            powerManager.removeThermalStatusListener(listener)
        } catch (_: IllegalArgumentException) {
            // Listener already unregistered.
        }
        executor?.shutdownNow()
        executor = null
    }

    companion object {
        fun mapThermalStatusToAction(status: Int): SeparationThermalAction {
            return when (status) {
                PowerManager.THERMAL_STATUS_NONE -> SeparationThermalAction.NORMAL
                PowerManager.THERMAL_STATUS_LIGHT -> SeparationThermalAction.LIGHT
                PowerManager.THERMAL_STATUS_MODERATE -> SeparationThermalAction.PAUSE
                else -> SeparationThermalAction.SEVERE_STOP
            }
        }
    }
}

/**
 * ONNX Runtime Mobile session factory with XNNPACK EP and CPU fallback per DD-5 §3.1.
 */
class AndroidOrtSessionFactory(
    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment(),
) : InferenceSessionFactory {

    override fun create(
        manifest: ModelManifestDto,
        modelPath: String,
        config: OrtSessionConfig,
    ): InferenceSession {
        val options = OrtSession.SessionOptions()
        var ortSession: OrtSession? = null
        var runOptions: OrtSession.RunOptions? = null
        try {
            options.setIntraOpNumThreads(config.ortIntraOpThreads)
            options.setInterOpNumThreads(config.ortInterOpThreads)
            options.addConfigEntry(
                OrtSessionConfigFactory.ALLOW_INTRA_OP_SPINNING_KEY,
                config.allowIntraOpSpinning,
            )
            options.setMemoryPatternOptimization(config.memoryPatternOptimization)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)

            try {
                options.addXnnpack(
                    mapOf("intra_op_num_threads" to config.xnnpackIntraOpThreads.toString()),
                )
            } catch (e: OrtException) {
                if (!config.fallbackToCpuEp) {
                    throw InferenceRuntimeException(
                        message = "XNNPACK EP registration failed: ${e.message}",
                        isCorruptModel = false,
                        cause = e,
                    )
                }
                // Fall back to default CPU EP cleanly when XNNPACK EP is unavailable.
                options.setIntraOpNumThreads(config.cpuFallbackIntraOpThreads)
            }

            ortSession = environment.createSession(modelPath, options)
            runOptions = OrtSession.RunOptions()
            val adapter = AndroidOrtInferenceSession(
                environment = environment,
                session = ortSession,
                runOptions = runOptions,
                sourceType = manifest.sourceType,
                chunkSamples = manifest.chunkSamples,
            )
            // Ownership transferred to adapter.
            ortSession = null
            runOptions = null
            return adapter
        } catch (e: OrtException) {
            throw InferenceRuntimeException(
                message = "Failed to open ORT session: ${e.message}",
                isCorruptModel = isCorruptModelError(e),
                cause = e,
            )
        } finally {
            try {
                runOptions?.close()
            } catch (_: Exception) {
            }
            try {
                ortSession?.close()
            } catch (_: Exception) {
            }
            options.close()
        }
    }

    private fun isCorruptModelError(e: OrtException): Boolean {
        val msg = e.message.orEmpty().lowercase()
        return msg.contains("protobuf") ||
            msg.contains("invalid model") ||
            msg.contains("load model") ||
            msg.contains("no graph")
    }
}

private class AndroidOrtInferenceSession(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
    private val runOptions: OrtSession.RunOptions,
    private val sourceType: Int,
    private val chunkSamples: Int,
) : InferenceSession {

    private val sessionLock = ReentrantLock()
    private val terminateLock = Any()
    private val closed = AtomicBoolean(false)

    override val inputSpecs: List<TensorSpec> = session.inputInfo.entries.map { (name, info) ->
        toTensorSpec(name, info)
    }

    override val outputSpecs: List<TensorSpec> = session.outputInfo.entries.map { (name, info) ->
        toTensorSpec(name, info)
    }

    private val inputName: String = inputSpecs.singleOrNull()?.name
        ?: throw InferenceRuntimeException(
            message = "Expected exactly 1 model input tensor, found ${inputSpecs.size}",
            isCorruptModel = true,
        )
    private val inputShape: LongArray = longArrayOf(1L, 2L, chunkSamples.toLong())
    private val requestedOutputs: Set<String> = if (sourceType == 2) {
        setOf("vocals", "no_vocals")
    } else {
        setOf("vocals")
    }

    override fun run(
        inputPlanar: FloatArray,
        outVocalsPlanar: FloatArray,
        outNoVocalsPlanar: FloatArray?,
        terminated: AtomicBoolean,
    ) {
        sessionLock.withLock {
            if (closed.get()) {
                throw InferenceRuntimeException("ORT session is already closed", isCorruptModel = false)
            }
            try {
                if (terminated.get()) {
                    synchronized(terminateLock) {
                        if (!closed.get()) {
                            runOptions.setTerminate(true)
                        }
                    }
                    return
                }

                val inputBuffer = FloatBuffer.wrap(inputPlanar, 0, chunkSamples * 2)
                OnnxTensor.createTensor(environment, inputBuffer, inputShape).use { inputTensor ->
                    val inputs = mapOf(inputName to inputTensor)
                    session.run(inputs, requestedOutputs, runOptions).use { results ->
                        copyOutputTensor(results, "vocals", outVocalsPlanar)
                        if (sourceType == 2 && outNoVocalsPlanar != null) {
                            copyOutputTensor(results, "no_vocals", outNoVocalsPlanar)
                        }
                    }
                }
            } catch (e: OrtException) {
                if (terminated.get()) {
                    return
                }
                throw InferenceRuntimeException(
                    message = "ORT chunk inference failed: ${e.message}",
                    isCorruptModel = false,
                    cause = e,
                )
            }
        }
    }

    override fun requestTerminate() {
        synchronized(terminateLock) {
            if (closed.get()) return
            try {
                runOptions.setTerminate(true)
            } catch (_: OrtException) {
                // Best-effort termination flag.
            }
        }
    }

    override fun close() {
        requestTerminate()
        sessionLock.withLock {
            synchronized(terminateLock) {
                if (!closed.compareAndSet(false, true)) return
                try {
                    runOptions.close()
                } catch (_: Exception) {
                }
                try {
                    session.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun copyOutputTensor(
        results: OrtSession.Result,
        name: String,
        dest: FloatArray,
    ) {
        val optionalValue = results.get(name)
        val tensor = optionalValue.orElseThrow {
            InferenceRuntimeException("Missing output tensor '$name'", isCorruptModel = true)
        } as? OnnxTensor ?: throw InferenceRuntimeException(
            "Output '$name' is not an OnnxTensor",
            isCorruptModel = true,
        )
        val floatBuffer = tensor.floatBuffer
        val expectedCount = chunkSamples * 2
        if (floatBuffer.remaining() < expectedCount) {
            throw InferenceRuntimeException(
                "Output tensor '$name' too small: ${floatBuffer.remaining()} < $expectedCount",
                isCorruptModel = true,
            )
        }
        floatBuffer.get(dest, 0, expectedCount)
    }

    private fun toTensorSpec(name: String, nodeInfo: NodeInfo): TensorSpec {
        val info = nodeInfo.info
        if (info is TensorInfo) {
            return TensorSpec(
                name = name,
                shape = info.shape,
                isFloat32 = (info.type == OnnxJavaType.FLOAT),
            )
        }
        return TensorSpec(name = name, shape = LongArray(0), isFloat32 = false)
    }
}
