package dev.pocketinput.agent

import android.graphics.ImageDecoder
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

internal class AgentSnipStore(cache: File, private val main: Handler) {
    private val directory = File(cache, "windows-snips")
    private val current = MutableStateFlow<SnipState>(SnipState.Idle)
    val state = current.asStateFlow()

    init {
        directory.listFiles { file -> file.isFile && file.name.startsWith("snip-") && file.extension == "png" }
            ?.forEach { it.delete() }
    }

    fun receiver(isCurrent: () -> Boolean) = AgentSnipReceiver(
        createFile = {
            directory.mkdirs()
            File.createTempFile("snip-", ".png", directory)
        },
        validateImage = { file ->
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, _, _ ->
                decoder.setTargetSampleSize(4)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }.recycle()
            true
        },
        report = { next ->
            if (Looper.myLooper() == main.looper) accept(next, isCurrent)
            else if (!main.post { accept(next, isCurrent) }) discard(next)
        },
    )

    private fun accept(next: SnipState, isCurrent: () -> Boolean) {
        if (isCurrent() && current.value.accepts(next)) {
            replace(next)
        } else {
            discard(next)
        }
    }

    fun disconnected() {
        val previous = current.value
        if (previous is SnipState.Pending || previous is SnipState.Receiving) {
            replace(SnipState.Failed(previous.id, SnipFailure.DISCONNECTED))
        }
    }

    fun dismiss(id: Long) {
        val previous = current.value
        if (id == previous.id && previous !is SnipState.Pending && previous !is SnipState.Receiving) {
            replace(SnipState.Idle)
        }
    }

    fun clear() = replace(SnipState.Idle)

    private fun replace(next: SnipState) {
        discard(current.value)
        current.value = next
    }

    private fun discard(state: SnipState) {
        if (state is SnipState.Ready) state.file.delete()
    }
}
