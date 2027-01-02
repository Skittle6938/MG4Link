/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.network

import android.annotation.SuppressLint
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.net.Socket
import java.net.SocketImpl

/** Detect a vanished peer, without treating a legitimately idle CarPlay screen as a failure. */
internal object TcpLiveness {
    // Linux UAPI <linux/tcp.h>; Android's SDK omits TCP_KEEP* and added TCP_USER_TIMEOUT only in API 29.
    internal const val TCP_KEEPIDLE = 4
    internal const val TCP_KEEPINTVL = 5
    internal const val TCP_KEEPCNT = 6
    internal const val TCP_USER_TIMEOUT = 18

    internal const val KEEP_IDLE_SECONDS = 10
    internal const val KEEP_INTERVAL_SECONDS = 3
    internal const val KEEP_COUNT = 3
    internal const val USER_TIMEOUT_MILLIS = 20_000

    fun configure(socket: Socket, diagnostic: (String) -> Unit) {
        socket.keepAlive = true
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ParcelFileDescriptor.fromSocket(socket).use { duplicate ->
                    applyTcpKeepAliveOptions(duplicate.fileDescriptor, diagnostic)
                }
            } else {
                // Before API 29, ParcelFileDescriptor.fromSocket() wraps the live socket FD without
                // dup(), so closing or GC-finalizing it would kill the socket. Borrow the Socket's
                // FileDescriptor directly to apply Linux TCP keepalive sockopts on Android 9 (MG4).
                val fd = extractSocketFileDescriptor(socket)
                if (fd != null && fd.valid()) {
                    applyTcpKeepAliveOptions(fd, diagnostic)
                } else {
                    diagnostic("TCP peer health tuning unavailable: FileDescriptor not accessible")
                }
            }
        } catch (failure: Throwable) {
            diagnostic("TCP peer health tuning unavailable: ${failure.javaClass.simpleName}")
        }
    }

    private fun applyTcpKeepAliveOptions(fd: FileDescriptor, diagnostic: (String) -> Unit) {
        Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, KEEP_IDLE_SECONDS)
        Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, KEEP_INTERVAL_SECONDS)
        Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, KEEP_COUNT)
        val userTimeoutApplied = runCatching {
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_USER_TIMEOUT, USER_TIMEOUT_MILLIS)
            true
        }.getOrDefault(false)
        val deadlineSuffix = if (userTimeoutApplied) " deadline=${USER_TIMEOUT_MILLIS}ms" else ""
        diagnostic(
            "TCP peer health enabled idle=${KEEP_IDLE_SECONDS}s interval=${KEEP_INTERVAL_SECONDS}s " +
                "count=${KEEP_COUNT}${deadlineSuffix}; no video-idle timeout",
        )
    }

    // Invoked only on API < 29 (MG4 runs Android 9 / API 28), where ParcelFileDescriptor.fromSocket
    // wraps the live socket FD without dup() and cannot be safely closed or finalized.
    @SuppressLint("SoonBlockedPrivateApi", "DiscouragedPrivateApi")
    internal fun extractSocketFileDescriptor(socket: Socket): FileDescriptor? {
        if (Build.VERSION.SDK_INT >= 29) return null
        runCatching {
            val method = Socket::class.java.getMethod("getFileDescriptor\$")
            (method.invoke(socket) as? FileDescriptor)?.let { return it }
        }
        runCatching {
            val getImpl = Socket::class.java.getDeclaredMethod("getImpl").apply { isAccessible = true }
            val impl = getImpl.invoke(socket) ?: return@runCatching
            val getFd = SocketImpl::class.java.getDeclaredMethod("getFileDescriptor").apply { isAccessible = true }
            (getFd.invoke(impl) as? FileDescriptor)?.let { return it }
        }
        return null
    }
}
