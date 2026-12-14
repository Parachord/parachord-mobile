package com.parachord.android.car

import android.car.Car
import android.car.drivingstate.CarUxRestrictions
import android.car.drivingstate.CarUxRestrictionsManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarDrivingExitGuardTest {

    private fun lifecycleOwner(initialState: Lifecycle.State = Lifecycle.State.CREATED): Pair<LifecycleOwner, LifecycleRegistry> {
        lateinit var registry: LifecycleRegistry
        val owner = object : LifecycleOwner {
            override val lifecycle: Lifecycle get() = registry
        }
        registry = LifecycleRegistry.createUnsafe(owner)
        if (initialState == Lifecycle.State.DESTROYED) {
            registry.currentState = Lifecycle.State.CREATED
        }
        registry.currentState = initialState
        return owner to registry
    }

    @Test
    fun `non-automotive device never invokes observer factory`() {
        val (_, lifecycle) = lifecycleOwner()
        var factoryCalled = false
        var exitCalls = 0

        val sub = CarDrivingExitGuard.attach(
            lifecycle = lifecycle,
            isAutomotive = false,
            observerFactory = {
                factoryCalled = true
                UxRestrictionsSubscription {}
            },
            onDrivingRestricted = { exitCalls++ },
        )

        assertNull(sub)
        assertFalse(factoryCalled)
        assertEquals(0, exitCalls)
    }

    @Test
    fun `observer restriction invokes exit callback at most once and lifecycle destroy releases`() {
        val (_, lifecycle) = lifecycleOwner()
        var trigger: (() -> Unit)? = null
        var releaseCount = 0
        var exitCalls = 0

        val sub = CarDrivingExitGuard.attach(
            lifecycle = lifecycle,
            isAutomotive = true,
            observerFactory = { onRestricted ->
                trigger = onRestricted
                UxRestrictionsSubscription { releaseCount++ }
            },
            onDrivingRestricted = { exitCalls++ },
        )

        assertNotNull(sub)
        assertEquals(0, exitCalls)
        assertEquals(0, releaseCount)

        // Driving begins: fires exit callback once even if signalled repeatedly.
        trigger!!.invoke()
        trigger!!.invoke()
        assertEquals(1, exitCalls)

        // Activity destroys: releases subscription exactly once.
        lifecycle.currentState = Lifecycle.State.DESTROYED
        assertEquals(1, releaseCount)
    }

    @Test
    fun `restriction after destroy is ignored`() {
        val (_, lifecycle) = lifecycleOwner()
        var trigger: (() -> Unit)? = null
        var releaseCount = 0
        var exitCalls = 0

        CarDrivingExitGuard.attach(
            lifecycle = lifecycle,
            isAutomotive = true,
            observerFactory = { onRestricted ->
                trigger = onRestricted
                UxRestrictionsSubscription { releaseCount++ }
            },
            onDrivingRestricted = { exitCalls++ },
        )

        lifecycle.currentState = Lifecycle.State.DESTROYED
        assertEquals(1, releaseCount)

        trigger!!.invoke()
        assertEquals(0, exitCalls)
    }

    @Test
    fun `observer factory throwing is swallowed safely`() {
        val (_, lifecycle) = lifecycleOwner()
        var exitCalls = 0

        val sub = CarDrivingExitGuard.attach(
            lifecycle = lifecycle,
            isAutomotive = true,
            observerFactory = { throw NoClassDefFoundError("android/car/Car") },
            onDrivingRestricted = { exitCalls++ },
        )

        assertNull(sub)
        assertEquals(0, exitCalls)
    }

    @Test
    fun `session exits immediately when currentCarUxRestrictions already requires distraction optimization`() {
        val car = mockk<Car>(relaxed = true)
        val manager = mockk<CarUxRestrictionsManager>(relaxed = true)
        val restricted = mockk<CarUxRestrictions> {
            every { isRequiresDistractionOptimization } returns true
        }
        every { car.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE) } returns manager
        every { manager.currentCarUxRestrictions } returns restricted

        var exitCalls = 0
        val session = AndroidCarUxRestrictionsObserver.Session { exitCalls++ }
        session.attachCar(car)
        session.onCarLifecycleChanged(car, true)

        assertEquals(1, exitCalls)
        // Listener is registered before querying currentCarUxRestrictions (no TOCTOU window).
        verify(exactly = 1) { manager.registerListener(any()) }

        session.release()
        verify(exactly = 1) { manager.unregisterListener() }
        verify(exactly = 1) { car.disconnect() }
    }

    @Test
    fun `session registers listener when parked and exits on transition to driving`() {
        val car = mockk<Car>(relaxed = true)
        val manager = mockk<CarUxRestrictionsManager>(relaxed = true)
        val parked = mockk<CarUxRestrictions> {
            every { isRequiresDistractionOptimization } returns false
        }
        val driving = mockk<CarUxRestrictions> {
            every { isRequiresDistractionOptimization } returns true
        }
        val listenerSlot = slot<CarUxRestrictionsManager.OnUxRestrictionsChangedListener>()
        every { car.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE) } returns manager
        every { manager.currentCarUxRestrictions } returns parked
        every { manager.registerListener(capture(listenerSlot)) } returns Unit

        var exitCalls = 0
        val session = AndroidCarUxRestrictionsObserver.Session { exitCalls++ }
        session.attachCar(car)
        session.onCarLifecycleChanged(car, true)

        assertEquals(0, exitCalls)
        assertTrue(listenerSlot.isCaptured)

        // Staying parked does not exit.
        listenerSlot.captured.onUxRestrictionsChanged(parked)
        assertEquals(0, exitCalls)

        // Shifting into Drive exits.
        listenerSlot.captured.onUxRestrictionsChanged(driving)
        assertEquals(1, exitCalls)

        session.release()
        verify(exactly = 1) { manager.unregisterListener() }
        verify(exactly = 1) { car.disconnect() }
    }

    @Test
    fun `session release before car ready disconnects when late lifecycle callback arrives`() {
        val car = mockk<Car>(relaxed = true)
        var exitCalls = 0
        val session = AndroidCarUxRestrictionsObserver.Session { exitCalls++ }

        session.release()
        session.onCarLifecycleChanged(car, true)

        assertEquals(0, exitCalls)
        verify(exactly = 0) { car.getCarManager(any<String>()) }
        verify(exactly = 1) { car.disconnect() }
    }

    @Test
    fun `session handles CarService disconnect and reconnect`() {
        val car = mockk<Car>(relaxed = true)
        val manager = mockk<CarUxRestrictionsManager>(relaxed = true)
        val parked = mockk<CarUxRestrictions> {
            every { isRequiresDistractionOptimization } returns false
        }
        val driving = mockk<CarUxRestrictions> {
            every { isRequiresDistractionOptimization } returns true
        }
        every { car.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE) } returns manager
        every { manager.currentCarUxRestrictions } returnsMany listOf(parked, driving)

        var exitCalls = 0
        val session = AndroidCarUxRestrictionsObserver.Session { exitCalls++ }
        session.attachCar(car)
        session.onCarLifecycleChanged(car, true)
        assertEquals(0, exitCalls)

        // CarService crashes / disconnects.
        session.onCarLifecycleChanged(car, false)
        // CarService reconnects while driving.
        session.onCarLifecycleChanged(car, true)
        assertEquals(1, exitCalls)

        session.release()
        verify(exactly = 1) { car.disconnect() }
    }

    @Test
    fun `already destroyed lifecycle returns null without invoking observer factory`() {
        val (_, lifecycle) = lifecycleOwner(initialState = Lifecycle.State.DESTROYED)
        var factoryCalled = false

        val sub = CarDrivingExitGuard.attach(
            lifecycle = lifecycle,
            isAutomotive = true,
            observerFactory = {
                factoryCalled = true
                UxRestrictionsSubscription {}
            },
            onDrivingRestricted = {},
        )

        assertNull(sub)
        assertFalse(factoryCalled)
    }

    @Test
    fun `attachCar after release disconnects immediately`() {
        val car = mockk<Car>(relaxed = true)
        val session = AndroidCarUxRestrictionsObserver.Session {}

        session.release()
        session.attachCar(car)

        verify(exactly = 1) { car.disconnect() }
    }

    @Test
    fun `currentCarUxRestrictions throwing still leaves live listener registered`() {
        val car = mockk<Car>(relaxed = true)
        val manager = mockk<CarUxRestrictionsManager>(relaxed = true)
        val driving = mockk<CarUxRestrictions> {
            every { isRequiresDistractionOptimization } returns true
        }
        val listenerSlot = slot<CarUxRestrictionsManager.OnUxRestrictionsChangedListener>()
        every { car.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE) } returns manager
        every { manager.registerListener(capture(listenerSlot)) } returns Unit
        every { manager.currentCarUxRestrictions } throws RuntimeException("binder hiccup")

        var exitCalls = 0
        val session = AndroidCarUxRestrictionsObserver.Session { exitCalls++ }
        session.attachCar(car)
        session.onCarLifecycleChanged(car, true)

        assertEquals(0, exitCalls)
        assertTrue(listenerSlot.isCaptured)

        listenerSlot.captured.onUxRestrictionsChanged(driving)
        assertEquals(1, exitCalls)

        session.release()
        verify(exactly = 1) { manager.unregisterListener() }
        verify(exactly = 1) { car.disconnect() }
    }
}
