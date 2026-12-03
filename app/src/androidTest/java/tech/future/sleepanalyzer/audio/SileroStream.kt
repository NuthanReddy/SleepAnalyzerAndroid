package tech.future.sleepanalyzer.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

internal const val SILERO_CHUNK = 512
private const val CONTEXT = 64

internal fun withSileroStream(model: ByteBuffer, benchmark: ((FloatArray) -> Float) -> Unit) {
    val env = OrtEnvironment.getEnvironment()
    OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(1)
        options.setInterOpNumThreads(1)
        env.createSession(model, options).use { session ->
            val pcm = ByteBuffer.allocateDirect((CONTEXT + SILERO_CHUNK) * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            OnnxTensor.createTensor(env, pcm, longArrayOf(1, pcm.capacity().toLong())).use { audio ->
                OnnxTensor.createTensor(env, FloatBuffer.allocate(256), longArrayOf(2, 1, 128)).use { zeroState ->
                    OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(16_000)), longArrayOf()).use { rate ->
                        val inputs = mutableMapOf("input" to audio, "state" to zeroState, "sr" to rate)
                        val context = FloatArray(CONTEXT)
                        var previous: OrtSession.Result? = null
                        try {
                            benchmark { chunk ->
                                require(chunk.size == SILERO_CHUNK)
                                pcm.rewind()
                                pcm.put(context).put(chunk)
                                val result = session.run(inputs)
                                // The previous result owns the state consumed by this invocation.
                                previous?.close()
                                previous = result
                                inputs["state"] = result.get("stateN").get() as OnnxTensor
                                chunk.copyInto(context, startIndex = SILERO_CHUNK - CONTEXT)
                                (result.get("output").get() as OnnxTensor).floatBuffer.get(0)
                            }
                        } finally {
                            previous?.close()
                        }
                    }
                }
            }
        }
    }
}
