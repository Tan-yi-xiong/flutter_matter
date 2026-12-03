package com.tyx.flutter_matter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ManagedCallbackLeaseTest {
    @Test
    fun synchronousErrorWithoutDone_clearsHandleExactlyOnce() {
        val fixture = LeaseFixture()

        fixture.lease.beginNativeCall()
        fixture.lease.recordError()
        fixture.lease.finishNativeCall()

        assertEquals(listOf(42L), fixture.clearedHandles)
        assertEquals(0, fixture.quarantined.size)
    }

    @Test
    fun synchronousErrorFollowedByDone_doesNotClearHandle() {
        val fixture = LeaseFixture()

        fixture.lease.beginNativeCall()
        fixture.lease.recordError()
        fixture.lease.recordDone()
        fixture.lease.finishNativeCall()

        assertEquals(emptyList(), fixture.clearedHandles)
        assertEquals(0, fixture.quarantined.size)
    }

    @Test
    fun asynchronousErrorAfterNativeCall_doesNotClearHandle() {
        val fixture = LeaseFixture()

        fixture.lease.beginNativeCall()
        fixture.lease.finishNativeCall()
        fixture.lease.recordError()

        assertEquals(emptyList(), fixture.clearedHandles)
        assertEquals(0, fixture.quarantined.size)
    }

    @Test
    fun normalDone_doesNotClearHandle() {
        val fixture = LeaseFixture()

        fixture.lease.beginNativeCall()
        fixture.lease.recordDone()
        fixture.lease.finishNativeCall()

        assertEquals(emptyList(), fixture.clearedHandles)
        assertEquals(0, fixture.quarantined.size)
    }

    @Test
    fun repeatedErrorAndDone_areIdempotent() {
        val fixture = LeaseFixture()

        fixture.lease.beginNativeCall()
        fixture.lease.recordError()
        fixture.lease.recordError()
        fixture.lease.recordDone()
        fixture.lease.recordDone()
        fixture.lease.finishNativeCall()
        fixture.lease.finishNativeCall()

        assertEquals(emptyList(), fixture.clearedHandles)
        assertEquals(0, fixture.quarantined.size)
    }

    @Test
    fun repeatedSynchronousError_clearsHandleOnlyOnce() {
        val fixture = LeaseFixture()

        fixture.lease.beginNativeCall()
        fixture.lease.recordError()
        fixture.lease.recordError()
        fixture.lease.finishNativeCall()
        fixture.lease.finishNativeCall()

        assertEquals(listOf(42L), fixture.clearedHandles)
        assertEquals(0, fixture.quarantined.size)
    }

    @Test
    fun clearFailure_quarantinesWrapper() {
        val fixture = LeaseFixture(clearResult = false)

        fixture.lease.beginNativeCall()
        fixture.lease.recordError()
        fixture.lease.finishNativeCall()

        assertEquals(listOf(42L), fixture.clearedHandles)
        assertEquals(1, fixture.quarantined.size)
        assertSame(fixture.wrapper, fixture.quarantined.single().first)
        assertTrue(fixture.quarantined.single().second is IllegalStateException)
    }

    @Test
    fun reflectionFailure_isCachedAndReportedOnlyOnce() {
        var attempts = 0
        var failures = 0
        val provider = ReflectionCacheProvider<Any>(
            resolve = {
                attempts += 1
                throw IllegalStateException("SDK classes unavailable")
            },
            onFailure = { failures += 1 },
        )

        assertNull(provider.getOrNull())
        assertNull(provider.getOrNull())

        assertEquals(1, attempts)
        assertEquals(1, failures)
    }

    @Test
    fun preDispatchCleanup_deletesBeforeClearingHandle() {
        val wrapper = Any()
        val events = mutableListOf<String>()
        val quarantined = mutableListOf<Pair<Any, Throwable>>()

        abortPreDispatchCallback(
            wrapper = wrapper,
            callbackHandle = 42L,
            deleteCallback = { handle -> events.add("delete:$handle") },
            clearHandle = { handle ->
                events.add("clear:$handle")
                true
            },
            quarantine = { failedWrapper, error -> quarantined.add(failedWrapper to error) },
        )

        assertEquals(listOf("delete:42", "clear:42"), events)
        assertEquals(0, quarantined.size)
    }

    @Test
    fun preDispatchCleanup_quarantinesWhenDeleteFails() {
        val wrapper = Any()
        val quarantined = mutableListOf<Pair<Any, Throwable>>()

        abortPreDispatchCallback(
            wrapper = wrapper,
            callbackHandle = 42L,
            deleteCallback = { throw IllegalStateException("delete failed") },
            clearHandle = { true },
            quarantine = { failedWrapper, error -> quarantined.add(failedWrapper to error) },
        )

        assertEquals(1, quarantined.size)
        assertSame(wrapper, quarantined.single().first)
        assertTrue(quarantined.single().second is IllegalStateException)
    }

    @Test
    fun preDispatchCleanup_quarantinesWhenHandleCannotBeCleared() {
        val wrapper = Any()
        val quarantined = mutableListOf<Pair<Any, Throwable>>()

        abortPreDispatchCallback(
            wrapper = wrapper,
            callbackHandle = 42L,
            deleteCallback = {},
            clearHandle = { false },
            quarantine = { failedWrapper, error -> quarantined.add(failedWrapper to error) },
        )

        assertEquals(1, quarantined.size)
        assertSame(wrapper, quarantined.single().first)
        assertTrue(quarantined.single().second is IllegalStateException)
    }

    @Test
    fun peerLitLookup_usesDevicePointerForBothGetters() {
        val observedPointers = mutableListOf<Long>()

        val result = isPeerLitForDevice(
            devicePtr = 123L,
            getFabricIndex = { pointer ->
                observedPointers.add(pointer)
                7
            },
            getRemoteDeviceId = { pointer ->
                observedPointers.add(pointer)
                456L
            },
            isPeerICDClient = { fabricIndex, nodeId ->
                fabricIndex == 7 && nodeId == 456L
            },
        )

        assertTrue(result)
        assertEquals(listOf(123L, 123L), observedPointers)
    }

    private class LeaseFixture(clearResult: Boolean = true) {
        val wrapper = Any()
        val clearedHandles = mutableListOf<Long>()
        val quarantined = mutableListOf<Pair<Any, Throwable>>()
        private val state = ManagedCallbackState()
        val lease = ManagedCallbackLease(
            state = state,
            wrapper = wrapper,
            callbackHandle = 42L,
            clearHandle = { handle ->
                clearedHandles.add(handle)
                clearResult
            },
            quarantine = { failedWrapper, error ->
                quarantined.add(failedWrapper to error)
            },
        )
    }
}
