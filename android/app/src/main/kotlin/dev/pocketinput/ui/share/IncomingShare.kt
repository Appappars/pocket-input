package dev.pocketinput.ui.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.Process
import androidx.core.content.IntentCompat
import dev.pocketinput.agent.DesktopShareTransfer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine

internal sealed interface IncomingShare {
    data class Text(val value: String) : IncomingShare
    data class Image(val uri: Uri) : IncomingShare
    enum class Invalid : IncomingShare { UNSUPPORTED, TOO_LARGE, UNREADABLE }

    companion object {
        fun fromIntent(context: Context, intent: Intent): IncomingShare = try {
            read(context, intent)
        } catch (_: RuntimeException) {
            Invalid.UNSUPPORTED
        }

        private fun read(context: Context, intent: Intent): IncomingShare {
            if (intent.action != Intent.ACTION_SEND) return Invalid.UNSUPPORTED
            val mime = intent.type?.lowercase() ?: return Invalid.UNSUPPORTED
            val clip = intent.clipData
            if (clip != null && clip.itemCount != 1) return Invalid.UNSUPPORTED
            val item = clip?.getItemAt(0)
            if (item?.intent != null) return Invalid.UNSUPPORTED
            val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            if (intent.hasExtra(Intent.EXTRA_STREAM) && stream == null) return Invalid.UNSUPPORTED
            val clipUri = item?.uri
            if (stream != null && clipUri != null && stream != clipUri) return Invalid.UNSUPPORTED
            val uri = stream ?: clipUri
            if (mime.startsWith("image/")) {
                if (uri == null || !isExternalContent(context, uri)) return Invalid.UNSUPPORTED
                val grantsRead = intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0
                return if (grantsRead && hasReadGrant(context, uri)) Image(uri) else Invalid.UNREADABLE
            }
            if (!mime.startsWith("text/") || uri != null) return Invalid.UNSUPPORTED
            val extra = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            val clipText = item?.text?.toString()
            if (extra != null && clipText != null && extra != clipText) return Invalid.UNSUPPORTED
            val text = extra ?: clipText ?: return Invalid.UNSUPPORTED
            if (text.length > DesktopShareTransfer.MAX_TEXT_BYTES) return Invalid.TOO_LARGE
            val bytes = encodeShareText(text) ?: return Invalid.UNSUPPORTED
            return if (bytes.size <= DesktopShareTransfer.MAX_TEXT_BYTES) Text(text) else Invalid.TOO_LARGE
        }
    }
}

private fun isExternalContent(context: Context, uri: Uri): Boolean {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.userInfo != null) return false
    val authority = uri.authority?.takeIf(String::isNotBlank) ?: return false
    return context.packageManager.resolveContentProvider(authority, 0)?.packageName != context.packageName
}

private fun hasReadGrant(context: Context, uri: Uri): Boolean =
    context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
        PackageManager.PERMISSION_GRANTED

internal fun encodeShareText(text: String): ByteArray? = try {
    text.takeIf { it.isNotEmpty() && '\u0000' !in it }?.encodeToByteArray(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}

private const val MAX_SOURCE_BYTES = 24 * 1024 * 1024
private const val MAX_SOURCE_PIXELS = 50_000_000L
private const val MAX_SOURCE_SIDE = 12_000
private const val MAX_SIDE = 1600
private val imageWorkRunning = AtomicBoolean()

internal class ShareImageTooLarge : IOException()

internal suspend fun IncomingShare.Image.encode(context: Context): ByteArray = suspendCancellableCoroutine { continuation ->
    if (!imageWorkRunning.compareAndSet(false, true)) {
        continuation.resumeWith(Result.failure(IOException()))
        return@suspendCancellableCoroutine
    }
    val app = context.applicationContext
    val signal = CancellationSignal()
    val recipient = AtomicReference(continuation)
    val descriptor = AtomicReference<Closeable?>()
    continuation.invokeOnCancellation {
        recipient.set(null)
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            runCatching { descriptor.getAndSet(null)?.close() }
            runCatching { signal.cancel() }
        }
    }
    // The caller can leave even if the remote provider ignores its cancellation signal.
    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
        fun checkActive() {
            if (recipient.get() == null) throw OperationCanceledException()
        }

        val result = try {
            checkActive()
            Result.success(encodePng(readImage(app, signal, descriptor, ::checkActive), ::checkActive))
        } catch (failure: Exception) {
            Result.failure(if (failure is SecurityException || failure is IOException) failure else IOException())
        } finally {
            imageWorkRunning.set(false)
        }
        recipient.getAndSet(null)?.resumeWith(result)
    }
}

private fun IncomingShare.Image.readImage(
    context: Context,
    signal: CancellationSignal,
    current: AtomicReference<Closeable?>,
    checkActive: () -> Unit,
): ByteArray {
    if (!hasReadGrant(context, uri)) throw SecurityException()
    val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r", signal) ?: throw IOException()
    current.set(descriptor)
    try {
        checkActive()
        if (descriptor.length > MAX_SOURCE_BYTES) throw ShareImageTooLarge()
        val input = descriptor.createInputStream()
        if (!current.compareAndSet(descriptor, input)) throw OperationCanceledException()
        val output = CappedShareBytes(MAX_SOURCE_BYTES)
        val chunk = ByteArray(64 * 1024)
        while (true) {
            checkActive()
            val count = input.read(chunk)
            if (count == -1) break
            if (count == 0) throw IOException()
            output.write(chunk, 0, count)
            if (output.overflowed) throw ShareImageTooLarge()
        }
        return output.bytes()
    } finally {
        current.getAndSet(null)?.close()
    }
}

private fun encodePng(bytes: ByteArray, checkActive: () -> Unit): ByteArray {
    checkActive()
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    var image = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        checkActive()
        val (width, height) = info.size.run { width to height }
        val side = maxOf(width, height)
        if (side > MAX_SOURCE_SIDE || width.toLong() * height > MAX_SOURCE_PIXELS) throw ShareImageTooLarge()
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        if (side > MAX_SIDE) {
            decoder.setTargetSize(maxOf(1, width * MAX_SIDE / side), maxOf(1, height * MAX_SIDE / side))
        }
    }
    try {
        while (true) {
            checkActive()
            val output = CappedShareBytes(DesktopShareTransfer.MAX_PNG_BYTES)
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException()
            if (!output.overflowed) return output.bytes()
            if (image.width == 1 && image.height == 1) throw ShareImageTooLarge()
            val smaller = Bitmap.createScaledBitmap(
                image, maxOf(1, image.width * 3 / 4), maxOf(1, image.height * 3 / 4), true,
            )
            image.recycle()
            image = smaller
        }
    } finally {
        image.recycle()
    }
}

private class CappedShareBytes(private val limit: Int) : OutputStream() {
    private val output = ByteArrayOutputStream(64 * 1024)
    var overflowed = false
        private set
    fun bytes(): ByteArray = output.toByteArray()

    override fun write(value: Int) {
        if (!overflowed && output.size() < limit) output.write(value) else overflowed = true
    }

    override fun write(data: ByteArray, offset: Int, size: Int) {
        if (!overflowed && size <= limit - output.size()) output.write(data, offset, size) else overflowed = true
    }
}
