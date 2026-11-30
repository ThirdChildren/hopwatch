// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

import dev.hopwatch.engine.mobile.Controller
import dev.hopwatch.engine.mobile.EventSink
import dev.hopwatch.engine.mobile.Mobile

/**
 * [EngineBinding] backed by the gomobile classes in `engine.aar`. The first call
 * loads `libgojni.so` (static initializer of `Mobile`).
 *
 * This module only compiles against `engine.aar`; the app module packages it.
 */
public object GomobileEngineBinding : EngineBinding {
    override fun version(): String = Mobile.version()

    override fun isRunning(): Boolean = Mobile.isRunning()

    override fun start(
        tunFd: Int,
        configJson: String,
        controller: EngineController,
        sink: EngineEventSink,
    ) {
        goCall { Mobile.start(tunFd, configJson, ControllerAdapter(controller), EventSinkAdapter(sink)) }
    }

    override fun stop() {
        goCall { Mobile.stop() }
    }

    override fun onNetworkChanged() {
        goCall { Mobile.onNetworkChanged() }
    }

    override fun updateConfig(configJson: String) {
        goCall { Mobile.updateConfig(configJson) }
    }

    override fun loadGeoDb(
        kind: String,
        path: String,
    ): String = goCall { Mobile.loadGeoDB(kind, path) }

    override fun lookupGeo(ipsJson: String): String = Mobile.lookupGeo(ipsJson)

    override fun stats(): String = Mobile.stats()

    // gomobile maps every Go error to a checked java.lang.Exception.
    private inline fun <T> goCall(block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            throw EngineException(e.message, e)
        }

    private class ControllerAdapter(
        private val delegate: EngineController,
    ) : Controller {
        override fun protect(fd: Int): Boolean = delegate.protect(fd)

        override fun ownerUID(
            proto: Int,
            srcIP: String,
            srcPort: Int,
            dstIP: String,
            dstPort: Int,
        ): Int = delegate.ownerUid(proto, srcIP, srcPort, dstIP, dstPort)
    }

    private class EventSinkAdapter(
        private val delegate: EngineEventSink,
    ) : EventSink {
        override fun onEvents(payload: ByteArray) = delegate.onEvents(payload)
    }
}
