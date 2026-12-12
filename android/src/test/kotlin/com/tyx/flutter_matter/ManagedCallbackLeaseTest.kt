package com.tyx.flutter_matter

import chip.devicecontroller.InvokeCallback
import chip.devicecontroller.model.InvokeElement
import java.lang.reflect.InvocationTargetException
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock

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
    fun recordDone_reportsOnlyFirstTerminalDelivery() {
        val state = ManagedCallbackState()

        state.beginNativeCall()

        assertTrue(state.recordDone())
        assertFalse(state.recordDone())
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

    @Test
    fun observedDispatchFailure_distinguishesJniFromLookupFailure() {
        val targetFailure = InvocationTargetException(IllegalStateException("native failure"))

        assertTrue(isObservedDispatchFailure(targetFailure))
        assertFalse(isObservedDispatchFailure(NoSuchMethodError("old artifact")))
        assertFalse(isObservedDispatchFailure(IllegalStateException("reflective setup")))
    }

    @Test
    fun rawReflectionFailure_remainsVisibleForDispatchDetection() {
        val method = ReflectiveFailureOwner::class.java
            .getDeclaredMethod("fail")
            .apply { isAccessible = true }

        val error = assertFailsWith<InvocationTargetException> {
            method.invoke(null)
        }

        assertTrue(isObservedDispatchFailure(error))
    }

    @Test
    fun invokeOptions_defaultSuppressFalseAndReadTrue() {
        val defaultJson = mock(JSONObject::class.java)
        val enabledJson = mock(JSONObject::class.java)
        `when`(enabledJson.optBoolean("suppressResponse", false)).thenReturn(true)

        val defaultOptions = parseInvokeRequestOptions(defaultJson)
        val enabledOptions = parseInvokeRequestOptions(enabledJson)

        assertFalse(defaultOptions.suppressResponse)
        assertTrue(enabledOptions.suppressResponse)
    }

    @Test
    fun invokeOptions_rejectTimedSuppressedInvoke() {
        val json = mock(JSONObject::class.java)
        `when`(json.optBoolean("suppressResponse", false)).thenReturn(true)
        `when`(json.optInt("timedRequestTimeoutMs")).thenReturn(1000)

        val error = assertFailsWith<IllegalArgumentException> {
            parseInvokeRequestOptions(json)
        }

        assertTrue(error.message.orEmpty().contains("suppressResponse"))
    }

    @Test
    fun suppressedConnectionFailure_reportsErrorThenDone() {
        val events = mutableListOf<String>()
        val callback = object : InvokeCallback {
            override fun onError(ex: Exception?) {
                events += "error"
            }

            override fun onResponse(invokeElement: InvokeElement, successCode: Long) {
                events += "response"
            }

            override fun onDone() {
                events += "done"
            }
        }

        notifyInvokeConnectionFailure(
            callback = callback,
            error = IllegalStateException("connection failed"),
            suppressResponse = true,
        )

        assertEquals(listOf("error", "done"), events)
    }

    @Test
    fun suppressTrue_withoutOptionalMethod_failsClearly() {
        val error = assertFailsWith<IllegalStateException> {
            suppressInvokeMethod(null)
        }

        assertTrue(error.message.orEmpty().contains("not supported"))
    }

    @Test
    fun suppressTrue_recordsDoneOnceAfterSuccess() {
        val events = mutableListOf<String>()
        runWithTerminalDone(
            block = { events += "dispatch" },
            onDone = { events += "done" },
        )

        assertEquals(listOf("dispatch", "done"), events)
    }

    @Test
    fun suppressTrue_recordsDoneOnceAfterLocalDispatchFailure() {
        val events = mutableListOf<String>()

        val error = assertFailsWith<IllegalStateException> {
            runWithTerminalDone(
                block = {
                    events += "dispatch"
                    throw IllegalStateException("send failed")
                },
                onDone = { events += "done" },
            )
        }

        assertEquals("send failed", error.message)
        assertEquals(listOf("dispatch", "done"), events)
    }

    @Test
    fun suppressReflection_missingOptionalMethodKeepsOldInvokeSurface() {
        val oldInvoke = RepeatedReflectionOwner::class.java.getDeclaredMethod(
            "invoke",
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val surface = object : ManagedInvokeReflection {
            override val invoke = oldInvoke
            override fun invokeWithSuppressResponseOrNull() = optionalReflectionMethod(
                RepeatedReflectionOwner::class.java,
                "invokeWithSuppressResponse",
                Int::class.javaPrimitiveType,
            )
        }

        assertNull(surface.invokeWithSuppressResponseOrNull())
        assertEquals("invoke", surface.invoke.name)
        assertEquals(7, surface.invoke.invoke(RepeatedReflectionOwner(), 7))
    }

    private class RepeatedReflectionOwner {
        @Suppress("unused")
        fun invoke(value: Int) = value
    }

    private class ReflectiveFailureOwner {
        companion object {
            @JvmStatic
            @Suppress("unused")
            fun fail(): Nothing = throw IllegalStateException("native failure")
        }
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
