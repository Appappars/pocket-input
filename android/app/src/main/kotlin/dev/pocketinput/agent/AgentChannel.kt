package dev.pocketinput.agent

import java.io.Closeable
import java.io.InputStream

internal interface AgentChannel : Closeable {
    val input: InputStream
    val peer: String
    val address: String
    val medium: Int

    fun write(data: ByteArray)
}
