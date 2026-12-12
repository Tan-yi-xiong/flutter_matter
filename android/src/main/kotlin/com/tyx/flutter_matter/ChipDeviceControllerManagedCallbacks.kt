package com.tyx.flutter_matter

import android.util.Log
import chip.devicecontroller.ChipDeviceController
import chip.devicecontroller.ChipICDClient
import chip.devicecontroller.ChipInteractionClient
import chip.devicecontroller.InvokeCallback
import chip.devicecontroller.InvokeCallbackJni
import chip.devicecontroller.ReportCallback
import chip.devicecontroller.ReportCallbackJni
import chip.devicecontroller.ResubscriptionAttemptCallback
import chip.devicecontroller.SubscriptionEstablishedCallback
import chip.devicecontroller.WriteAttributesCallback
import chip.devicecontroller.WriteAttributesCallbackJni
import chip.devicecontroller.model.AttributeWriteRequest
import chip.devicecontroller.model.ChipAttributePath
import chip.devicecontroller.model.ChipEventPath
import chip.devicecontroller.model.DataVersionFilter
import chip.devicecontroller.model.InvokeElement
import chip.devicecontroller.model.NodeState
import chip.devicecontroller.model.Status
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val MANAGED_CALLBACK_TAG = "FlutterMatterManagedCallback"

/**
 * One resolved reflection surface for the Matter JNI callback classes.
 *
 * The SDK methods are package-private/native and the callback handles are private
 * fields, so the extension layer resolves them once instead of doing a class
 * lookup for every request.
 */
private class ManagedCallbackReflection(
    val subscribe: Method,
    val read: Method,
    val write: Method,
    val invoke: Method,
    val getFabricIndex: Method,
    val getRemoteDeviceId: Method,
    val invokeCallbackHandle: Field,
    val reportCallbackHandle: Field,
    val writeCallbackHandle: Field,
    val invokeGetCallbackHandle: Method,
    val reportGetCallbackHandle: Method,
    val writeGetCallbackHandle: Method,
    val invokeDeleteCallback: Method,
    val reportDeleteCallback: Method,
    val writeDeleteCallback: Method,
) {
    // Optional by design: an artifact without this method still keeps read/write/subscribe reflection alive.
    fun invokeWithSuppressResponseOrNull(): Method? = optionalReflectionMethod(
        ChipInteractionClient::class.java,
        "invokeWithSuppressResponse",
        Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType,
        InvokeElement::class.java,
        Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType,
        Boolean::class.javaPrimitiveType,
    )
}

/** Reflective contracts shared by production and unit tests. */
internal interface ManagedInvokeReflection {
    val invoke: Method
    fun invokeWithSuppressResponseOrNull(): Method?
}

/** Resolves the explicit suppress route without ever falling back to the ordinary invoke. */
internal fun suppressInvokeMethod(optionalMethod: Method?): Method =
    optionalMethod ?: throw IllegalStateException(
        "suppressResponse is not supported by this native artifact"
    )

/** Records one terminal onDone after a successful send or a local dispatch failure. */
internal inline fun runWithTerminalDone(block: () -> Unit, onDone: () -> Unit) {
    try {
        block()
        onDone()
    } catch (error: Throwable) {
        onDone()
        throw error
    }
}

internal class ReflectionCacheProvider<T : Any>(
    private val resolve: () -> T?,
    private val onFailure: (Throwable) -> Unit,
) {
    private val lock = Any()
    private var resolved = false
    private var value: T? = null

    fun getOrNull(): T? {
        synchronized(lock) {
            if (!resolved) {
                resolved = true
                value = try {
                    resolve()
                } catch (error: Throwable) {
                    onFailure(error)
                    null
                }
            }
            return value
        }
    }
}

/**
 * A raw reflective invocation failure proves native dispatch happened; a
 * linkage or setup failure does not. Callers using this predicate must invoke
 * through [Method.invoke] without unwrapping the InvocationTargetException.
 */
internal fun isObservedDispatchFailure(error: Throwable): Boolean = error is InvocationTargetException

private val managedCallbackReflection = ReflectionCacheProvider(
    resolve = ::resolveManagedCallbackReflection,
    onFailure = { error ->
        Log.w(
            MANAGED_CALLBACK_TAG,
            "Matter callback reflection unavailable; using original SDK methods",
            error,
        )
    },
)

private val runtimeFallbackLogged = AtomicBoolean(false)

private fun logRuntimeReflectionFallback(error: Throwable) {
    if (runtimeFallbackLogged.compareAndSet(false, true)) {
        Log.w(
            MANAGED_CALLBACK_TAG,
            "Managed callback reflection failed before dispatch; using original SDK method",
            error,
        )
    }
}

/**
 * Strong-reference guard for a wrapper while its native entry point is running.
 *
 * This prevents the JVM from finalizing the wrapper in the small window between
 * construction and the native method returning. Once native has retained its own
 * global reference, removing the guard is safe.
 */
private object ManagedCallbackReferenceRegistry {
    private val retained = Collections.synchronizedSet(
        Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    )

    fun retain(wrapper: Any) {
        retained.add(wrapper)
    }

    fun release(wrapper: Any) {
        retained.remove(wrapper)
    }
}

/**
 * Keeps a wrapper alive permanently when its callbackHandle cannot be cleared.
 *
 * Normal requests are not retained here. Only the rare reflection-clear failure
 * path is quarantined, deliberately trading a small amount of Java heap for
 * avoiding a finalizer-driven second delete of the native callback.
 */
private object ManagedCallbackQuarantine {
    private val wrappers = Collections.synchronizedList(ArrayList<Any>())

    fun retain(wrapper: Any, error: Throwable) {
        wrappers.add(wrapper)
        Log.e(
            MANAGED_CALLBACK_TAG,
            "Failed to clear callbackHandle; wrapper retained to prevent double delete",
            error,
        )
    }
}

internal class ManagedCallbackState {
    private val lock = Any()
    private var nativeCallActive = false
    private var nativeErrorObserved = false
    private var nativeDoneObserved = false
    private var clearClaimed = false
    private var doneDelivered = false

    fun beginNativeCall() {
        synchronized(lock) {
            check(!nativeCallActive) { "Managed callback native call is already active" }
            nativeCallActive = true
            nativeErrorObserved = false
            nativeDoneObserved = false
        }
    }

    fun recordError() {
        synchronized(lock) {
            if (nativeCallActive) {
                nativeErrorObserved = true
            }
        }
    }

    fun recordDone(): Boolean {
        synchronized(lock) {
            if (nativeCallActive) {
                nativeDoneObserved = true
            }
            if (doneDelivered) {
                return false
            }
            doneDelivered = true
            return true
        }
    }

    fun finishNativeCall(): Boolean {
        synchronized(lock) {
            val shouldClear = nativeCallActive &&
                nativeErrorObserved &&
                !nativeDoneObserved &&
                !clearClaimed
            nativeCallActive = false
            if (shouldClear) {
                clearClaimed = true
            }
            return shouldClear
        }
    }
}

internal class ManagedCallbackLease(
    private val state: ManagedCallbackState,
    private val wrapper: Any,
    private val callbackHandle: Long,
    private val clearHandle: (Long) -> Boolean,
    private val quarantine: (Any, Throwable) -> Unit,
) {
    fun beginNativeCall() {
        state.beginNativeCall()
    }

    fun recordError() {
        state.recordError()
    }

    fun recordDone() {
        state.recordDone()
    }

    fun finishNativeCall() {
        if (!state.finishNativeCall() || callbackHandle == 0L) {
            return
        }

        val failure = try {
            if (clearHandle(callbackHandle)) {
                null
            } else {
                IllegalStateException("callbackHandle did not become zero")
            }
        } catch (error: Throwable) {
            error
        }

        if (failure != null) {
            try {
                quarantine(wrapper, failure)
            } catch (_: Throwable) {
                // A quarantine failure must not replace the native call result.
            }
        }
    }
}

internal fun abortPreDispatchCallback(
    wrapper: Any,
    callbackHandle: Long,
    deleteCallback: (Long) -> Unit,
    clearHandle: (Long) -> Boolean,
    quarantine: (Any, Throwable) -> Unit,
) {
    if (callbackHandle == 0L) {
        return
    }

    val failure = try {
        deleteCallback(callbackHandle)
        if (clearHandle(callbackHandle)) {
            null
        } else {
            IllegalStateException("callbackHandle did not become zero after pre-dispatch cleanup")
        }
    } catch (error: Throwable) {
        error
    }

    if (failure != null) {
        try {
            quarantine(wrapper, failure)
        } catch (_: Throwable) {
            // Quarantine is best-effort; do not hide the original cleanup failure.
        }
    }
}

private inline fun <T> ManagedCallbackLease.runNativeCall(block: () -> T): T {
    beginNativeCall()
    return try {
        block()
    } finally {
        finishNativeCall()
    }
}

private class TrackingInvokeCallback(
    private val delegate: InvokeCallback,
    private val state: ManagedCallbackState,
) : InvokeCallback {
    override fun onError(ex: Exception?) {
        state.recordError()
        delegate.onError(ex)
    }

    override fun onResponse(invokeElement: InvokeElement, successCode: Long) {
        delegate.onResponse(invokeElement, successCode)
    }

    override fun onDone() {
        if (state.recordDone()) {
            delegate.onDone()
        }
    }
}

private class TrackingWriteAttributesCallback(
    private val delegate: WriteAttributesCallback,
    private val state: ManagedCallbackState,
) : WriteAttributesCallback {
    override fun onError(attributePath: ChipAttributePath?, e: Exception?) {
        state.recordError()
        delegate.onError(attributePath, e)
    }

    override fun onResponse(attributePath: ChipAttributePath?, status: Status?) {
        delegate.onResponse(attributePath, status)
    }

    override fun onDone() {
        state.recordDone()
        delegate.onDone()
    }
}

private class TrackingReportCallback(
    private val delegate: ReportCallback,
    private val state: ManagedCallbackState,
) : ReportCallback {
    override fun onError(attributePath: ChipAttributePath?, eventPath: ChipEventPath?, e: Exception) {
        state.recordError()
        delegate.onError(attributePath, eventPath, e)
    }

    override fun onReport(nodeState: NodeState?) {
        delegate.onReport(nodeState)
    }

    override fun onDone() {
        state.recordDone()
        delegate.onDone()
    }
}

private fun resolveManagedCallbackReflection(): ManagedCallbackReflection {
    val interaction = ChipInteractionClient::class.java

    return ManagedCallbackReflection(
        subscribe = interaction.getDeclaredMethod(
            "subscribe",
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            List::class.java,
            List::class.java,
            List::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Long::class.javaObjectType,
            Boolean::class.javaPrimitiveType,
        ).apply {
            isAccessible = true
        },
        read = interaction.getDeclaredMethod(
            "read",
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            List::class.java,
            List::class.java,
            List::class.java,
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Long::class.javaObjectType,
        ).apply {
            isAccessible = true
        },
        write = interaction.getDeclaredMethod(
            "write",
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            List::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).apply {
            isAccessible = true
        },
        invoke = interaction.getDeclaredMethod(
            "invoke",
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            InvokeElement::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).apply {
            isAccessible = true
        },
        getFabricIndex = interaction.getDeclaredMethod(
            "getFabricIndex",
            Long::class.javaPrimitiveType,
        ).apply {
            isAccessible = true
        },
        getRemoteDeviceId = interaction.getDeclaredMethod(
            "getRemoteDeviceId",
            Long::class.javaPrimitiveType,
        ).apply {
            isAccessible = true
        },
        invokeCallbackHandle = InvokeCallbackJni::class.java.getDeclaredField("callbackHandle").apply {
            isAccessible = true
        },
        reportCallbackHandle = ReportCallbackJni::class.java.getDeclaredField("callbackHandle").apply {
            isAccessible = true
        },
        writeCallbackHandle = WriteAttributesCallbackJni::class.java.getDeclaredField("callbackHandle").apply {
            isAccessible = true
        },
        invokeGetCallbackHandle = InvokeCallbackJni::class.java.getDeclaredMethod("getCallbackHandle").apply {
            isAccessible = true
        },
        reportGetCallbackHandle = ReportCallbackJni::class.java.getDeclaredMethod("getCallbackHandle").apply {
            isAccessible = true
        },
        writeGetCallbackHandle = WriteAttributesCallbackJni::class.java.getDeclaredMethod("getCallbackHandle").apply {
            isAccessible = true
        },
        invokeDeleteCallback = InvokeCallbackJni::class.java.getDeclaredMethod("deleteCallback", Long::class.javaPrimitiveType).apply {
            isAccessible = true
        },
        reportDeleteCallback = ReportCallbackJni::class.java.getDeclaredMethod("deleteCallback", Long::class.javaPrimitiveType).apply {
            isAccessible = true
        },
        writeDeleteCallback = WriteAttributesCallbackJni::class.java.getDeclaredMethod("deleteCallback", Long::class.javaPrimitiveType).apply {
            isAccessible = true
        },
    )
}

private fun Field.getCallbackHandle(wrapper: Any): Long = getLong(wrapper)

private fun Field.clearCallbackHandle(wrapper: Any): Boolean {
    if (getLong(wrapper) != 0L) {
        setLong(wrapper, 0L)
    }
    return getLong(wrapper) == 0L
}

/** Optional method lookup for compatibility with older native artifacts. */
internal fun optionalReflectionMethod(
    owner: Class<*>,
    name: String,
    vararg parameterTypes: Class<*>?,
): Method? {
    return try {
        owner.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
    } catch (_: NoSuchMethodException) {
        null
    }
}

internal fun invokeStaticJni(method: Method, vararg args: Any?): Any? {
    try {
        return method.invoke(null, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }
}

// Keep the reflective wrapper intact here: the existing read/write/subscribe/
// invoke fallback paths use InvocationTargetException to distinguish native
// dispatch failures from setup failures. The suppress path opts into the
// unwrapping helper explicitly.
private fun Method.invokeStatic(vararg args: Any?): Any? = invoke(null, *args)

private fun Method.invokeInstance(target: Any, vararg args: Any?): Any? = invoke(target, *args)

private fun Method.invokeIntStatic(vararg args: Any?): Int {
    return invokeStatic(*args) as Int
}

private fun Method.invokeLongStatic(vararg args: Any?): Long {
    return invokeStatic(*args) as Long
}

private fun ManagedCallbackReflection.controllerPtr(controller: ChipDeviceController): Long {
    return controller.deviceControllerPtr
}

private fun ManagedCallbackReflection.invokeHandle(wrapper: Any): Long {
    return try {
        invokeCallbackHandle.getCallbackHandle(wrapper)
    } catch (fieldError: Throwable) {
        try {
            invokeGetCallbackHandle.invokeInstance(wrapper) as Long
        } catch (methodError: Throwable) {
            methodError.addSuppressed(fieldError)
            throw methodError
        }
    }
}

private fun ManagedCallbackReflection.reportHandle(wrapper: Any): Long {
    return try {
        reportCallbackHandle.getCallbackHandle(wrapper)
    } catch (fieldError: Throwable) {
        try {
            reportGetCallbackHandle.invokeInstance(wrapper) as Long
        } catch (methodError: Throwable) {
            methodError.addSuppressed(fieldError)
            throw methodError
        }
    }
}

private fun ManagedCallbackReflection.writeHandle(wrapper: Any): Long {
    return try {
        writeCallbackHandle.getCallbackHandle(wrapper)
    } catch (fieldError: Throwable) {
        try {
            writeGetCallbackHandle.invokeInstance(wrapper) as Long
        } catch (methodError: Throwable) {
            methodError.addSuppressed(fieldError)
            throw methodError
        }
    }
}

private fun ManagedCallbackReflection.clearInvokeHandle(wrapper: Any): Boolean =
    invokeCallbackHandle.clearCallbackHandle(wrapper)

private fun ManagedCallbackReflection.clearReportHandle(wrapper: Any): Boolean =
    reportCallbackHandle.clearCallbackHandle(wrapper)

private fun ManagedCallbackReflection.clearWriteHandle(wrapper: Any): Boolean =
    writeCallbackHandle.clearCallbackHandle(wrapper)

internal fun isPeerLitForDevice(
    devicePtr: Long,
    getFabricIndex: (Long) -> Int,
    getRemoteDeviceId: (Long) -> Long,
    isPeerICDClient: (Int, Long) -> Boolean,
): Boolean {
    val fabricIndex = getFabricIndex(devicePtr)
    val remoteDeviceId = getRemoteDeviceId(devicePtr)
    return isPeerICDClient(fabricIndex, remoteDeviceId)
}

internal fun ChipDeviceController.invokeWithManagedCallback(
    callback: InvokeCallback,
    devicePtr: Long,
    invokeElement: InvokeElement,
    timedRequestTimeoutMs: Int,
    imTimeoutMs: Int,
    suppressResponse: Boolean,
) {
    require(!suppressResponse || timedRequestTimeoutMs <= 0) {
        "suppressResponse cannot be combined with timedRequestTimeoutMs > 0"
    }
    val state = ManagedCallbackState()
    val trackingCallback = TrackingInvokeCallback(callback, state)

    if (!suppressResponse) {
        // Keep the original old-invoke/fallback path; never probe the optional method here.
        invokeWithManagedCallback(
            callback = callback,
            devicePtr = devicePtr,
            invokeElement = invokeElement,
            timedRequestTimeoutMs = timedRequestTimeoutMs,
            imTimeoutMs = imTimeoutMs,
        )
        return
    }

    val reflection = managedCallbackReflection.getOrNull()
    val invokeMethod = try {
        suppressInvokeMethod(reflection?.invokeWithSuppressResponseOrNull())
    } catch (error: Throwable) {
        error.recordErrorAndDoneAndThrow(trackingCallback)
    }
    val resolvedReflection = reflection ?: throw IllegalStateException(
        "Managed invoke callback reflection is unavailable; suppressResponse cannot be dispatched"
    )

    val controllerPtr = try {
        resolvedReflection.controllerPtr(this)
    } catch (error: Throwable) {
        Throwable("Managed invoke setup failed before dispatch", error)
            .recordErrorAndDoneAndThrow(trackingCallback)
    }
    val wrapper = try {
        InvokeCallbackJni(trackingCallback)
    } catch (error: Throwable) {
        Throwable("Managed invoke setup failed before dispatch", error)
            .recordErrorAndDoneAndThrow(trackingCallback)
    }
    ManagedCallbackReferenceRegistry.retain(wrapper)
    var callbackHandle: Long? = null
    var dispatchAttempted = false

    try {
        val createdHandle = resolvedReflection.invokeHandle(wrapper)
        callbackHandle = createdHandle
        require(createdHandle != 0L) { "Invoke callbackHandle was not created" }
        val lease = ManagedCallbackLease(
            state = state,
            wrapper = wrapper,
            callbackHandle = createdHandle,
            clearHandle = { resolvedReflection.clearInvokeHandle(wrapper) },
            quarantine = ManagedCallbackQuarantine::retain,
        )
        runWithTerminalDone(
            block = {
                dispatchAttempted = true
                lease.runNativeCall {
                    invokeStaticJni(
                        invokeMethod,
                        controllerPtr,
                        createdHandle,
                        devicePtr,
                        invokeElement,
                        timedRequestTimeoutMs,
                        imTimeoutMs,
                        true,
                    )
                }
            },
            onDone = { trackingCallback.onDone() },
        )
    } catch (error: Throwable) {
        if (!dispatchAttempted) {
            try {
                error.notifyErrorAndDone(trackingCallback)
            } finally {
                callbackHandle?.let { failedHandle ->
                    abortPreDispatchCallback(
                        wrapper = wrapper,
                        callbackHandle = failedHandle,
                        deleteCallback = { handle -> resolvedReflection.invokeDeleteCallback.invokeInstance(wrapper, handle) },
                        clearHandle = { resolvedReflection.clearInvokeHandle(wrapper) },
                        quarantine = ManagedCallbackQuarantine::retain,
                    )
                }
            }
        }
        throw error
    } finally {
        ManagedCallbackReferenceRegistry.release(wrapper)
    }
}

internal fun ChipDeviceController.invokeWithManagedCallback(
    callback: InvokeCallback,
    devicePtr: Long,
    invokeElement: InvokeElement,
    timedRequestTimeoutMs: Int,
    imTimeoutMs: Int,
) {
    val reflection = managedCallbackReflection.getOrNull()
    if (reflection == null) {
        invoke(callback, devicePtr, invokeElement, timedRequestTimeoutMs, imTimeoutMs)
        return
    }

    val state = ManagedCallbackState()
    val trackingCallback = TrackingInvokeCallback(callback, state)
    val controllerPtr = try {
        reflection.controllerPtr(this)
    } catch (error: Throwable) {
        logRuntimeReflectionFallback(error)
        invoke(callback, devicePtr, invokeElement, timedRequestTimeoutMs, imTimeoutMs)
        return
    }
    val wrapper = try {
        InvokeCallbackJni(trackingCallback)
    } catch (error: Throwable) {
        logRuntimeReflectionFallback(error)
        invoke(callback, devicePtr, invokeElement, timedRequestTimeoutMs, imTimeoutMs)
        return
    }
    ManagedCallbackReferenceRegistry.retain(wrapper)
    var callbackHandle: Long? = null
    var nativeDispatchObserved = false

    try {
        val createdHandle = reflection.invokeHandle(wrapper)
        callbackHandle = createdHandle
        require(createdHandle != 0L) { "Invoke callbackHandle was not created" }
        val lease = ManagedCallbackLease(
            state = state,
            wrapper = wrapper,
            callbackHandle = createdHandle,
            clearHandle = { reflection.clearInvokeHandle(wrapper) },
            quarantine = ManagedCallbackQuarantine::retain,
        )
        lease.runNativeCall {
            try {
                reflection.invoke.invokeStatic(
                    controllerPtr,
                    createdHandle,
                    devicePtr,
                    invokeElement,
                    timedRequestTimeoutMs,
                    imTimeoutMs,
                )
            } catch (error: Throwable) {
                nativeDispatchObserved = isObservedDispatchFailure(error)
                throw error
            }
        }
    } catch (error: Throwable) {
        if (nativeDispatchObserved) {
            throw error
        }
        callbackHandle?.let { failedHandle ->
            abortPreDispatchCallback(
                wrapper = wrapper,
                callbackHandle = failedHandle,
                deleteCallback = { handle -> reflection.invokeDeleteCallback.invokeInstance(wrapper, handle) },
                clearHandle = { reflection.clearInvokeHandle(wrapper) },
                quarantine = ManagedCallbackQuarantine::retain,
            )
        }
        logRuntimeReflectionFallback(error)
        invoke(callback, devicePtr, invokeElement, timedRequestTimeoutMs, imTimeoutMs)
    } finally {
        ManagedCallbackReferenceRegistry.release(wrapper)
    }
}

private fun Throwable.notifyErrorAndDone(callback: TrackingInvokeCallback) {
    val callbackError = this as? Exception ?: Exception(message ?: toString(), this)
    callback.onError(callbackError)
    callback.onDone()
}

private fun Throwable.recordErrorAndDoneAndThrow(callback: TrackingInvokeCallback): Nothing {
    notifyErrorAndDone(callback)
    throw this
}

internal fun ChipDeviceController.subscribeToPathWithManagedCallback(
    subscriptionEstablishedCallback: SubscriptionEstablishedCallback?,
    resubscriptionAttemptCallback: ResubscriptionAttemptCallback?,
    reportCallback: ReportCallback,
    devicePtr: Long,
    attributePaths: List<ChipAttributePath>?,
    eventPaths: List<ChipEventPath>?,
    dataVersionFilters: List<DataVersionFilter>?,
    minInterval: Int,
    maxInterval: Int,
    keepSubscriptions: Boolean,
    isFabricFiltered: Boolean,
    imTimeoutMs: Int,
) {
    val reflection = managedCallbackReflection.getOrNull()
    if (reflection == null) {
        subscribeToPath(
            subscriptionEstablishedCallback,
            resubscriptionAttemptCallback,
            reportCallback,
            devicePtr,
            attributePaths,
            eventPaths,
            dataVersionFilters,
            minInterval,
            maxInterval,
            keepSubscriptions,
            isFabricFiltered,
            imTimeoutMs,
        )
        return
    }

    val state = ManagedCallbackState()
    val trackingCallback = TrackingReportCallback(reportCallback, state)
    var wrapper: ReportCallbackJni? = null
    var callbackHandle: Long? = null
    var nativeDispatchObserved = false

    try {
        val controllerPtr = reflection.controllerPtr(this)
        val isPeerLIT = isPeerLitForDevice(
            devicePtr = devicePtr,
            getFabricIndex = { reflection.getFabricIndex.invokeIntStatic(it) },
            getRemoteDeviceId = { reflection.getRemoteDeviceId.invokeLongStatic(it) },
            isPeerICDClient = ChipICDClient::isPeerICDClient,
        )
        val createdWrapper = ReportCallbackJni(
            subscriptionEstablishedCallback,
            trackingCallback,
            resubscriptionAttemptCallback,
        )
        wrapper = createdWrapper
        ManagedCallbackReferenceRegistry.retain(createdWrapper)

        val createdHandle = reflection.reportHandle(createdWrapper)
        callbackHandle = createdHandle
        require(createdHandle != 0L) { "Report callbackHandle was not created" }
        val lease = ManagedCallbackLease(
            state = state,
            wrapper = createdWrapper,
            callbackHandle = createdHandle,
            clearHandle = { reflection.clearReportHandle(createdWrapper) },
            quarantine = ManagedCallbackQuarantine::retain,
        )
        lease.runNativeCall {
            try {
                reflection.subscribe.invokeStatic(
                    controllerPtr,
                    createdHandle,
                    devicePtr,
                    attributePaths,
                    eventPaths,
                    dataVersionFilters,
                    minInterval,
                    maxInterval,
                    keepSubscriptions,
                    isFabricFiltered,
                    imTimeoutMs,
                    null,
                    isPeerLIT,
                )
                nativeDispatchObserved = true
            } catch (error: InvocationTargetException) {
                nativeDispatchObserved = true
                throw error
            }
        }
    } catch (error: Throwable) {
        if (nativeDispatchObserved) {
            throw error
        }
        val createdWrapper = wrapper
        if (createdWrapper != null) {
            callbackHandle?.let { failedHandle ->
                abortPreDispatchCallback(
                    wrapper = createdWrapper,
                    callbackHandle = failedHandle,
                    deleteCallback = { handle -> reflection.reportDeleteCallback.invokeInstance(createdWrapper, handle) },
                    clearHandle = { reflection.clearReportHandle(createdWrapper) },
                    quarantine = ManagedCallbackQuarantine::retain,
                )
            }
        }
        logRuntimeReflectionFallback(error)
        subscribeToPath(
            subscriptionEstablishedCallback,
            resubscriptionAttemptCallback,
            reportCallback,
            devicePtr,
            attributePaths,
            eventPaths,
            dataVersionFilters,
            minInterval,
            maxInterval,
            keepSubscriptions,
            isFabricFiltered,
            imTimeoutMs,
        )
    } finally {
        wrapper?.let(ManagedCallbackReferenceRegistry::release)
    }
}

internal fun ChipDeviceController.readPathWithManagedCallback(
    callback: ReportCallback,
    devicePtr: Long,
    attributePaths: List<ChipAttributePath>?,
    eventPaths: List<ChipEventPath>?,
    isFabricFiltered: Boolean,
    imTimeoutMs: Int,
    eventMin: Long?,
) {
    val reflection = managedCallbackReflection.getOrNull()
    if (reflection == null) {
        readPath(callback, devicePtr, attributePaths, eventPaths, isFabricFiltered, imTimeoutMs, eventMin)
        return
    }

    val state = ManagedCallbackState()
    val trackingCallback = TrackingReportCallback(callback, state)
    var wrapper: ReportCallbackJni? = null
    var callbackHandle: Long? = null
    var nativeDispatchObserved = false

    try {
        val controllerPtr = reflection.controllerPtr(this)
        val createdWrapper = ReportCallbackJni(null, trackingCallback, null)
        wrapper = createdWrapper
        ManagedCallbackReferenceRegistry.retain(createdWrapper)

        val createdHandle = reflection.reportHandle(createdWrapper)
        callbackHandle = createdHandle
        require(createdHandle != 0L) { "Read callbackHandle was not created" }
        val lease = ManagedCallbackLease(
            state = state,
            wrapper = createdWrapper,
            callbackHandle = createdHandle,
            clearHandle = { reflection.clearReportHandle(createdWrapper) },
            quarantine = ManagedCallbackQuarantine::retain,
        )
        lease.runNativeCall {
            try {
                reflection.read.invokeStatic(
                    controllerPtr,
                    createdHandle,
                    devicePtr,
                    attributePaths,
                    eventPaths,
                    null,
                    isFabricFiltered,
                    imTimeoutMs,
                    eventMin,
                )
                nativeDispatchObserved = true
            } catch (error: InvocationTargetException) {
                nativeDispatchObserved = true
                throw error
            }
        }
    } catch (error: Throwable) {
        if (nativeDispatchObserved) {
            throw error
        }
        val createdWrapper = wrapper
        if (createdWrapper != null) {
            callbackHandle?.let { failedHandle ->
                abortPreDispatchCallback(
                    wrapper = createdWrapper,
                    callbackHandle = failedHandle,
                    deleteCallback = { handle -> reflection.reportDeleteCallback.invokeInstance(createdWrapper, handle) },
                    clearHandle = { reflection.clearReportHandle(createdWrapper) },
                    quarantine = ManagedCallbackQuarantine::retain,
                )
            }
        }
        logRuntimeReflectionFallback(error)
        readPath(callback, devicePtr, attributePaths, eventPaths, isFabricFiltered, imTimeoutMs, eventMin)
    } finally {
        wrapper?.let(ManagedCallbackReferenceRegistry::release)
    }
}

internal fun ChipDeviceController.writeWithManagedCallback(
    callback: WriteAttributesCallback,
    devicePtr: Long,
    attributeList: List<AttributeWriteRequest>?,
    timedRequestTimeoutMs: Int,
    imTimeoutMs: Int,
) {
    val reflection = managedCallbackReflection.getOrNull()
    if (reflection == null) {
        write(callback, devicePtr, attributeList, timedRequestTimeoutMs, imTimeoutMs)
        return
    }

    val state = ManagedCallbackState()
    val trackingCallback = TrackingWriteAttributesCallback(callback, state)
    var wrapper: WriteAttributesCallbackJni? = null
    var callbackHandle: Long? = null
    var nativeDispatchObserved = false

    try {
        val controllerPtr = reflection.controllerPtr(this)
        val createdWrapper = WriteAttributesCallbackJni(trackingCallback)
        wrapper = createdWrapper
        ManagedCallbackReferenceRegistry.retain(createdWrapper)

        val createdHandle = reflection.writeHandle(createdWrapper)
        callbackHandle = createdHandle
        require(createdHandle != 0L) { "Write callbackHandle was not created" }
        val lease = ManagedCallbackLease(
            state = state,
            wrapper = createdWrapper,
            callbackHandle = createdHandle,
            clearHandle = { reflection.clearWriteHandle(createdWrapper) },
            quarantine = ManagedCallbackQuarantine::retain,
        )
        lease.runNativeCall {
            try {
                reflection.write.invokeStatic(
                    controllerPtr,
                    createdHandle,
                    devicePtr,
                    attributeList,
                    timedRequestTimeoutMs,
                    imTimeoutMs,
                )
                nativeDispatchObserved = true
            } catch (error: InvocationTargetException) {
                nativeDispatchObserved = true
                throw error
            }
        }
    } catch (error: Throwable) {
        if (nativeDispatchObserved) {
            throw error
        }
        val createdWrapper = wrapper
        if (createdWrapper != null) {
            callbackHandle?.let { failedHandle ->
                abortPreDispatchCallback(
                    wrapper = createdWrapper,
                    callbackHandle = failedHandle,
                    deleteCallback = { handle -> reflection.writeDeleteCallback.invokeInstance(createdWrapper, handle) },
                    clearHandle = { reflection.clearWriteHandle(createdWrapper) },
                    quarantine = ManagedCallbackQuarantine::retain,
                )
            }
        }
        logRuntimeReflectionFallback(error)
        write(callback, devicePtr, attributeList, timedRequestTimeoutMs, imTimeoutMs)
    } finally {
        wrapper?.let(ManagedCallbackReferenceRegistry::release)
    }
}
