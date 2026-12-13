package com.parachord.android.car

import android.car.Car
import android.car.drivingstate.CarUxRestrictions
import android.car.drivingstate.CarUxRestrictionsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.annotation.Keep
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cleanly finishes a parked-only Activity ([com.parachord.android.ui.ParachordActivity],
 * [com.parachord.android.websession.WebSessionSignInActivity]) on Android Automotive OS
 * when UX restrictions require distraction optimization (the vehicle shifts out of Park).
 *
 * Neither activity declares `distractionOptimized`, so AAOS already blocks starting them
 * while driving; however, when an activity is open while parked and the driver shifts into
 * Drive, some AAOS head units (e.g. Volvo EX90) flicker `ActivityBlockingActivity` black
 * and back instead of cleanly dismissing the parked UI. Following Android for Cars guidance,
 * listening to `CarUxRestrictionsManager` and calling `finish()` whenever
 * `isRequiresDistractionOptimization` is `true` exits back to Media Center cleanly.
 *
 * On non-automotive devices (`FEATURE_AUTOMOTIVE == false`), [attach] returns immediately
 * without referencing or loading any `android.car.*` class, so phones never pay class
 * verification cost or risk `NoClassDefFoundError`.
 */
object CarDrivingExitGuard {

    private const val TAG = "CarDrivingExitGuard"

    /**
     * Attaches the guard to [activity] on AAOS devices. Automatically releases the
     * `Car` connection when [activity]'s lifecycle reaches `DESTROYED`.
     */
    fun attach(activity: ComponentActivity) {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) return
        attach(
            lifecycle = activity.lifecycle,
            isAutomotive = true,
            observerFactory = UxRestrictionsObserverFactory { onRestricted ->
                AndroidCarUxRestrictionsObserver.start(activity, onRestricted)
            },
            onDrivingRestricted = {
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        activity.finish()
                    }
                }
            },
        )
    }

    internal fun attach(
        lifecycle: Lifecycle,
        isAutomotive: Boolean,
        observerFactory: UxRestrictionsObserverFactory,
        onDrivingRestricted: () -> Unit,
    ): UxRestrictionsSubscription? {
        if (!isAutomotive) return null
        if (lifecycle.currentState == Lifecycle.State.DESTROYED) return null

        val triggered = AtomicBoolean(false)
        val released = AtomicBoolean(false)

        val subscription = try {
            observerFactory.start {
                if (!released.get() && triggered.compareAndSet(false, true)) {
                    onDrivingRestricted()
                }
            }
        } catch (t: Throwable) {
            // Never crash startup on OEM ROMs or emulators where android.car is missing
            // or CarService refuses a connection.
            Log.w(TAG, "Unable to attach CarUxRestrictions observer", t)
            null
        } ?: return null

        val releaseOnce = UxRestrictionsSubscription {
            if (released.compareAndSet(false, true)) {
                try {
                    subscription.release()
                } catch (t: Throwable) {
                    Log.w(TAG, "Error releasing CarUxRestrictions observer", t)
                }
            }
        }

        if (lifecycle.currentState == Lifecycle.State.DESTROYED) {
            releaseOnce.release()
            return releaseOnce
        }

        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    owner.lifecycle.removeObserver(this)
                    releaseOnce.release()
                }
            },
        )
        return releaseOnce
    }
}

internal fun interface UxRestrictionsSubscription {
    fun release()
}

internal fun interface UxRestrictionsObserverFactory {
    fun start(onDrivingRestricted: () -> Unit): UxRestrictionsSubscription?
}

/**
 * Isolated `android.car.*` adapter — only loaded when `PackageManager.FEATURE_AUTOMOTIVE`
 * is `true`, keeping `android.car` types out of [CarDrivingExitGuard] and activity bytecode.
 *
 * Kept via `@Keep` and `proguard-rules.pro` so R8 cannot merge or inline `android.car.*`
 * references back into phone startup paths (`ParachordActivity`, `WebSessionSignInActivity`,
 * or `CarDrivingExitGuard`).
 */
@Keep
internal object AndroidCarUxRestrictionsObserver {

    private const val TAG = "CarDrivingExitGuard"

    @Keep
    fun start(context: Context, onDrivingRestricted: () -> Unit): UxRestrictionsSubscription? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val session = Session(onDrivingRestricted)
        // Use applicationContext so Car never retains an Activity reference; on multi-display
        // vehicles this observes DEFAULT_DISPLAY (the driver display), which is the deliberate
        // leak-safety tradeoff for parked-only settings/sign-in screens.
        val carContext = context.applicationContext
        val isApi30Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val car = if (isApi30Plus) {
            // 4-arg Car.createCar(..., CAR_WAIT_TIMEOUT_DO_NOT_WAIT, listener) is public on API 30+
            // and binds asynchronously without blocking the main thread.
            Car.createCar(
                carContext,
                null,
                Car.CAR_WAIT_TIMEOUT_DO_NOT_WAIT,
                session::onCarLifecycleChanged,
            ) ?: return null
        } else {
            // Android 10 (API 29) AAOS: 1-arg Car.createCar connects synchronously.
            Car.createCar(carContext) ?: return null
        }
        session.attachCar(car)
        if (!isApi30Plus) {
            session.onCarLifecycleChanged(car, true)
        }
        return UxRestrictionsSubscription { session.release() }
    }

    /**
     * Manages a single `Car` + `CarUxRestrictionsManager` lifecycle. Separated from
     * `Car.createCar` so unit tests can exercise readiness transitions, immediate
     * restriction checks, live listener updates, CarService reconnects, and cleanup.
     */
    internal class Session(
        private val onDrivingRestricted: () -> Unit,
    ) {
        private var car: Car? = null
        private var manager: CarUxRestrictionsManager? = null
        private var released = false

        @Synchronized
        fun attachCar(car: Car) {
            if (released) {
                disconnectQuietly(car)
                return
            }
            this.car = car
        }

        fun onCarLifecycleChanged(car: Car, ready: Boolean) {
            var shouldExit = false
            synchronized(this) {
                if (released) {
                    disconnectQuietly(car)
                    return
                }
                this.car = car
                if (!ready) {
                    manager = null
                    return
                }
                val uxManager = try {
                    car.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE) as? CarUxRestrictionsManager
                } catch (t: Throwable) {
                    Log.w(TAG, "Unable to obtain CarUxRestrictionsManager", t)
                    null
                } ?: return

                // Avoid double-registering if CarService signals ready twice without a disconnect.
                unregisterQuietly(manager)
                manager = null

                // Register the listener BEFORE reading currentCarUxRestrictions so a
                // parked -> driving transition occurring between the two calls cannot be
                // missed (TOCTOU). CarDrivingExitGuard deduplicates at-most-once firing.
                try {
                    uxManager.registerListener { restrictions ->
                        if (requiresExit(restrictions)) {
                            onDrivingRestricted()
                        }
                    }
                    manager = uxManager
                } catch (t: Throwable) {
                    Log.w(TAG, "Unable to register CarUxRestrictions listener", t)
                }

                val current = try {
                    uxManager.currentCarUxRestrictions
                } catch (t: Throwable) {
                    Log.w(TAG, "Unable to read current CarUxRestrictions", t)
                    null
                }
                if (requiresExit(current)) {
                    shouldExit = true
                }
            }
            if (shouldExit) {
                onDrivingRestricted()
            }
        }

        @Synchronized
        fun release() {
            if (released) return
            released = true
            unregisterQuietly(manager)
            manager = null
            val currentCar = car
            car = null
            disconnectQuietly(currentCar)
        }

        private fun unregisterQuietly(uxManager: CarUxRestrictionsManager?) {
            if (uxManager == null) return
            try {
                uxManager.unregisterListener()
            } catch (t: Throwable) {
                Log.w(TAG, "Error unregistering CarUxRestrictions listener", t)
            }
        }

        private fun disconnectQuietly(car: Car?) {
            if (car == null) return
            try {
                // Always call disconnect() even if still connecting so pending
                // CarService bindings are released when the activity closes early.
                car.disconnect()
            } catch (t: Throwable) {
                Log.w(TAG, "Error disconnecting Car", t)
            }
        }
    }

    internal fun requiresExit(restrictions: CarUxRestrictions?): Boolean =
        restrictions?.isRequiresDistractionOptimization == true
}
