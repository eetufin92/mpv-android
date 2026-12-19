package `is`.xyz.mpv

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Build
import android.os.DeadObjectException
import android.os.RemoteException
import android.provider.OpenableColumns
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Localhost HTTP/1.1 Range proxy for non-local `content://` URIs (e.g. SMB/SFTP/WebDAV providers).
 *
 * Keeps an active [ContentProviderClient] per authority and transparently re-opens & resumes
 * streams if the provider's underlying network socket is reset or returns a premature EOF.
 */
internal class LocalContentProxy(private val contentResolver: ContentResolver) {
    data class Entry(
        val id: Long,
        val uri: Uri,
        val url: String,
        val displayName: String?,
        @Volatile var length: Long
    )

    private val entries = ConcurrentHashMap<Long, Entry>()
    private val clients = ConcurrentHashMap<String, ContentProviderClient>()
    private val nextId = AtomicLong(1L)
    private val closed = AtomicBoolean(false)
    private val lock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var port: Int = -1
    private var acceptThread: Thread? = null
    private var executor: ExecutorService? = null

    fun register(uri: Uri): Entry {
        ensureStarted()
        val id = nextId.getAndIncrement()
        val (displayName, queriedSize) = queryMetadata(uri)
        val safeName = (displayName?.takeIf { it.isNotBlank() } ?: "media")
            .replace('/', '_')
        val encodedName = URLEncoder.encode(safeName, "UTF-8").replace("+", "%20")
        val url = "http://127.0.0.1:$port/$id/$encodedName"
        val entry = Entry(id, uri, url, displayName, queriedSize)
        entries[id] = entry
        Log.v(TAG, "Proxying $uri -> $url (name=$displayName, size=$queriedSize)")
        return entry
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        entries.clear()
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        executor?.shutdownNow()
        executor = null
        for (client in clients.values) {
            releaseClient(client)
        }
        clients.clear()
    }

    private fun releaseClient(client: ContentProviderClient) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                client.close()
            } else {
                @Suppress("DEPRECATION")
                client.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureStarted() {
        if (closed.get()) throw IllegalStateException("LocalContentProxy is closed")
        if (serverSocket != null) return
        synchronized(lock) {
            if (serverSocket != null) return
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val ss = ServerSocket(0, 16, loopback)
            serverSocket = ss
            port = ss.localPort
            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "mpv-content-proxy-worker").apply { isDaemon = true }
            }
            executor = pool
            acceptThread = Thread({
                while (!closed.get() && !ss.isClosed) {
                    try {
                        val sock = ss.accept()
                        sock.tcpNoDelay = true
                        pool.execute { handleClient(sock) }
                    } catch (_: IOException) {
                        if (closed.get() || ss.isClosed) break
                    }
                }
            }, "mpv-content-proxy-accept").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun getOrAcquireClient(uri: Uri, forceRefresh: Boolean = false): ContentProviderClient? {
        val authority = uri.authority ?: return null
        if (forceRefresh) {
            clients.remove(authority)?.let { old ->
                releaseClient(old)
            }
        }
        clients[authority]?.let { return it }
        return synchronized(lock) {
            clients[authority]?.let { return@synchronized it }
            try {
                contentResolver.acquireUnstableContentProviderClient(authority)?.also {
                    clients[authority] = it
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire unstable client for $authority: $e")
                null
            }
        }
    }

    private fun queryMetadata(uri: Uri): Pair<String?, Long> {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        for (attempt in 0..1) {
            val client = getOrAcquireClient(uri, forceRefresh = attempt > 0)
            try {
                val cursor = if (client != null) {
                    client.query(uri, projection, null, null, null)
                } else {
                    contentResolver.query(uri, projection, null, null, null)
                }
                cursor?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        val name = if (nameIdx >= 0 && !c.isNull(nameIdx)) c.getString(nameIdx) else null
                        val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else -1L
                        return name to size
                    }
                }
                return null to -1L
            } catch (e: DeadObjectException) {
                Log.w(TAG, "Provider died while querying metadata, refreshing client: $e")
            } catch (e: Exception) {
                Log.w(TAG, "Metadata query failed for $uri: $e")
                return null to -1L
            }
        }
        return null to -1L
    }

    private fun openAfd(uri: Uri, forceRefresh: Boolean = false): AssetFileDescriptor? {
        for (attempt in (if (forceRefresh) 1 else 0)..1) {
            val client = getOrAcquireClient(uri, forceRefresh = attempt > 0)
            try {
                val afd = if (client != null) {
                    client.openAssetFile(uri, "r", null)
                } else {
                    contentResolver.openAssetFileDescriptor(uri, "r")
                }
                if (afd != null) return afd
            } catch (e: DeadObjectException) {
                Log.w(TAG, "Provider died opening $uri, retrying")
            } catch (e: RemoteException) {
                Log.w(TAG, "RemoteException opening $uri, retrying: $e")
            }
        }
        return contentResolver.openAssetFileDescriptor(uri, "r")
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val output = BufferedOutputStream(sock.getOutputStream(), IO_BUFFER_SIZE)

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeSimpleResponse(output, "400 Bad Request")
                return
            }
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]

            var rangeHeader: String? = null
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim()
                    if (name.equals("Range", ignoreCase = true)) {
                        rangeHeader = line.substring(colon + 1).trim()
                    }
                }
            }

            if (method != "GET" && method != "HEAD") {
                writeSimpleResponse(output, "405 Method Not Allowed")
                return
            }

            val id = parseEntryId(rawTarget)
            val entry = if (id != null) entries[id] else null
            if (entry == null) {
                writeSimpleResponse(output, "404 Not Found")
                return
            }

            var afd: AssetFileDescriptor? = null
            try {
                if (entry.length < 0L || method == "GET") {
                    afd = openAfd(entry.uri)
                    if (afd == null) {
                        writeSimpleResponse(output, "404 Not Found")
                        return
                    }
                    if (entry.length < 0L) {
                        val afdLen = afd.length
                        val statLen = afd.parcelFileDescriptor.statSize
                        entry.length = when {
                            afdLen >= 0L -> afdLen
                            statLen >= 0L -> statLen
                            else -> -1L
                        }
                    }
                }

                val totalLength = entry.length
                val range = parseRange(rangeHeader, totalLength)
                if (range == RangeResult.Unsatisfiable) {
                    val headers = StringBuilder()
                        .append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                        .append("Accept-Ranges: bytes\r\n")
                        .append("Content-Range: bytes */").append(totalLength).append("\r\n")
                        .append("Connection: close\r\n\r\n")
                        .toString()
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    output.flush()
                    return
                }

                val isPartial = range is RangeResult.Range && totalLength >= 0L
                val start = when (range) {
                    is RangeResult.Range -> range.start
                    RangeResult.None -> 0L
                    RangeResult.Unsatisfiable -> 0L
                }
                val endInclusive = when {
                    range is RangeResult.Range && totalLength >= 0L -> range.endInclusive
                    totalLength > 0L -> totalLength - 1L
                    totalLength == 0L -> -1L
                    else -> Long.MAX_VALUE
                }

                val headers = StringBuilder()
                if (isPartial) {
                    headers.append("HTTP/1.1 206 Partial Content\r\n")
                    headers.append("Content-Range: bytes ").append(start).append('-')
                        .append(endInclusive).append('/').append(totalLength).append("\r\n")
                    headers.append("Content-Length: ").append(endInclusive - start + 1L).append("\r\n")
                } else {
                    headers.append("HTTP/1.1 200 OK\r\n")
                    if (totalLength >= 0L) {
                        headers.append("Content-Length: ").append(totalLength).append("\r\n")
                    }
                }
                headers.append("Accept-Ranges: bytes\r\n")
                headers.append("Content-Type: application/octet-stream\r\n")
                headers.append("Connection: close\r\n\r\n")
                output.write(headers.toString().toByteArray(Charsets.US_ASCII))
                output.flush()

                if (method == "HEAD" || (totalLength == 0L && start == 0L)) {
                    return
                }

                streamWithReconnect(entry, afd, start, endInclusive, totalLength, output)
                // streamWithReconnect owns and closes afd
                afd = null
            } catch (e: IOException) {
                // Client disconnected cleanly during seek/close or stream failed after retries
                Log.v(TAG, "Proxy socket ended for ${entry.id}: ${e.message}")
            } catch (e: Exception) {
                Log.w(TAG, "Proxy error for ${entry.uri}: $e")
            } finally {
                closeQuietly(afd)
            }
        }
    }

    private fun streamWithReconnect(
        entry: Entry,
        initialAfd: AssetFileDescriptor?,
        startPos: Long,
        endInclusive: Long,
        totalLength: Long,
        output: BufferedOutputStream
    ) {
        var afd = initialAfd
        var stream: InputStream? = null
        var pos = startPos
        var retries = 0
        val buf = ByteArray(IO_BUFFER_SIZE)

        try {
            while (!closed.get()) {
                if (totalLength >= 0L && pos > endInclusive) {
                    output.flush()
                    return
                }

                try {
                    if (stream == null) {
                        if (afd == null) {
                            afd = openAfd(entry.uri, forceRefresh = retries > 0)
                                ?: throw IOException("Unable to open ${entry.uri}")
                        }
                        stream = openAndSeek(afd, pos)
                    }

                    val maxToRead = if (totalLength >= 0L) {
                        minOf(buf.size.toLong(), endInclusive - pos + 1L).toInt()
                    } else {
                        buf.size
                    }
                    val n = stream.read(buf, 0, maxToRead)
                    if (n > 0) {
                        // Write to ffmpeg socket; if THIS throws, downstream closed (seek/stop), do not retry!
                        try {
                            output.write(buf, 0, n)
                        } catch (downErr: IOException) {
                            throw DownstreamClosedException(downErr)
                        }
                        pos += n
                        retries = 0
                        continue
                    }

                    // Upstream EOF (-1)
                    if (totalLength < 0L || pos > endInclusive) {
                        output.flush()
                        return
                    }
                    throw EOFException("Premature EOF at $pos / $totalLength")
                } catch (down: DownstreamClosedException) {
                    throw down.cause ?: down
                } catch (upstreamErr: IOException) {
                    closeQuietly(stream)
                    stream = null
                    closeQuietly(afd)
                    afd = null

                    if (retries >= MAX_RETRIES || closed.get()) {
                        Log.w(TAG, "Stream aborted at offset $pos after $retries retries: $upstreamErr")
                        throw upstreamErr
                    }
                    retries++
                    Log.w(TAG, "Upstream interrupted at $pos/${totalLength}, reconnecting ($retries/$MAX_RETRIES): $upstreamErr")
                    try {
                        Thread.sleep(minOf(150L * retries, 1000L))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw upstreamErr
                    }
                }
            }
        } finally {
            closeQuietly(stream)
            closeQuietly(afd)
        }
    }

    private fun openAndSeek(afd: AssetFileDescriptor, targetOffset: Long): InputStream {
        val fis = afd.createInputStream()
        if (targetOffset <= 0L) return fis

        // Try FileChannel zero-copy seek first if backed by a seekable fd
        if (fis is FileInputStream) {
            try {
                val baseOffset = if (afd.startOffset > 0L) afd.startOffset else 0L
                fis.channel.position(baseOffset + targetOffset)
                return fis
            } catch (_: IOException) {
                // Fall back to InputStream.skip/read below
            }
        }

        var remaining = targetOffset
        val discard = ByteArray(IO_BUFFER_SIZE)
        while (remaining > 0L) {
            val skipped = fis.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            val n = fis.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
            if (n < 0) {
                closeQuietly(fis)
                throw EOFException("EOF while seeking to $targetOffset (remaining=$remaining)")
            }
            remaining -= n
        }
        return fis
    }

    private sealed class RangeResult {
        object None : RangeResult()
        object Unsatisfiable : RangeResult()
        data class Range(val start: Long, val endInclusive: Long) : RangeResult()
    }

    private fun parseRange(header: String?, totalLength: Long): RangeResult {
        if (header == null) return RangeResult.None
        if (!header.startsWith("bytes=", ignoreCase = true)) return RangeResult.None
        val spec = header.substring(6).trim().substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeResult.None
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()

        return try {
            if (startStr.isEmpty()) {
                if (endStr.isEmpty() || totalLength < 0L) return RangeResult.Unsatisfiable
                val suffixLen = endStr.toLong()
                if (suffixLen <= 0L) return RangeResult.Unsatisfiable
                val start = maxOf(0L, totalLength - suffixLen)
                RangeResult.Range(start, totalLength - 1L)
            } else {
                val start = startStr.toLong()
                if (start < 0L || (totalLength >= 0L && start >= totalLength)) {
                    return RangeResult.Unsatisfiable
                }
                val end = if (endStr.isEmpty()) {
                    if (totalLength >= 0L) totalLength - 1L else Long.MAX_VALUE
                } else {
                    val requestedEnd = endStr.toLong()
                    if (requestedEnd < start) return RangeResult.Unsatisfiable
                    if (totalLength >= 0L) minOf(requestedEnd, totalLength - 1L) else requestedEnd
                }
                RangeResult.Range(start, end)
            }
        } catch (_: NumberFormatException) {
            RangeResult.None
        }
    }

    private fun parseEntryId(rawTarget: String): Long? {
        val path = rawTarget.substringBefore('?').trimStart('/')
        val idSegment = path.substringBefore('/')
        return idSegment.toLongOrNull()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                val len = sb.length
                if (len > 0 && sb[len - 1] == '\r') sb.setLength(len - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun writeSimpleResponse(output: BufferedOutputStream, status: String) {
        val resp = "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(resp.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun closeQuietly(closeable: Closeable?) {
        if (closeable == null) return
        try {
            closeable.close()
        } catch (_: Exception) {
        }
    }

    private class DownstreamClosedException(cause: Throwable) : IOException(cause)

    companion object {
        private const val TAG = "LocalContentProxy"
        private const val IO_BUFFER_SIZE = 128 * 1024
        private const val MAX_RETRIES = 8

        private val LOCAL_AUTHORITIES = setOf(
            "media",
            "downloads",
            "com.android.externalstorage.documents",
            "com.android.providers.downloads.documents",
            "com.android.providers.media.documents"
        )

        fun isLikelyLocalAuthority(authority: String?): Boolean {
            return authority != null && authority in LOCAL_AUTHORITIES
        }
    }
}
