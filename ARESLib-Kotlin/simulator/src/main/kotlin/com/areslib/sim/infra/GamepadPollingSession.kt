package com.areslib.sim.infra

import org.lwjgl.glfw.GLFW.glfwInit
import org.lwjgl.glfw.GLFW.glfwTerminate

internal interface GlfwLifecycleBackend {
    fun initialize(): Boolean
    fun terminate()
}

internal class GlfwLifecycleCoordinator(private val backend: GlfwLifecycleBackend) {
    internal class Lease internal constructor(internal val generation: Long) {
        internal var released = false
    }

    private var generation = 0L
    private var activeLeases = 0

    @Synchronized
    fun acquire(): Lease? {
        if (activeLeases == 0) {
            if (!backend.initialize()) return null
            generation++
        }
        activeLeases++
        return Lease(generation)
    }

    @Synchronized
    fun release(lease: Lease) {
        if (lease.released) return
        check(lease.generation == generation && activeLeases > 0) {
            "GLFW lease belongs to an inactive runtime generation"
        }
        lease.released = true
        activeLeases--
        if (activeLeases == 0) backend.terminate()
    }
}

internal fun interface SimGamepadPollingLoop {
    fun run(shouldContinue: () -> Boolean, onRepaint: () -> Unit)
}

internal val sharedGlfwLifecycle = GlfwLifecycleCoordinator(object : GlfwLifecycleBackend {
    override fun initialize(): Boolean = glfwInit()
    override fun terminate() = glfwTerminate()
})

/** Owns one optional polling worker and releases its GLFW lease only after polling stops. */
internal class GamepadPollingSession(
    private val glfwLifecycle: GlfwLifecycleCoordinator,
    private val loop: SimGamepadPollingLoop,
    private val stopTimeoutMs: Long,
) : AutoCloseable {
    private val pollingLock = Any()
    @Volatile private var polling = false
    @Volatile private var pollingThread: Thread? = null

    fun start(onRepaint: () -> Unit) {
        synchronized(pollingLock) {
            if (pollingThread?.isAlive == true || polling) return
            val lease = glfwLifecycle.acquire()
            if (lease == null) {
                println("Failed to initialize GLFW. Gamepad support disabled.")
                return
            }
            polling = true
            val worker = Thread({
                try {
                    loop.run({ polling }, onRepaint)
                } finally {
                    polling = false
                    glfwLifecycle.release(lease)
                    synchronized(pollingLock) {
                        if (pollingThread === Thread.currentThread()) pollingThread = null
                    }
                }
            }, "ARES-SimGamepad-Poller").apply {
                isDaemon = true
            }
            pollingThread = worker
            try {
                worker.start()
            } catch (failure: Throwable) {
                pollingThread = null
                polling = false
                glfwLifecycle.release(lease)
                throw failure
            }
        }
    }

    override fun close() {
        val worker = synchronized(pollingLock) {
            polling = false
            pollingThread
        }
        worker?.interrupt()
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(stopTimeoutMs)
                check(!worker.isAlive) { "Simulator gamepad polling thread did not terminate" }
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw failure
            }
        }
    }
}
