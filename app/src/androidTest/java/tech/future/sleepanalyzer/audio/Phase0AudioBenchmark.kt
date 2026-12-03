package tech.future.sleepanalyzer.audio

import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import ai.onnxruntime.OrtEnvironment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.TensorFlowLite
import tech.future.sleepanalyzer.audio.classification.SpectralClassifier
import tech.future.sleepanalyzer.audio.processing.AudioFeatures
import tech.future.sleepanalyzer.util.Constants
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class Phase0AudioBenchmark {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun candidateWindow() {
        val backend = InstrumentationRegistry.getArguments().getString("phase0Backend")
        assumeTrue("Opt-in benchmark: set phase0Backend to spectral, yamnet or silero", backend != null)
        when (backend) {
            "spectral" -> spectral()
            "yamnet" -> yamnet()
            "silero" -> silero()
            else -> error("Unknown phase0Backend: $backend")
        }
    }

    private fun spectral() {
        val rate = Constants.AUDIO_SAMPLE_RATE
        val samples = (MODEL_SAMPLES.toDouble() * rate / MODEL_RATE).roundToInt()
        val pcm = ShortArray(samples) { (wave(it, rate) * Short.MAX_VALUE).roundToInt().toShort() }
        val classifier = SpectralClassifier()
        var result: ClassificationResult? = null
        val report = measure(samples, rate) {
            // Match the recorder's per-crop feature extraction, not just its threshold comparisons.
            val features = AudioFeatures(rate).extract(pcm, 0, pcm.size, FeatureVector())
            result = classifier.classify(features)
        }
        check(requireNotNull(result).confidence.isFinite())
        publish(report.put("backend", "spectral"))
    }

    private fun verifiedModel(name: String, expectedSha256: String): ByteBuffer {
        val model = instrumentation.context.assets.openFd(name).use { asset ->
            FileInputStream(asset.fileDescriptor).use { stream ->
                stream.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length)
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").apply { update(model.duplicate()) }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        check(sha == expectedSha256) { "Unexpected $name SHA-256: $sha" }
        return model
    }

    private fun yamnet() {
        val model = verifiedModel("yamnet.tflite", MODEL_SHA256)
        val options = Interpreter.Options().setNumThreads(2).setUseXNNPACK(true)
        Interpreter(model, options).use { interpreter ->
            val input = interpreter.getInputTensor(0)
            val output = interpreter.getOutputTensor(0)
            check(input.dataType() == DataType.FLOAT32 && input.shape().contentEquals(intArrayOf(MODEL_SAMPLES)))
            check(output.dataType() == DataType.FLOAT32 && output.shape().contentEquals(intArrayOf(1, 521)))
            val pcm = directBuffer(input.numBytes()).apply {
                repeat(MODEL_SAMPLES) { putFloat(wave(it, MODEL_RATE)) }
                rewind()
            }
            val scores = directBuffer(output.numBytes())
            val report = measure(MODEL_SAMPLES, MODEL_RATE) {
                pcm.rewind()
                scores.rewind()
                interpreter.run(pcm, scores)
            }
            scores.rewind()
            val values = FloatArray(521).also { scores.asFloatBuffer().get(it) }
            check(values.all { it.isFinite() } && values.any { it > 0f }) { "Invalid YAMNet output" }
            publish(report.put("backend", "yamnet").put("modelSha256", MODEL_SHA256)
                .put("runtime", TensorFlowLite.runtimeVersion()).put("threads", 2).put("xnnpack", true))
        }
    }

    private fun silero() {
        val model = verifiedModel("silero_vad.onnx", SILERO_SHA256)
        val chunks = Array(WARMUPS + RUNS) { chunk ->
            FloatArray(SILERO_CHUNK) { wave(chunk * SILERO_CHUNK + it, MODEL_RATE) }
        }
        withSileroStream(model) { predict ->
            var chunk = 0
            val report = measure(SILERO_CHUNK, MODEL_RATE) {
                check(predict(chunks[chunk++]) in 0f..1f) { "Invalid Silero speech probability" }
            }
            publish(report.put("backend", "silero").put("modelSha256", SILERO_SHA256)
                .put("runtime", OrtEnvironment.getEnvironment().version).put("provider", "CPU").put("threads", 1))
        }
    }

    private inline fun measure(samples: Int, rate: Int, invoke: () -> Unit): JSONObject {
        repeat(WARMUPS) { invoke() }
        val elapsed = LongArray(RUNS)
        val cpuStart = Process.getElapsedCpuTime()
        for (i in elapsed.indices) {
            val start = SystemClock.elapsedRealtimeNanos()
            invoke()
            elapsed[i] = SystemClock.elapsedRealtimeNanos() - start
        }
        val cpuMs = Process.getElapsedCpuTime() - cpuStart
        val peakRssKiB = File("/proc/self/status").useLines { lines ->
            lines.first { it.startsWith("VmHWM:") }.substringAfter(':').trim().substringBefore(' ').toLong()
        }
        elapsed.sort()
        val audioMs = samples * 1000.0 / rate
        val meanMs = elapsed.average() / 1e6
        val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        return JSONObject().put("manufacturer", Build.MANUFACTURER).put("deviceModel", Build.MODEL)
            .put("sdk", Build.VERSION.SDK_INT).put("abi", abis.first())
            .put("samples", samples).put("rateHz", rate).put("warmups", WARMUPS).put("runs", RUNS)
            .put("meanMs", meanMs).put("p50Ms", elapsed[(RUNS - 1) / 2] / 1e6)
            .put("p95Ms", elapsed[ceil(RUNS * 0.95).toInt() - 1] / 1e6)
            .put("wallRtf", meanMs / audioMs).put("cpuRtf", cpuMs / (RUNS * audioMs))
            .put("processPeakRssKiB", peakRssKiB)
    }

    private fun publish(report: JSONObject) {
        instrumentation.sendStatus(2, Bundle().apply { putString("phase0", report.toString()) })
    }

    private fun wave(i: Int, rate: Int) = (0.25 * sin(2 * PI * 185 * i / rate)).toFloat()
    private fun directBuffer(bytes: Int) = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())

    private companion object {
        const val MODEL_RATE = 16_000
        const val MODEL_SAMPLES = 15_600
        const val MODEL_SHA256 = "10c95ea3eb9a7bb4cb8bddf6feb023250381008177ac162ce169694d05c317de"
        const val SILERO_SHA256 = "1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3"
        const val WARMUPS = 10
        const val RUNS = 100
    }
}
