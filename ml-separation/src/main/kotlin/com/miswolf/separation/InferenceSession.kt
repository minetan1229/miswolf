package com.miswolf.separation

import com.miswolf.domain.contracts.ModelManifestDto
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thermal execution mode for ONNX Runtime XNNPACK EP inference.
 * Per DD-5 §3.1 and §6, LIGHT mode degrades XNNPACK intra-op threads to 1.
 */
enum class SeparationThermalMode {
    NORMAL,
    LIGHT,
}

/**
 * Thread-isolated session configuration separating ORT threads from XNNPACK EP threads.
 * Enforces DD-5 §3.1:
 * - ORT intra/inter-op threads fixed at 1
 * - session.intra_op.allow_spinning = "0"
 * - memoryPatternOptimization = true
 * - optimizationLevel = "BASIC_OPT"
 * - xnnpackIntraOpThreads = min(2, physicalCores) in NORMAL mode, 1 in LIGHT mode
 * - cpuFallbackIntraOpThreads matches xnnpackIntraOpThreads when falling back to CPU EP
 * - fallbackToCpuEp = true
 */
data class OrtSessionConfig(
    val ortIntraOpThreads: Int = 1,
    val ortInterOpThreads: Int = 1,
    val allowIntraOpSpinning: String = OrtSessionConfigFactory.ALLOW_INTRA_OP_SPINNING_VALUE,
    val memoryPatternOptimization: Boolean = true,
    val optimizationLevel: String = DEFAULT_OPTIMIZATION_LEVEL,
    val xnnpackIntraOpThreads: Int,
    val cpuFallbackIntraOpThreads: Int = xnnpackIntraOpThreads,
    val fallbackToCpuEp: Boolean = true,
) {
    init {
        require(ortIntraOpThreads == 1) {
            "ortIntraOpThreads must be fixed at 1 per DD-5 §3.1, got $ortIntraOpThreads"
        }
        require(ortInterOpThreads == 1) {
            "ortInterOpThreads must be fixed at 1 per DD-5 §3.1, got $ortInterOpThreads"
        }
        require(allowIntraOpSpinning == OrtSessionConfigFactory.ALLOW_INTRA_OP_SPINNING_VALUE) {
            "allowIntraOpSpinning must be '0' per DD-5 §3.1, got '$allowIntraOpSpinning'"
        }
        require(xnnpackIntraOpThreads in 1..2) {
            "xnnpackIntraOpThreads must be in 1..2, got $xnnpackIntraOpThreads"
        }
        require(cpuFallbackIntraOpThreads in 1..2) {
            "cpuFallbackIntraOpThreads must be in 1..2, got $cpuFallbackIntraOpThreads"
        }
    }

    companion object {
        const val DEFAULT_OPTIMIZATION_LEVEL = "BASIC_OPT"
    }
}

object OrtSessionConfigFactory {
    const val ALLOW_INTRA_OP_SPINNING_KEY = "session.intra_op.allow_spinning"
    const val ALLOW_INTRA_OP_SPINNING_VALUE = "0"

    fun create(
        thermalMode: SeparationThermalMode,
        physicalCores: Int = Runtime.getRuntime().availableProcessors(),
    ): OrtSessionConfig {
        val workerThreads = if (thermalMode == SeparationThermalMode.LIGHT) {
            1
        } else {
            minOf(2, maxOf(1, physicalCores))
        }
        return OrtSessionConfig(
            ortIntraOpThreads = 1,
            ortInterOpThreads = 1,
            allowIntraOpSpinning = ALLOW_INTRA_OP_SPINNING_VALUE,
            memoryPatternOptimization = true,
            optimizationLevel = OrtSessionConfig.DEFAULT_OPTIMIZATION_LEVEL,
            xnnpackIntraOpThreads = workerThreads,
            cpuFallbackIntraOpThreads = workerThreads,
            fallbackToCpuEp = true,
        )
    }
}

/**
 * Runtime failure raised by an [InferenceSession] backend (e.g., ONNX Runtime `OrtException`).
 * When [isCorruptModel] is true, callers map it to `MW_ERR_FORMAT_CORRUPT (-304)`;
 * otherwise `MW_ERR_INTERNAL (-500)`.
 */
class InferenceRuntimeException(
    message: String,
    val isCorruptModel: Boolean = false,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Abstract single-session inference interface keeping `:ml-separation` free of Android SDK
 * types and decoupling lifecycle tests from native ORT binaries.
 */
interface InferenceSession : Closeable {
    val inputSpecs: List<TensorSpec>
    val outputSpecs: List<TensorSpec>

    fun run(
        inputPlanar: FloatArray,
        outVocalsPlanar: FloatArray,
        outNoVocalsPlanar: FloatArray?,
        terminated: AtomicBoolean,
    )

    /**
     * Thread-safe, idempotent termination signal (e.g. `RunOptions.setTerminate(true)`).
     * Implementations MUST safely handle concurrent calls with [run], and [OrtSessionHolder]
     * serializes [requestTerminate] against [close] via a dedicated lightweight lock so it
     * is never invoked after native resources have been released.
     */
    fun requestTerminate()
}

fun interface InferenceSessionFactory {
    fun create(
        manifest: ModelManifestDto,
        modelPath: String,
        config: OrtSessionConfig,
    ): InferenceSession
}
