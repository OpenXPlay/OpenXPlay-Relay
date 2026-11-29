// SPDX-FileCopyrightText: 2026 OpenXPlay.org
// SPDX-License-Identifier: AGPL-3.0-only
// Created by riko chen on 2026-11-02
package org.openxplay.direlay.carlife

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import org.openxplay.stream.carlife.CarlifeOutput
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Schedules the next inventory sweep; the returned handle cancels it. */
internal fun interface CarlifeSweepTimer {
    fun schedule(task: Runnable): Closeable
}

/** Android supplies the accessory role; Stream owns all CarLife bytes and channel multiplexing. */
class AndroidCarlifeAccessory internal constructor(
    context: Context,
    private val attach: (InputStream, OutputStream, Closeable) -> Closeable,
    sweepTimer: CarlifeSweepTimer?,
    private val report: (String) -> Unit,
) : Closeable {
    constructor(context: Context, output: CarlifeOutput, report: (String) -> Unit = {}) :
        this(context, output::attachAccessory, null, report)

    private val context = context.applicationContext
    private val manager = this.context.getSystemService(UsbManager::class.java)
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "carlife-accessory").apply { isDaemon = true }
    }
    // Attach intents reach only a foreground activity, and a head unit can restart CarLife
    // without a detach, so the inventory is swept again while no lease is live.
    private val timer = sweepTimer ?: CarlifeSweepTimer { task ->
        val future = worker.schedule(task, SWEEP_INTERVAL_MS, TimeUnit.MILLISECONDS)
        Closeable { future.cancel(false) }
    }
    @Volatile private var sweep: Closeable? = null
    private val lifecycle = AccessoryAttachment<UsbAccessory>()
    private val permissionAction = "${this.context.packageName}.CARLIFE_USB_PERMISSION"
    private var registered = false
    private var permission: PendingIntent? = null
    private var requested: UsbAccessory? = null
    private var lastObservation: String? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The detach extra identifies the old lease. A new open still requires live inventory and permission.
            when (intent.action) {
                permissionAction -> refresh(permissionResult = true)
                UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> refresh(permissionResult = false, attached = true)
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> refresh(permissionResult = false, detached = detachedAccessory(intent))
            }
        }
    }

    /** Call after attaching the output to its hub. No USB I/O runs on the caller's thread. */
    @Synchronized
    fun start() {
        if (registered || lifecycle.closed) return
        val filter = IntentFilter().apply {
            addAction(permissionAction)
            addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") context.registerReceiver(receiver, filter)
        registered = true
        permission = PendingIntent.getBroadcast(context, 0,
            Intent(permissionAction).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        refresh()
    }

    /** Activity attach intents and resumes request an inventory scan, never USB I/O on the UI thread. */
    fun refresh() = refresh(permissionResult = false)

    @Suppress("DEPRECATION")
    private fun detachedAccessory(intent: Intent): UsbAccessory? =
        if (Build.VERSION.SDK_INT >= 34) intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        else intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)

    @Synchronized
    private fun refresh(permissionResult: Boolean, detached: UsbAccessory? = null, attached: Boolean = false) {
        if (!registered || lifecycle.closed) return
        submit {
            if (attached) observe("usb_attached")
            if (detached != null) {
                if (requested == detached) requested = null
                if (lifecycle.contains(detached) && lifecycle.clear()) report("usb_detached")
            }
            reconcile(permissionResult)
        }
    }

    /** The streams of the lease opened at [generation] closed: the session ended with or without a detach. */
    private fun streamsClosed(generation: Long) {
        // Wait for the next sweep instead of reopening at once, so a head unit that ends every
        // session immediately is retried at the sweep interval rather than in a tight loop.
        submit(scan = false) {
            if (lifecycle.release(generation)) {
                lastObservation = "usb_lease_lost"
                report("usb_lease_lost")
            }
        }
    }

    private fun submit(scan: Boolean = true, work: () -> Unit) {
        try {
            worker.execute {
                if (lifecycle.closed) return@execute
                runCatching { work() }.onFailure { failure ->
                    observe("usb_error:${failure.javaClass.simpleName}")
                }
                if (scan || !lifecycle.live) rearm()
            }
        } catch (_: RejectedExecutionException) {
            // A broadcast or stream teardown can race shutdown.
        }
    }

    private fun rearm() {
        sweep?.close()
        sweep = if (lifecycle.closed || lifecycle.live) null else timer.schedule { refresh() }
    }

    private fun observe(message: String) {
        if (lastObservation != message) {
            lastObservation = message
            report(message)
        }
    }

    private fun reconcile(permissionResult: Boolean) {
        val usb = manager ?: run { observe("usb_scan state=no_manager"); return }
        val accessories = usb.accessoryList.orEmpty()
        val accessory = accessories.firstOrNull {
            carlifeAccessoryMatches(it.manufacturer, it.model)
        }
        if (accessory == null) {
            requested = null
            if (lifecycle.clear()) report("usb_detached")
            observe("usb_scan state=${if (accessories.isEmpty()) "absent" else "descriptor_mismatch"} count=${accessories.size}")
            return
        }
        if (lifecycle.contains(accessory)) return
        lifecycle.clear()
        if (!usb.hasPermission(accessory)) {
            if (requested != accessory) {
                requested = accessory
                permission?.let { usb.requestPermission(accessory, it) }
                observe("usb_permission")
            } else if (permissionResult) {
                observe("usb_permission_denied")
            }
            return
        }
        val generation = lifecycle.generation()
        val descriptor = try { usb.openAccessory(accessory) } catch (_: SecurityException) {
            // A detach revoked the grant while the old entry is still listed; ask again next sweep.
            requested = null
            observe("usb_permission_revoked")
            return
        } ?: run {
            observe("usb_unavailable")
            return
        }
        val streams = try { AccessoryStreams(descriptor) { streamsClosed(generation) } }
            catch (failure: Exception) { descriptor.close(); throw failure }
        try {
            if (!lifecycle.isCurrent(generation)) {
                streams.close()
                return
            }
            val attachment = attach(streams.input, streams.output, streams)
            val lease = Closeable {
                runCatching { attachment.close() }
                streams.close()
            }
            if (lifecycle.install(accessory, generation, lease)) {
                lastObservation = "usb_connected"
                report("usb_connected")
            }
        } catch (failure: Exception) {
            streams.close()
            throw failure
        }
    }

    @Synchronized
    override fun close() {
        lifecycle.close()
        sweep?.close()
        sweep = null
        if (registered) runCatching { context.unregisterReceiver(receiver) }
        registered = false
        permission?.cancel()
        permission = null
        worker.shutdownNow()
    }
}

private const val SWEEP_INTERVAL_MS = 3_000L

internal fun carlifeAccessoryMatches(manufacturer: String?, model: String?): Boolean =
    manufacturer == "Baidu" && model == "CarLife"

// Android drops a transfer's unread remainder; framing must consume a buffered byte stream.
internal fun bufferAccessoryInput(input: InputStream): InputStream = BufferedInputStream(input, 16_384)

/** Each direction owns a duplicate, so closing a stream cannot close a reused descriptor number. */
private class AccessoryStreams(
    private val descriptor: ParcelFileDescriptor,
    private val onClosed: () -> Unit,
) : Closeable {
    val input = bufferAccessoryInput(
        ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(descriptor.fileDescriptor)))
    val output = try {
        ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(descriptor.fileDescriptor))
    } catch (failure: Exception) {
        input.close()
        throw failure
    }
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    // No monitor is held while closing: the reader thread can end the session during this teardown.
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { descriptor.close() }
        runCatching { input.close() }
        runCatching { output.close() }
        onClosed()
    }
}
