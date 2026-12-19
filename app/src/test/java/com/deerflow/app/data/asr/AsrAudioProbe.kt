package com.deerflow.app.data.asr

import java.io.File
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Opt-in JVM probe for a non-sensitive raw 16 kHz mono PCM16 sample.
 * No key in arguments or test output. No network calls during Gradle test runs.
 */
object AsrAudioProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val polish = args.size == 2 && args[1] == "--polish"
        require(args.size == 1 || polish)
        val sample = File(args[0]).readBytes()
        require(sample.size in 2..(30 * SAMPLE_RATE * 2) && sample.size % 2 == 0)
        val console = checkNotNull(System.console()) { "Interactive terminal required" }
        val input = console.readPassword("Bailian test key: ")
        val key = String(input).trim()
        input.fill('\u0000')
        runBlocking {
            for (model in if (polish) listOf(AsrModel.MESSAGE) else AsrModel.entries) {
                val settings = AsrSettings(
                    enabled = true, apiKey = key, model = model, vocabulary = "DeerFlow\n网络连接",
                    llmEnabled = polish, nativePolish = polish,
                )
                val started = System.nanoTime()
                var updates = 0
                try {
                    val result = withTimeout(55_000) {
                        coroutineScope {
                            val frames = Channel<ByteArray>(100)
                            launch {
                                for (i in sample.indices step FRAME_BYTES) {
                                    frames.send(sample.copyOfRange(i, minOf(i + FRAME_BYTES, sample.size)))
                                    delay(100)
                                }
                                frames.close()
                            }
                            AsrClient().recognize(settings, frames, { println("$model ready") }) { updates++ }
                        }
                    }
                    println("$model updates=$updates elapsedMs=${(System.nanoTime() - started) / 1_000_000} result=$result")
                    if (polish) {
                        val output = VoiceTextPolisher().polish(settings, result)
                        println("polish elapsedMs=${(System.nanoTime() - started) / 1_000_000} result=$output")
                    }
                } catch (e: Exception) {
                    println("$model updates=$updates failure=${if (e is VoiceException) e.message else e.javaClass.simpleName}")
                }
            }
        }
    }
}
