package com.example.drumpad

import android.content.Context
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.os.Handler
import android.os.Looper

class MidiOut(ctx: Context) {
    private val mgr: MidiManager? = try {
        ctx.getSystemService(Context.MIDI_SERVICE) as? MidiManager
    } catch (e: Throwable) {
        null
    }
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var port: MidiInputPort? = null

    private val notes = intArrayOf(49, 55, 57, 51, 48, 40, 46, 42, 38, 41, 36, 36, 46)

    fun connect() {
        val m = mgr ?: return
        try {
            m.devices.forEach { open(it) }
            m.registerDeviceCallback(object : MidiManager.DeviceCallback() {
                override fun onDeviceAdded(d: MidiDeviceInfo) { open(d) }
                override fun onDeviceRemoved(d: MidiDeviceInfo) { port = null }
            }, h)
        } catch (e: Throwable) {
        }
    }

    private fun open(info: MidiDeviceInfo) {
        try {
            val m = mgr ?: return
            if (info.inputPortCount == 0 || port != null) return
            m.openDevice(info, { dev ->
                try {
                    if (port == null) port = dev?.openInputPort(0)
                } catch (e: Throwable) {
                }
            }, h)
        } catch (e: Throwable) {
        }
    }

    fun hit(padId: Int, velocity: Int = 110) {
        val p = port ?: return
        val n = notes.getOrNull(padId) ?: return
        try {
            p.send(byteArrayOf(0x99.toByte(), n.toByte(), velocity.toByte()), 0, 3)
            h.postDelayed({
                try { p.send(byteArrayOf(0x89.toByte(), n.toByte(), 0), 0, 3) } catch (e: Throwable) {}
            }, 100)
        } catch (e: Throwable) {
        }
    }

    fun close() {
        try { port?.close() } catch (e: Throwable) {}
        port = null
    }
}
