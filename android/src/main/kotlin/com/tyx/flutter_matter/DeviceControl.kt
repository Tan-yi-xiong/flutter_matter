package com.tyx.flutter_matter

import android.util.Log
import androidx.annotation.NonNull
import chip.devicecontroller.AttestationInfo
import chip.devicecontroller.CSRInfo
import chip.devicecontroller.ChipDeviceController
import chip.devicecontroller.ChipInteractionClient
import chip.devicecontroller.CommissionParameters
import chip.devicecontroller.ControllerParams
import chip.devicecontroller.GetConnectedDeviceCallbackJni
import chip.devicecontroller.ICDCheckInDelegate
import chip.devicecontroller.ICDClientInfo
import chip.devicecontroller.ICDDeviceInfo
import chip.devicecontroller.InvokeCallback
import chip.devicecontroller.KeypairDelegate
import chip.devicecontroller.NetworkCredentials
import chip.devicecontroller.NetworkCredentials.ThreadCredentials
import chip.devicecontroller.NetworkCredentials.WiFiCredentials
import chip.devicecontroller.ReportCallback
import chip.devicecontroller.SubscriptionEstablishedCallback
import chip.devicecontroller.WriteAttributesCallback
import chip.devicecontroller.model.AttributeState
import chip.devicecontroller.model.AttributeWriteRequest
import chip.devicecontroller.model.ChipAttributePath
import chip.devicecontroller.model.ChipEventPath
import chip.devicecontroller.model.ChipPathId
import chip.devicecontroller.model.ClusterState
import chip.devicecontroller.model.DataVersionFilter
import chip.devicecontroller.model.EndpointState
import chip.devicecontroller.model.EventState
import chip.devicecontroller.model.InvokeElement
import chip.devicecontroller.model.NodeState
import chip.devicecontroller.model.Status
import matter.onboardingpayload.OnboardingPayloadParser
import io.flutter.plugin.common.MethodChannel
import matter.onboardingpayload.OnboardingPayload
import org.json.JSONArray
import org.json.JSONObject
import java.util.Objects
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.thread
import kotlin.jvm.optionals.getOrDefault
import kotlin.jvm.optionals.getOrNull

private val controllerLifecycle = ControllerLifecycleGate<ChipDeviceController, Any>()
private val anonymousControllerOwner = Any()
private val deviceControlRequestOwner = ThreadLocal<Any?>()

private val deviceControllerExecutor = FlutterMatterPlugin.executors

private const val DEVICE_CONTROL_TAG = "FlutterMatterDeviceControl"
private const val DEVICE_CONTROL_FAILURE_MESSAGE = "Device control operation failed"

private fun logDeviceControlException(context: String, error: Exception) {
    // Log frames only. The exception message may contain request data or
    // credentials supplied by the host application.
    val frames = error.stackTrace.joinToString(separator = "\n") { it.toString() }
    Log.e(DEVICE_CONTROL_TAG, "$context failed (${error.javaClass.name})\n$frames")
}

private fun JSONObject.requiredString(name: String): String {
    val value = opt(name)
    if (value == null || value == JSONObject.NULL) {
        throw IllegalArgumentException("Missing required parameter: $name")
    }
    return value as? String
        ?: throw IllegalArgumentException("Parameter $name must be a string")
}

private fun JSONObject.requiredLong(name: String): Long {
    return readLong(name, required = true)!!
}

private fun JSONObject.requiredInt(name: String): Int {
    val value = requiredLong(name)
    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
        throw IllegalArgumentException("Parameter $name must fit in a 32-bit integer")
    }
    return value.toInt()
}

private fun JSONObject.optionalLong(name: String): Long? {
    return readLong(name, required = false)
}

private fun JSONObject.optionalInt(name: String): Int? {
    return optionalLong(name)?.let { value ->
        if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
            throw IllegalArgumentException("Parameter $name must fit in a 32-bit integer")
        }
        value.toInt()
    }
}

private fun JSONObject.readLong(name: String, required: Boolean): Long? {
    val value = opt(name)
    if (value == null || value == JSONObject.NULL) {
        if (required) {
            throw IllegalArgumentException("Missing required parameter: $name")
        }
        return null
    }
    val text = when (value) {
        is Number -> value.toString()
        is String -> value
        else -> throw IllegalArgumentException("Parameter $name must be an integer")
    }
    return text.toLongOrNull()
        ?: throw IllegalArgumentException("Parameter $name must be an integer")
}

private fun JSONObject.optionalString(name: String): String? {
    val value = opt(name)
    if (value == null || value == JSONObject.NULL) {
        return null
    }
    return value as? String
        ?: throw IllegalArgumentException("Parameter $name must be a string")
}

private fun safeError(error: Throwable?): String =
    error?.javaClass?.name ?: "Unknown error"

private fun getDeviceController(handle: String): ChipDeviceController? {
    return controllerLifecycle.findActiveController(handle, deviceControlRequestOwner.get())
}

internal fun hasDeviceControllerLifecycleActivity(): Boolean = controllerLifecycle.hasActivity()

internal fun isDeviceControllerOwnedBy(owner: Any): Boolean = controllerLifecycle.isOwnerActive(owner)

private fun CSRInfo.toJSONObject(): JSONObject {
    return JSONObject(mapOf(
        "csr" to JSONArray(csr.nullToEmpty()),
        "elementsSignature" to JSONArray(elementsSignature.nullToEmpty()),
        "elements" to JSONArray(elements.nullToEmpty()),
        "nonce" to JSONArray(nonce.nullToEmpty())
    ))
}

private fun AttestationInfo.toJSONObject(): JSONObject {
    return JSONObject(mapOf(
        "challenge" to JSONArray(challenge.nullToEmpty()),
        "nonce" to JSONArray(nonce.nullToEmpty()),
        "elements" to JSONArray(elements.nullToEmpty()),
        "elementsSignature" to JSONArray(elementsSignature.nullToEmpty()),
        "dac" to JSONArray(dac.nullToEmpty()),
        "pai" to JSONArray(pai.nullToEmpty()),
        "firmwareInfo" to JSONArray(firmwareInfo.nullToEmpty()),
        "certificationDeclaration" to JSONArray(certificationDeclaration.nullToEmpty()),
        "vendorId" to vendorId,
        "productId" to productId
    ))
}

private fun ICDDeviceInfo.toJSONObject(): JSONObject {
    return JSONObject(mapOf(
        "symmetricKey" to JSONArray(symmetricKey.nullToEmpty()),
        "userActiveModeTriggerHint" to JSONArray(userActiveModeTriggerHint.map { it.bitIndex }),
        "userActiveModeTriggerInstruction" to userActiveModeTriggerInstruction,
        "icdNodeId" to icdNodeId,
        "icdCounter" to icdCounter,
        "monitoredSubject" to monitoredSubject,
        "fabricId" to fabricId,
        "fabricIndex" to fabricIndex
    ))
}

internal fun parseWiFiCredentialsFromJson(wifiCredentialsJSONObject: JSONObject?): WiFiCredentials? {
    if (wifiCredentialsJSONObject == null) {
        return null
    }
    return WiFiCredentials(
        wifiCredentialsJSONObject.optNotNull("ssid").toString(),
        wifiCredentialsJSONObject.optString("password", ""),
    )
}

class KeypairDelegateWarp(
    private val handle: String
): KeypairDelegate {

    override fun generatePrivateKey() {
        matterPrint("[${Thread.currentThread()}] KeypairDelegate.generatePrivateKey call")
        FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
            createFlutterCallPath(deviceControllerHost, "KeypairDelegate/GeneratePrivateKey"),
            JSONObject(mapOf("handle" to handle)).toString()
        )
    }

    override fun createCertificateSigningRequest(): ByteArray {
        matterPrint("[${Thread.currentThread()}] KeypairDelegate.createCertificateSigningRequest call")
        val createCertificateSigningRequestPath = createFlutterCallPath(
            deviceControllerHost,
            "KeypairDelegate/CreateCertificateSigningRequest"
        )
        val invokeMethodBlockGetResult =
            FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                createCertificateSigningRequestPath,
                JSONObject(mapOf("handle" to handle)).toString()
            )
        if (invokeMethodBlockGetResult == null) {
            throw RuntimeException("CreateCertificateSigningRequest no result")
        }
        val resultJson = JSONObject(invokeMethodBlockGetResult.toString())
        return resultJson.optJSONArray("certificateSigningRequest").toByteArray()
    }

    override fun getPublicKey(): ByteArray {
        matterPrint("[${Thread.currentThread()}] KeypairDelegate.getPublicKey call")
        val getPublicKeyPath = createFlutterCallPath(
            deviceControllerHost,
            "KeypairDelegate/GetPublicKey"
        )
        val invokeMethodBlockGetResult =
            FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                getPublicKeyPath,
                JSONObject(mapOf("handle" to handle)).toString()
            )
        if (invokeMethodBlockGetResult == null) {
            throw RuntimeException("getPublicKey no result")
        }
        val resultJson = JSONObject(invokeMethodBlockGetResult.toString())
        return resultJson.optJSONArray("publicKey").toByteArray()
    }

    override fun ecdsaSignMessage(message: ByteArray?): ByteArray {
        matterPrint("[${Thread.currentThread()}] KeypairDelegate.ecdsaSignMessage call")
        val ecdsaSignMessageCallPath = createFlutterCallPath(
            deviceControllerHost,
            "KeypairDelegate/EcdsaSignMessage"
        )
        val invokeJsonObject = JSONObject()
        invokeJsonObject.put("handle", handle)
        invokeJsonObject.put("message", JSONArray(message))
        val invokeMethodBlockGetResult =
            FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                ecdsaSignMessageCallPath,
                invokeJsonObject.toString()
            )
        if (invokeMethodBlockGetResult == null) {
            throw RuntimeException("EcdsaSignMessage no result")
        }
        try {
            val resultJson = JSONObject(invokeMethodBlockGetResult.toString())
            return resultJson.optJSONArray("ecdsaSign").toByteArray()
        } catch (e: Exception) {
            logDeviceControlException("Device control callback", e)
            throw e
        }

    }

}

fun onDeviceControlCall(
    path: String,
    params: String,
    result: MethodChannel.Result,
    owner: Any? = null
) {
    matterPrint("onDeviceControlCall $path")
    fun callResultSuccess(data: Any) {
        if (owner !is FlutterMatterPlugin || owner.isAttachedToEngine()) {
            result.postPlatformSuccess(data, "Device control response $path")
        }
    }
    fun callResultError(error: Exception? = null) {
        result.postPlatformError(
            "-99",
            DEVICE_CONTROL_FAILURE_MESSAGE,
            error?.let { safePlatformErrorDetails(it) } ?: "",
            "Device control error $path"
        )
    }
    try {
        deviceControllerExecutor.execute {
            if (owner is FlutterMatterPlugin && !owner.isAttachedToEngine()) {
                return@execute
            }
            matterPrint("onDeviceControlCall run")
            if (owner is FlutterMatterPlugin && isDeviceControllerOwnedBy(owner)) {
                owner.useControllerChannel()
            }
            val previousOwner = deviceControlRequestOwner.get()
            deviceControlRequestOwner.set(owner)
            try {
                when (path) {
                    "/new" -> {
                        callResultSuccess(newDeviceControllerCall(params, owner ?: anonymousControllerOwner))
                    }
                    "/createRootCertificate" -> {
                        callResultSuccess(createRootCertificate(params))
                    }
                    "/setNocChainIssuer" -> {
                        callResultSuccess(setNocChainIssuer(params))
                    }
                    "/setCompletionListener" -> {
                        callResultSuccess(setCompletionListener(params))
                    }
                    "/pairDevice" -> {
                        callResultSuccess(pairDevice(params))
                    }
                    "/pairDeviceWithAddress" -> {
                        callResultSuccess(pairDeviceWithAddress(params))
                    }
                    "/stopDevicePairing" -> {
                        callResultSuccess(stopDevicePairing(params))
                    }
                    "/createOperationalCertificate" -> {
                        callResultSuccess(createOperationalCertificate(params))
                    }
                    "/publicKeyFromCSR" -> {
                        callResultSuccess(publicKeyFromCSR(params))
                    }
                    "/onNOCChainGeneration" -> {
                        callResultSuccess(onNOCChainGeneration(params))
                    }
                    "/continueCommissioning" -> {
                        callResultSuccess(continueCommissioning(params))
                    }
                    "/setDeviceAttestationDelegate" -> {
                        callResultSuccess(setDeviceAttestationDelegate(params))
                    }
                    "/deleteDeviceController" -> {
                        callResultSuccess(deleteDeviceController(params, owner ?: anonymousControllerOwner))
                    }
                    "/invoke" -> {
                        callResultSuccess(invoke(params))
                    }
                    "/subscribe" -> {
                        callResultSuccess(subscribe(params))
                    }
                    "/read" -> {
                        callResultSuccess(read(params))
                    }
                    "/write" -> {
                        callResultSuccess(write(params))
                    }
                    "/connectedDevice" -> {
                        callResultSuccess(connectedDevice(params))
                    }
                    "/releaseConnectContext" -> {
                        callResultSuccess(releaseConnectContext(params))
                    }
                    "/openPairingWindowWithPIN" -> {
                        callResultSuccess(openPairingWindowWithPIN(params))
                    }
                    "/getFabricIndex" -> {
                        callResultSuccess(getFabricIndex(params))
                    }
                    "/unSubscribe" -> {
                        callResultSuccess(unSubscribe(params))
                    }
                    "/onCloseBleComplete" -> {
                        callResultSuccess(onCloseBleComplete(params))
                    }
                    else -> {
                        throw Exception("Unable handle path: ${path}")
                    }
                }
            } catch (e: Exception) {
                logDeviceControlException("Device control request $path", e)
                if (owner !is FlutterMatterPlugin || owner.isAttachedToEngine()) {
                    callResultError(e)
                }
            } finally {
                if (previousOwner == null) {
                    deviceControlRequestOwner.remove()
                } else {
                    deviceControlRequestOwner.set(previousOwner)
                }
            }
        }
    } catch (e: RejectedExecutionException) {
        controllerLifecycle.poisonIfInUse()
        logDeviceControlException("Device control request submission $path", e)
        if (owner !is FlutterMatterPlugin || owner.isAttachedToEngine()) {
            callResultError(e)
        }
    }
}

private fun mapChipAttributePath(jsonObject: JSONObject): ChipAttributePath {
    val endpointId = jsonObject.optJSONObject("endpointId")
    val clusterId = jsonObject.optJSONObject("clusterId")
    val attributeId = jsonObject.optJSONObject("attributeId")
    return ChipAttributePath.newInstance(
        ChipPathId.forId(endpointId.optLong("id")),
        ChipPathId.forId(clusterId.optLong("id")),
        ChipPathId.forId(attributeId.optLong("id"))
    )
}

private fun mapAttributeWriteRequest(jsonObject: JSONObject): AttributeWriteRequest {
    val endpointId = jsonObject.optJSONObject("endpointId")
    val clusterId = jsonObject.optJSONObject("clusterId")
    val attributeId = jsonObject.optJSONObject("attributeId")
    val tlv = jsonObject.optJSONArray("tlv")
    val json = jsonObject.opt("json")
    if (tlv != null && tlv != JSONObject.NULL) {
        return AttributeWriteRequest.newInstance(
            ChipPathId.forId(endpointId.optLong("id")),
            ChipPathId.forId(clusterId.optLong("id")),
            ChipPathId.forId(attributeId.optLong("id")),
            tlv.toByteArray(),
        )
    } else if (json != JSONObject.NULL) {
        return AttributeWriteRequest.newInstance(
            ChipPathId.forId(endpointId.optLong("id")),
            ChipPathId.forId(clusterId.optLong("id")),
            ChipPathId.forId(attributeId.optLong("id")),
            json.toString(),
        )
    }
    throw Exception("tlv and json one of them cannot be empty")
}

private fun mapChipEventPath(jsonObject: JSONObject): ChipEventPath {
    val endpointId = jsonObject.optJSONObject("endpointId")
    val clusterId = jsonObject.optJSONObject("clusterId")
    val attributeId = jsonObject.optJSONObject("eventId")
    val isUrgent = jsonObject.optBoolean("isUrgent")
    return ChipEventPath.newInstance(
        ChipPathId.forId(endpointId.optLong("id")),
        ChipPathId.forId(clusterId.optLong("id")),
        ChipPathId.forId(attributeId.optLong("id")),
        isUrgent
    )
}

private fun AttributeState.toJson(): JSONObject {
    val jsonObject = JSONObject()
    jsonObject.put("tlv", JSONArray(tlv))
    jsonObject.put("json", jsonObject.toString())
    return jsonObject
}

private fun EventState.toJson(): JSONObject {
    val jsonObject = JSONObject().apply {
        put("tlv", JSONArray(tlv))
        put("json", json.toString())
        put("eventNumber", eventNumber)
        put("priorityLevel", priorityLevel)
        put("timestampType", timestampType)
        put("timestampValue", timestampValue)
        put("eventNumber", eventNumber)
    }
    return jsonObject
}

private fun Status.toJson(): JSONObject {
    return JSONObject().apply {
        put("status", status.id)
        put("clusterStatus", clusterStatus?.orElse(null))
    }
}


private fun ClusterState.toJson(): JSONObject {
    return JSONObject().apply {
        if (attributeStates != null) {
            put("attributes", JSONObject().apply { attributeStates.map { put(it.key.toString(), it.value.toJson()) } })
        }
        if (eventStatuses != null) {
            put("eventStatuses", JSONObject().apply { eventStatuses.map { put(it.key.toString(), JSONArray(it.value.map { v -> v.toJson() })) } })
        }
        if (attributeStatuses != null) {
            put("attributeStatuses",  JSONObject().apply { attributeStatuses.map { put(it.key.toString(), it.value.toJson()) } })
        }
        if (eventStates != null) {
            put("events", JSONObject().apply { eventStates.map { put(it.key.toString(), JSONArray(it.value.map { v -> v.toJson() })) }})
        }
        put("dataVersion", dataVersion?.orElse(null))
    }
}

private fun EndpointState.toJson(): JSONObject {
    return JSONObject().apply {
        put("clusters", JSONObject().apply{ clusterStates.map { put(it.key.toString(), it.value.toJson()) } })
    }
}

private fun NodeState.toJson(): JSONObject {
    return JSONObject().apply {
        put("endpoints", JSONObject().apply{ endpointStates.map { put(it.key.toString(), it.value.toJson()) } })
    }
}

private fun ChipPathId.toJson(): JSONObject {
    return JSONObject().apply {
        put("id", id)
        put("type", type.name)
    }
}

private fun ChipAttributePath.toJson(): JSONObject {
    return JSONObject().apply {
        put("endpointId", endpointId?.toJson())
        put("clusterId", clusterId?.toJson())
        put("attributeId", attributeId?.toJson())
    }
}

private fun mapControllerParams(jsonObject: JSONObject): ControllerParams {
    return ControllerParams.newBuilder().apply {
        setFabricId(jsonObject.optLong("fabricId"))
        setUdpListenPort(jsonObject.optLong("udpListenPort").toInt())
        setControllerVendorId(jsonObject.optLong("controllerVendorId").toInt())
        val failsafeTimerSeconds = jsonObject.optInt("failsafeTimerSeconds")
        if (failsafeTimerSeconds > 0) {
            setFailsafeTimerSeconds(jsonObject.optInt("failsafeTimerSeconds"))
        }
        val caseFailsafeTimerSeconds = jsonObject.optInt("caseFailsafeTimerSeconds")
        if (caseFailsafeTimerSeconds > 0) {
            setCASEFailsafeTimerSeconds(caseFailsafeTimerSeconds)
        }
        setAttemptNetworkScanWiFi(jsonObject.optBoolean("attemptNetworkScanWiFi"))
        setAttemptNetworkScanThread(jsonObject.optBoolean("attemptNetworkScanThread"))
        setSkipCommissioningComplete(jsonObject.optBoolean("skipCommissioningComplete"))
        setSkipAttestationCertificateValidation(jsonObject.optBoolean("skipAttestationCertificateValidation"))
        val countryCode = jsonObject.optString("countryCode")
        if (countryCode.isNotEmpty()) {
            setCountryCode(jsonObject.optString("countryCode"))
        }
        setRegulatoryLocation(jsonObject.optInt("regulatoryLocationType"))
        val keypairDelegateHandle = jsonObject.opt("keypairDelegateHandle")
        if (keypairDelegateHandle != null) {
            setKeypairDelegate(KeypairDelegateWarp(keypairDelegateHandle.toString()))
        }
        setRootCertificate(jsonObject.optJSONArray("rootCertificate")?.toByteArray())
        setIntermediateCertificate(jsonObject.optJSONArray("intermediateCertificate")?.toByteArray())
        setOperationalCertificate(jsonObject.optJSONArray("operationalCertificate")?.toByteArray())
        setIpk(jsonObject.optJSONArray("ipk")?.toByteArray())
        setAdminSubject(jsonObject.optLong("adminSubject"))
        setEnableServerInteractions(jsonObject.optBoolean("enableServerInteractions"))
    }.build()
}

private fun mapInvokeElement(jsonObject: JSONObject): InvokeElement {
    val endpointIdJson = jsonObject.optJSONObject("endpointId")!!
    val clusterIdJson = jsonObject.optJSONObject("clusterId")!!
    val commandIdJson = jsonObject.optJSONObject("commandId")!!
    val groupId = jsonObject.optInt("groupId")
    val tlv = jsonObject.optJSONArray("tlv")?.toByteArray()
    val json = jsonObject.opt("json")
    return InvokeElement.newInstance(
        ChipPathId.forId(endpointIdJson.optLong("id")),
        ChipPathId.forId(clusterIdJson.optLong("id")),
        ChipPathId.forId(commandIdJson.optLong("id")),
        tlv,
        if (json == JSONObject.NULL) null else json!!.toString()
    )
}

fun newDeviceControllerCall(
    params: String,
    owner: Any = anonymousControllerOwner
): String {
    if (!controllerLifecycle.beginCreation(owner)) {
        val message = when (controllerLifecycle.currentState()) {
            ControllerLifecycleGate.State.POISONED ->
                "Controller runtime is unavailable after a failed shutdown"
            else -> "Only one active Matter controller is allowed"
        }
        throw IllegalStateException(message)
    }

    try {
        if (owner is FlutterMatterPlugin) {
            owner.useControllerChannel()
        }
        val jsonObject = JSONObject(params)
        val controllerParams = mapControllerParams(jsonObject)
        val uuid = UUID.randomUUID().toString()
        val response = createFlutterRequestResult(0, JSONObject(mapOf("handle" to uuid)))
        val chipDeviceController = ChipDeviceController(controllerParams)

        if (owner is FlutterMatterPlugin && !owner.isAttachedToEngine()) {
            releaseUnregisteredController(owner, chipDeviceController)
            throw IllegalStateException("Plugin engine detached during controller creation")
        }

        try {
            controllerLifecycle.activate(uuid, chipDeviceController, owner)
        } catch (error: Exception) {
            releaseUnregisteredController(owner, chipDeviceController)
            throw error
        }
        return response
    } catch (error: Exception) {
        controllerLifecycle.cancelCreation(owner)
        throw error
    }
}

private fun releaseUnregisteredController(owner: Any, controller: ChipDeviceController) {
    try {
        controller.shutdownCommissioning()
    } catch (cleanupError: Throwable) {
        controllerLifecycle.poison()
        throw IllegalStateException("Controller creation cleanup failed", cleanupError)
    } finally {
        controllerLifecycle.cancelCreation(owner)
    }
}

fun createRootCertificate(params: String): String {
    val jsonObject = JSONObject(params)
//    val controlHandle = jsonObject.optString("handle")
    val keypairHandle = jsonObject.optString("keypairHandle")
    val issuerId = jsonObject.optLong("issuerId")
    val fabricId = if (jsonObject.isNull("fabricId"))  null else jsonObject.getLong("fabricId")
    //    val chipDeviceController = controls[controlHandle]
    val createRootCertificate: ByteArray? = ChipDeviceController.createRootCertificate(
        KeypairDelegateWarp(keypairHandle),
        issuerId, fabricId
    )

    if (createRootCertificate == null) {
        return createFlutterRequestResult(1, JSONObject())
    }
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to JSONArray(createRootCertificate))))
}


fun setNocChainIssuer(params: String): String {
    val jsonObject = JSONObject(params)
    val handle = jsonObject.optNotNull(jsonKeyHandle)
    val deviceController = Objects.requireNonNull(getDeviceController(handle.toString()), "Not found control handle $handle")
    deviceController!!.setNOCChainIssuer { csrInfo, attestationInfo ->
        try {
            val result = FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                createFlutterCallPath(deviceControllerHost, "NOCChainIssuer/onNOCChainGenerationNeeded"),
                JSONObject(
                    mapOf(
                        jsonKeyHandle to handle,
                        "csrInfo" to csrInfo.toJSONObject(),
                        "attestationInfo" to attestationInfo.toJSONObject()
                    )
                ).toString()
            )
            Objects.requireNonNull(
                result,
                createCallFlutterExceptionMessage("onNOCChainGenerationNeeded")
            )
        } catch (e: Exception) {
            logDeviceControlException(
                "NOCChainIssuer.onNOCChainGenerationNeeded",
                e
            )
        }
    }
    return createFlutterRequestResult(0, JSONObject())
}

fun setCompletionListener(params: String): String {
    val jsonObject = JSONObject(params)
    val handle = jsonObject.optNotNull(jsonKeyHandle)
    val deviceController = Objects.requireNonNull(getDeviceController(handle.toString()), "Not found control handle $handle")
    deviceController!!.setCompletionListener(object : ChipDeviceController.CompletionListener {

        private fun createParams(params: Map<String, Any?>): JSONObject  {
            return JSONObject(HashMap(params).apply {
                put(jsonKeyHandle, handle)
            })
        }

        override fun onConnectDeviceComplete() {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onConnectDeviceComplete")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, null)
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onConnectDeviceComplete"))
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onStatusUpdate(status: Int) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onStatusUpdate")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, createParams(mapOf("status" to status)).toString())
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onStatusUpdate"))
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onPairingComplete(errorCode: Long) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onPairingComplete")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, createParams(mapOf("errorCode" to errorCode)).toString())
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onPairingComplete"))
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onPairingDeleted(errorCode: Long) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onPairingDeleted")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, createParams(mapOf("errorCode" to errorCode)).toString())
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onPairingDeleted"))
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onCommissioningComplete(nodeId: Long, errorCode: Long) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onCommissioningComplete")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, createParams(mapOf("nodeId" to nodeId, "errorCode" to errorCode)).toString())
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onCommissioningComplete"))
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onReadCommissioningInfo(
            vendorId: Int,
            productId: Int,
            wifiEndpointId: Int,
            threadEndpointId: Int
        ) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onReadCommissioningInfo")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                        p,
                        createParams(mapOf("vendorId" to vendorId, "productId" to productId, "wifiEndpointId" to wifiEndpointId, "threadEndpointId" to threadEndpointId)).toString()
                    )
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onReadCommissioningInfo"))
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onCommissioningStageStart(nodeId: Long, stage: String) {
            // The Dart API exposes stage completion updates; preserve that contract for now.
            matterPrint("onCommissioningStageStart: $stage")
        }

        override fun onCommissioningStatusUpdate(nodeId: Long, stage: String?, errorCode: Long) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onCommissioningStatusUpdate")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, createParams(mapOf("stage" to stage, "nodeId" to nodeId, "errorCode" to errorCode)).toString())
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onCommissioningStatusUpdate"))
            } catch (e: Exception) {
                logDeviceControlException(
                    "CompletionListener.onCommissioningStatusUpdate",
                    e
                )
            }
        }

        override fun onNotifyChipConnectionClosed() {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onNotifyChipConnectionClosed")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, null)
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onNotifyChipConnectionClosed"))
            } catch (e: Exception) {
                logDeviceControlException(
                    "CompletionListener.onNotifyChipConnectionClosed",
                    e
                )
            }
        }

        override fun onCloseBleComplete() {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onCloseBleComplete")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, null)
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onCloseBleComplete"))
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onError(error: Throwable?) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onError")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                        p,
                        createParams(mapOf("error" to safeError(error))).toString()
                    )
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onCommissioningStatusUpdate"))
            } catch (e: Exception) {
                logDeviceControlException("CompletionListener.onError", e)
            }

        }

        override fun onOpCSRGenerationComplete(csr: ByteArray?) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onOpCSRGenerationComplete")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, createParams(mapOf("csr" to JSONArray(csr))).toString())
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onOpCSRGenerationComplete"))
            } catch (e: Exception) {
                logDeviceControlException(
                    "CompletionListener.onOpCSRGenerationComplete",
                    e
                )
            }
        }

        override fun onICDRegistrationInfoRequired() {
            try {
                val p = createFlutterCallPath(
                    deviceControllerHost,
                    "CompletionListener/onICDRegistrationInfoRequired"
                )
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, null)
                Objects.requireNonNull(
                    callResult,
                    createCallFlutterExceptionMessage("onICDRegistrationInfoRequired")
                )
            } catch (e: Exception) {
                logDeviceControlException(
                    "CompletionListener.onICDRegistrationInfoRequired",
                    e
                )
            }
        }

        override fun onICDRegistrationComplete(errorCode: Long, icdDeviceInfo: ICDDeviceInfo?) {
            try {
                val p = createFlutterCallPath(deviceControllerHost, "CompletionListener/onICDRegistrationComplete")
                val callResult =
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, createParams(mapOf("errorCode" to errorCode, "icdDeviceInfo" to icdDeviceInfo?.toJSONObject())).toString())
                Objects.requireNonNull(callResult, createCallFlutterExceptionMessage("onICDRegistrationComplete"))
            } catch (e: Exception) {
                logDeviceControlException(
                    "CompletionListener.onICDRegistrationComplete",
                    e
                )
            }
        }

    })
    return createFlutterRequestResult(0, JSONObject())
}

fun pairDevice(params: String): String {
    val jsonObject = JSONObject(params)
    val handle = jsonObject.requiredString(jsonKeyHandle)
    val control = getDeviceController(handle)
        ?: throw IllegalArgumentException("Not found control")
    val deviceId = jsonObject.requiredLong("deviceId")
    val connId = jsonObject.optionalInt("connId")
    val onboardingPayload = jsonObject.optionalString("onboardingPayload")
    var setupPincode = jsonObject.optionalLong("setupPincode")
    if (setupPincode == null && !onboardingPayload.isNullOrEmpty()) {
        val payload = onboardingPayload
        val op: OnboardingPayload
        if (payload.startsWith("MT:")) {
            op = OnboardingPayloadParser().parseQrCode(payload)
        } else {
            op = OnboardingPayloadParser().parseManualPairingCode(payload)
        }
        setupPincode = op.setupPinCode
    }
    val resolvedSetupPincode = setupPincode
        ?: return createFlutterRequestResult(1, JSONObject(mapOf("data" to "Unable get setupPincode")))
    val csrNonce = jsonObject.optJSONArray("csrNonce")?.toByteArray()
    val networkCredentialsJsonObject = jsonObject.optJSONObject("networkCredentials")
    val attestationDelegate = jsonObject.optionalString("attestationDelegate")
    val wifiCredentialsJSONObject = networkCredentialsJsonObject?.optJSONObject("wifiCredentials")
    val threadCredentialsJSONObject = networkCredentialsJsonObject?.optJSONObject("threadCredentials")
    val completionListenerHandle = jsonObject.optionalString("completionListener")
    val wifiCredentials = parseWiFiCredentialsFromJson(wifiCredentialsJSONObject)
    var threadCredentials: ThreadCredentials? = null
    if (threadCredentialsJSONObject != null) {
        threadCredentials = ThreadCredentials(threadCredentialsJSONObject.optJSONArray("operationalDataset").toByteArray())
    }
    var networkCredentials: NetworkCredentials? = null
    if (wifiCredentials != null) {
        networkCredentials = NetworkCredentials.forWiFi(wifiCredentials)
    } else if (threadCredentials != null) {
        networkCredentials = NetworkCredentials.forThread(threadCredentials)
    }
    val usableNetworkCredentials = networkCredentials
        ?: throw IllegalArgumentException(
            "networkCredentials must contain wifiCredentials or threadCredentials"
        )
    if (!attestationDelegate.isNullOrEmpty()) {
        val failSafeExpiryTimeoutSecs = jsonObject.optionalInt("failSafeExpiryTimeoutSecs") ?: 60
        control.setDeviceAttestationDelegate(failSafeExpiryTimeoutSecs) { devicePtr, attestationInfo, errorCode ->
            thread {
                try {
                    val p = createFlutterCallPath(
                        deviceControllerHost,
                        "DeviceAttestationDelegate/onDeviceAttestationCompleted"
                    )
                    val flutterResult = FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                        p,
                        JSONObject(
                            mapOf(
                                jsonKeyHandle to handle,
                                "devicePtr" to devicePtr,
                                "attestationInfo" to attestationInfo?.toJSONObject(),
                                "errorCode" to errorCode
                            )
                        ).toString()
                    )
                    Objects.requireNonNull(
                        flutterResult,
                        createCallFlutterExceptionMessage("onDeviceAttestationCompleted")
                    )
                } catch (e: Exception) {
                    logDeviceControlException(
                        "DeviceAttestationDelegate.onDeviceAttestationCompleted",
                        e
                    )
                }
            }
        }
    }
    if (!completionListenerHandle.isNullOrEmpty()) {
        setCompletionListener(params)
    }
    if (connId != null) {
        control.pairDevice(null, connId, deviceId, resolvedSetupPincode, csrNonce, usableNetworkCredentials)
        // invalici ${ChipDeviceController.connectionId}, unnecessary this value
        // ${ChipDeviceController.connectionId} will hinder the next pairDevice
        control.close()
    } else {
        if (onboardingPayload == null) {
            return createFlutterRequestResult(1, JSONObject(mapOf("data" to "onboardingPayload not set, connId not set")))
        }
        matterPrint("pairDeviceWithCode")
        val commissionParams = CommissionParameters.Builder()
            .setCsrNonce(csrNonce)
            .setNetworkCredentials(usableNetworkCredentials)
            .build()
        control.pairDeviceWithCode(deviceId, onboardingPayload, false, false, commissionParams)
    }
    return createFlutterRequestResult(0, JSONObject())
}

fun pairDeviceWithAddress(params: String): String {
    val jsonObject = JSONObject(params)
    val handle = jsonObject.requiredString(jsonKeyHandle)
    val control = getDeviceController(handle)
        ?: throw IllegalArgumentException("Not found control")
    val deviceId = jsonObject.requiredLong("deviceId")
    val address = jsonObject.requiredString("address")
    val port = jsonObject.requiredInt("port")
    val discriminator = jsonObject.requiredInt("discriminator")
    val setupPincode = jsonObject.requiredLong("setupPincode")
    val csrNonce = jsonObject.optJSONArray("csrNonce")?.toByteArray()
    val attestationDelegate = jsonObject.optionalString("attestationDelegate")
    val completionListenerHandle = jsonObject.optionalString("completionListener")

    if (!attestationDelegate.isNullOrEmpty()) {
        val failSafeExpiryTimeoutSecs = jsonObject.optionalInt("failSafeExpiryTimeoutSecs") ?: 60
        control.setDeviceAttestationDelegate(failSafeExpiryTimeoutSecs) { devicePtr, attestationInfo, errorCode ->
            thread {
                try {
                    val p = createFlutterCallPath(
                        deviceControllerHost,
                        "DeviceAttestationDelegate/onDeviceAttestationCompleted"
                    )
                    val flutterResult = FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                        p,
                        JSONObject(
                            mapOf(
                                jsonKeyHandle to handle,
                                "devicePtr" to devicePtr,
                                "attestationInfo" to attestationInfo?.toJSONObject(),
                                "errorCode" to errorCode
                            )
                        ).toString()
                    )
                    Objects.requireNonNull(
                        flutterResult,
                        createCallFlutterExceptionMessage("onDeviceAttestationCompleted")
                    )
                } catch (e: Exception) {
                    logDeviceControlException(
                        "DeviceAttestationDelegate.onDeviceAttestationCompleted",
                        e
                    )
                }
            }
        }
    }
    if (!completionListenerHandle.isNullOrEmpty()) {
        setCompletionListener(params)
    }

    val commissionParams = CommissionParameters.Builder()
        .setCsrNonce(csrNonce)
        .build()
    control.pairDeviceWithAddress(
        deviceId,
        address,
        port,
        discriminator,
        setupPincode,
        commissionParams
    )
    return createFlutterRequestResult(0, JSONObject())
}

fun setDeviceAttestationDelegate(params: String): String {
    val jsonObject = JSONObject(params)
    val handle = jsonObject.requiredString(jsonKeyHandle)
    val control = getDeviceController(handle)
        ?: throw IllegalArgumentException("Not found control")
    val failSafeExpiryTimeoutSecs = jsonObject.requiredInt("failSafeExpiryTimeoutSecs")
    control.setDeviceAttestationDelegate(failSafeExpiryTimeoutSecs) { devicePtr, attestationInfo, errorCode ->
        try {
            val p = createFlutterCallPath(
                deviceControllerHost,
                "DeviceAttestationDelegate/onDeviceAttestationCompleted"
            )
            val flutterResult = FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                p,
                JSONObject(
                    mapOf(
                        jsonKeyHandle to handle,
                        "devicePtr" to devicePtr,
                        "attestationInfo" to attestationInfo?.toJSONObject(),
                        "errorCode" to errorCode
                    )
                ).toString()
            )
            Objects.requireNonNull(
                flutterResult,
                createCallFlutterExceptionMessage("onDeviceAttestationCompleted")
            )
        } catch (e: Exception) {
            logDeviceControlException(
                "DeviceAttestationDelegate.onDeviceAttestationCompleted",
                e
            )
        }
    }
    return createFlutterRequestResult(0, JSONObject())
}

fun continueCommissioning(params: String): String {
    val jsonObject = JSONObject(params)
    val control = Objects.requireNonNull((getDeviceController(jsonObject.optNotNull(jsonKeyHandle).toString())), "Not found control")!!
    val devicePtr = jsonObject.optNotNull("devicePtr").toString().toLong()
    val ignoreAttestationFailure = jsonObject.optNotNull("ignoreAttestationFailure") == true
    control.continueCommissioning(devicePtr, ignoreAttestationFailure)
    return createFlutterRequestResult(0, JSONObject())
}

fun stopDevicePairing(params: String): String {
    val jsonObject = JSONObject(params)
    val control = Objects.requireNonNull((getDeviceController(jsonObject.optNotNull(jsonKeyHandle).toString())), "Not found control")!!
    val deviceId = jsonObject.optNotNull("deviceId").toString().toLong()
    control.stopDevicePairing(deviceId)
    return createFlutterRequestResult(0, JSONObject())
}

fun createOperationalCertificate(params: String): String {
    val jsonObject = JSONObject(params)
//    val control = Objects.requireNonNull((getDeviceController(jsonObject.optNotNull(jsonKeyHandle).toString())), "Not found control")!!
    val signingCertificate = Objects.requireNonNull(jsonObject.optJSONArray("signingCertificate"), "signingCertificate is Null").toByteArray()
    val operationalPublicKey = Objects.requireNonNull(jsonObject.optJSONArray("operationalPublicKey"), "operationalPublicKey is Null").toByteArray()
    val fabricId = jsonObject.optNotNull("fabricId").toString().toLong()
    val nodeId = jsonObject.optNotNull("nodeId").toString().toLong()
    val keypairHandle = jsonObject.optNotNull("keypairHandle").toString()
    val caseAuthenticatedTags = jsonObject.optJSONArray("caseAuthenticatedTags")?.toByteArray()
    val operationalCertificate = ChipDeviceController.createOperationalCertificate(
        KeypairDelegateWarp(keypairHandle),
        signingCertificate,
        operationalPublicKey,
        fabricId,
        nodeId,
        caseAuthenticatedTags?.map { it.toInt() }
    )
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to JSONArray(operationalCertificate))))
}

fun publicKeyFromCSR(params: String): String {
    val jsonObject = JSONObject(params)
//    val control = Objects.requireNonNull((getDeviceController(jsonObject.optNotNull(jsonKeyHandle).toString())), "Not found control")!!
    val csr = Objects.requireNonNull(jsonObject.optJSONArray("csr"), "crs is null").toByteArray()
    val publicKeyFromCSR = ChipDeviceController.publicKeyFromCSR(csr)
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to JSONArray(publicKeyFromCSR))))
}

fun onNOCChainGeneration(params: String): String {
    val jsonObject = JSONObject(params)
    val control = Objects.requireNonNull((getDeviceController(jsonObject.optNotNull(jsonKeyHandle).toString())), "Not found control")!!
    val controllerParamsJson = Objects.requireNonNull(
        jsonObject.optJSONObject("params"),
        "params is null"
    )
    // CHIP's Android JNI rejects a null intermediateCertificate with
    // CHIP_ERROR_BAD_REQUEST even though an empty ICAC is a valid chain.
    // Normalize null to an empty array; AutoCommissioner treats it as no ICAC.
    if (controllerParamsJson.isNull("intermediateCertificate")) {
        matterPrint("onNOCChainGeneration: using empty ICAC")
        controllerParamsJson.put("intermediateCertificate", JSONArray())
    }
    val controllerParams = mapControllerParams(controllerParamsJson)
    val onNOCChainGenerationResult = control.onNOCChainGeneration(controllerParams)
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to onNOCChainGenerationResult)))
}

fun deleteDeviceController(
    params: String,
    owner: Any = anonymousControllerOwner
): String {
    val jsonObject = JSONObject(params)
    val handle = jsonObject.optNotNull(jsonKeyHandle).toString()
    when (val decision = controllerLifecycle.beginShutdown(handle, owner)) {
        is ControllerLifecycleGate.ShutdownDecision.Ready -> {
            shutdownNativeController(decision.handle, decision.controller)
            return createFlutterRequestResult(0, JSONObject())
        }
        ControllerLifecycleGate.ShutdownDecision.HandleMismatch ->
            throw IllegalStateException("Controller handle does not match the active controller")
        ControllerLifecycleGate.ShutdownDecision.OwnerMismatch ->
            throw IllegalStateException("Controller is owned by another Flutter engine")
        ControllerLifecycleGate.ShutdownDecision.NoActiveController ->
            throw IllegalStateException("No active Matter controller")
        ControllerLifecycleGate.ShutdownDecision.Poisoned ->
            throw IllegalStateException("Controller runtime is unavailable after a failed shutdown")
    }
}

private fun shutdownNativeController(handle: String, controller: ChipDeviceController) {
    try {
        // This public JNI path stops the CHIP IO thread before shutting down the
        // controller and factory singleton. The Java pointer intentionally
        // remains until finalization; the wrapper's mIsInitialized guard makes
        // that later delete non-destructive and prevents a second shutdown.
        controller.shutdownCommissioning()
    } catch (error: Throwable) {
        controllerLifecycle.failShutdown()
        if (error is Exception) {
            throw error
        }
        throw IllegalStateException("Controller shutdown failed", error)
    }

    if (!controllerLifecycle.completeShutdown(handle)) {
        throw IllegalStateException("Controller lifecycle changed during shutdown")
    }
}

internal fun scheduleDeviceControllerShutdownOnEngineDetach(owner: Any) {
    try {
        deviceControllerExecutor.execute {
            when (val decision = controllerLifecycle.beginShutdown(expectedOwner = owner)) {
                is ControllerLifecycleGate.ShutdownDecision.Ready -> {
                    try {
                        shutdownNativeController(decision.handle, decision.controller)
                    } catch (error: Throwable) {
                        reportPlatformException("Engine detach controller shutdown", error)
                    }
                }
                ControllerLifecycleGate.ShutdownDecision.HandleMismatch,
                ControllerLifecycleGate.ShutdownDecision.OwnerMismatch,
                ControllerLifecycleGate.ShutdownDecision.NoActiveController,
                ControllerLifecycleGate.ShutdownDecision.Poisoned -> Unit
            }
        }
    } catch (error: RejectedExecutionException) {
        controllerLifecycle.poisonIfInUse()
        reportPlatformException("Engine detach controller shutdown submission", error)
    }
}

internal data class ParsedInvokeRequest(
    val timedRequestTimeoutMs: Int,
    val imTimeoutMs: Int,
    val suppressResponse: Boolean,
)

internal fun notifyInvokeConnectionFailure(
    callback: InvokeCallback,
    error: Exception,
    suppressResponse: Boolean,
) {
    callback.onError(error)
    if (suppressResponse) {
        callback.onDone()
    }
}

internal fun parseInvokeRequestOptions(jsonObject: JSONObject): ParsedInvokeRequest {
    val suppressResponse = jsonObject.optBoolean("suppressResponse", false)
    val timedRequestTimeoutMs = jsonObject.optInt("timedRequestTimeoutMs")
    require(!suppressResponse || timedRequestTimeoutMs <= 0) {
        "suppressResponse cannot be combined with timedRequestTimeoutMs > 0"
    }
    return ParsedInvokeRequest(
        timedRequestTimeoutMs = timedRequestTimeoutMs,
        imTimeoutMs = jsonObject.optInt("imTimeoutMs"),
        suppressResponse = suppressResponse,
    )
}

fun invoke(params: String): String {
    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    val callbackId = jsonObject.optNotNull("callback").toString()
    val nodeId = jsonObject.optNotNull("nodeId").toString().toLong()
    val invokeElement = mapInvokeElement(jsonObject.optJSONObject("invokeElement")!!)
    val requestOptions = parseInvokeRequestOptions(jsonObject)
    val timedRequestTimeoutMs = requestOptions.timedRequestTimeoutMs
    val imTimeoutMs = requestOptions.imTimeoutMs
    val suppressResponse = requestOptions.suppressResponse
    control.getConnectedDevicePointer(nodeId, object :
        GetConnectedDeviceCallbackJni.GetConnectedDeviceCallback {
            private val cb = object : InvokeCallback {
                override fun onError(ex: Exception?) {
                    try {
                        val p = createFlutterCallPath(deviceControllerHost, "InvokeCallback/onError")
                        val flutterResult = FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, JSONObject(mapOf(
                            jsonKeyHandle to controlId,
                            "invokeCallbackPoint" to callbackId,
                            "error" to safeError(ex)
                        )).toString())
                        Objects.requireNonNull(flutterResult, "Flutter InvokeCallback/onError result null")
                    } catch (e: Exception) {
                        logDeviceControlException("Device control callback", e)
                    }
                }

                override fun onResponse(invokeElement: InvokeElement, successCode: Long) {
                    try {
                        val p = createFlutterCallPath(deviceControllerHost, "InvokeCallback/onResponse")
                        val cbParams = JSONObject(mapOf(
                            jsonKeyHandle to controlId,
                            "invokeCallbackPoint" to callbackId,
                            "successCode" to successCode,
                            "invokeElement" to JSONObject(mapOf(
                                "endpointId" to JSONObject(mapOf(
                                    "id" to invokeElement.endpointId.id,
                                    "type" to invokeElement.endpointId.type.name
                                )),
                                "clusterId" to JSONObject(mapOf(
                                    "id" to invokeElement.clusterId.id,
                                    "type" to invokeElement.clusterId.type.name
                                )),
                                "commandId" to JSONObject(mapOf(
                                    "id" to invokeElement.commandId.id,
                                    "type" to invokeElement.commandId.type.name
                                )),
                                "groupId" to invokeElement.groupId?.orElse(null),
                                "tlv" to if (invokeElement.tlvByteArray == null) null else JSONArray(invokeElement.tlvByteArray),
                                "json" to if (invokeElement.jsonString == null) null else invokeElement.jsonString
                            )
                            )
                        ))
                        val flutterResult = FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, cbParams.toString()).toString()
                        Objects.requireNonNull(flutterResult, "Flutter InvokeCallback/onResponse result null")
                    } catch (e: Exception) {
                        logDeviceControlException("Device control callback", e)
                    }

                }

                override fun onDone() {
                    try {
                        val p = createFlutterCallPath(deviceControllerHost, "InvokeCallback/onDone")
                        val flutterResult = FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(p, JSONObject(mapOf(
                            jsonKeyHandle to controlId, "invokeCallbackPoint" to callbackId)).toString())
                        Objects.requireNonNull(flutterResult, "Flutter InvokeCallback/onDone result null")
                    } catch (e: Exception) {
                        logDeviceControlException("Device control callback", e)
                    }

                }
            }

            override fun onDeviceConnected(devicePointer: Long) {
                control.invokeWithManagedCallback(
                    cb,
                    devicePointer,
                    invokeElement,
                    timedRequestTimeoutMs,
                    imTimeoutMs,
                    suppressResponse
                )
            }

            override fun onConnectionFailure(nodeId: Long, error: Exception) {
                notifyInvokeConnectionFailure(cb, error, suppressResponse)
            }
        })

    return createFlutterRequestResult(0, JSONObject())
}

fun subscribe(params: String): String {
    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    val nodeId = jsonObject.optNotNull("nodeId").toString().toLong()
    val callbackHandle = jsonObject.optNotNull("callbackHandle").toString()
    val attributePathsJson = jsonObject.optJSONArray("attributePaths")
    val eventPathsJson = jsonObject.optJSONArray("eventPaths")
    val dataVersionFiltersJson = jsonObject.optJSONArray("dataVersionFilters")
    val minInterval = jsonObject.opt("minInterval")?.toString()?.toIntOrNull()
    val maxInterval = jsonObject.opt("maxInterval")?.toString()?.toIntOrNull()
    val keepSubscriptions = jsonObject.opt("keepSubscriptions") == true
    val isFabricFiltered = jsonObject.opt("isFabricFiltered") == true
    val imTimeoutMs = jsonObject.opt("imTimeoutMs")?.toString()?.toIntOrNull()
    val eventMin = jsonObject.opt("eventMin")?.toString()?.toIntOrNull()
    val connectDevicePointer = jsonObject.opt("connectContext")
    var attributePaths: ArrayList<ChipAttributePath>? = null
    if (attributePathsJson != null && attributePathsJson != JSONObject.NULL) {
        attributePaths = ArrayList()
        for (i in 0 until attributePathsJson.length()) {
            val obj = attributePathsJson.optJSONObject(i)
            attributePaths.add(mapChipAttributePath(obj))
        }
    }
    var eventPaths: ArrayList<ChipEventPath>? = null
    if (eventPathsJson != null && eventPathsJson != JSONObject.NULL) {
        eventPaths = ArrayList()
        for (i in 0 until eventPathsJson.length()) {
            eventPaths.add(mapChipEventPath(eventPathsJson.optJSONObject(i)))
        }
    }
    var dataVersionFilters: ArrayList<DataVersionFilter>? = null
    if (dataVersionFiltersJson != null && dataVersionFiltersJson != JSONObject.NULL) {
        dataVersionFilters = ArrayList()
        for (i in 0 until dataVersionFiltersJson.length()) {
            val obj = dataVersionFiltersJson.optJSONObject(i)
            val endpointId = obj.optJSONObject("endpointId")
            val clusterId = obj.optJSONObject("clusterId")
            val dataVersion = obj.optLong("dataVersion")
            dataVersionFilters.add(
                DataVersionFilter.newInstance(
                    ChipPathId.forId(endpointId.optLong("id")),
                    ChipPathId.forId(clusterId.optLong("id")),
                    dataVersion
                )
            )
        }
    }

    val reportCallback = object : ReportCallback {
        override fun onError(
            attributePath: ChipAttributePath?,
            eventPath: ChipEventPath?,
            e: java.lang.Exception
        ) {
            logDeviceControlException("SubscriptionCallback.onError", e)
            val p = createFlutterCallPath(deviceControllerHost, "SubscriptionCallback/onError")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(
                        jsonKeyHandle to controlId,
                        "subscriptionCallbackPoint" to callbackHandle,
                        "error" to safeError(e),
                    )).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onReport(nodeState: NodeState?) {
            val p = createFlutterCallPath(deviceControllerHost, "SubscriptionCallback/onReport")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(jsonKeyHandle to controlId, "subscriptionCallbackPoint" to callbackHandle, "nodeState" to nodeState?.toJson())).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onDone() {
            val p = createFlutterCallPath(deviceControllerHost, "SubscriptionCallback/onDone")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(jsonKeyHandle to controlId, "subscriptionCallbackPoint" to callbackHandle)).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }
    }

    if (connectDevicePointer == JSONObject.NULL || connectDevicePointer == null) {
        control.getConnectedDevicePointer(nodeId, object : GetConnectedDeviceCallbackJni.GetConnectedDeviceCallback {
            override fun onDeviceConnected(devicePointer: Long) {
                control.subscribeToPathWithManagedCallback(
                    { subscriptionId ->
                        val p = createFlutterCallPath(deviceControllerHost, "SubscriptionCallback/onSubscriptionEstablished")
                        try {
                            FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                                p,
                                JSONObject(mapOf(jsonKeyHandle to controlId, "subscriptionCallbackPoint" to callbackHandle, "subscriptionId" to subscriptionId)).toString())
                        } catch (e: Exception) {
                            logDeviceControlException("Device control callback", e)
                        }
                    },
                    null,
                    reportCallback,
                    devicePointer,
                    attributePaths,
                    eventPaths,
                    dataVersionFilters,
                    minInterval ?: 0,
                    maxInterval ?: 0,
                    keepSubscriptions,
                    isFabricFiltered,
                    imTimeoutMs ?: 0,
                )
            }

            override fun onConnectionFailure(nodeId: Long, error: java.lang.Exception?) {
                reportCallback.onError(null, null, error ?: RuntimeException("onConnectionFailure"))
                reportCallback.onDone()
            }
        })
    } else {
        control.subscribeToPathWithManagedCallback(
            { subscriptionId ->
                val p = createFlutterCallPath(deviceControllerHost, "SubscriptionCallback/onSubscriptionEstablished")
                try {
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                        p,
                        JSONObject(mapOf(jsonKeyHandle to controlId, "subscriptionCallbackPoint" to callbackHandle, "subscriptionId" to subscriptionId)).toString())
                } catch (e: Exception) {
                    logDeviceControlException("Device control callback", e)
                }
            },
            null,
            reportCallback,
            connectDevicePointer.toString().toLong(),
            attributePaths,
            eventPaths,
            dataVersionFilters,
            minInterval ?: 0,
            maxInterval ?: 0,
            keepSubscriptions,
            isFabricFiltered,
            imTimeoutMs ?: 0,
        )
    }

    return createFlutterRequestResult(0, JSONObject())
}

fun read(params: String): String {

    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    val callbackHandle = jsonObject.optNotNull("callbackHandle").toString()
    val nodeId = jsonObject.optNotNull("nodeId").toString().toLong()
    val attributePathsJson = jsonObject.optJSONArray("attributePaths")
    val eventPathsJson = jsonObject.optJSONArray("eventPaths")
    val connectDevicePointer = jsonObject.opt("connectContext")
    val dataVersionFiltersJson = jsonObject.optJSONArray("dataVersionFilters")
    val isFabricFiltered = jsonObject.opt("isFabricFiltered") == true
    val imTimeoutMs = jsonObject.opt("imTimeoutMs")?.toString()?.toIntOrNull()
    val eventMin = jsonObject.opt("eventMin")?.toString()?.toLongOrNull()
    var attributePaths: ArrayList<ChipAttributePath>? = null
    if (attributePathsJson != null && attributePathsJson != JSONObject.NULL) {
        attributePaths = ArrayList()
        for (i in 0 until attributePathsJson.length()) {
            val obj = attributePathsJson.optJSONObject(i)
            attributePaths.add(mapChipAttributePath(obj))
        }
    }
    var eventPaths: ArrayList<ChipEventPath>? = null
    if (eventPathsJson != null && eventPathsJson != JSONObject.NULL) {
        eventPaths = ArrayList()
        for (i in 0 until eventPathsJson.length()) {
            eventPaths.add(mapChipEventPath(eventPathsJson.optJSONObject(i)))
        }
    }
    var dataVersionFilters: ArrayList<DataVersionFilter>? = null
    if (dataVersionFiltersJson != null && dataVersionFiltersJson != JSONObject.NULL) {
        dataVersionFilters = ArrayList()
        for (i in 0 until dataVersionFiltersJson.length()) {
            val obj = dataVersionFiltersJson.optJSONObject(i)
            val endpointId = obj.optJSONObject("endpointId")
            val clusterId = obj.optJSONObject("clusterId")
            val dataVersion = obj.optLong("dataVersion")
            dataVersionFilters.add(
                DataVersionFilter.newInstance(
                    ChipPathId.forId(endpointId.optLong("id")),
                    ChipPathId.forId(clusterId.optLong("id")),
                    dataVersion
                )
            )
        }
    }
    val reportCallback = object : ReportCallback {
        override fun onError(
            attributePath: ChipAttributePath?,
            eventPath: ChipEventPath?,
            e: java.lang.Exception
        ) {
            val p = createFlutterCallPath(deviceControllerHost, "ReportCallback/onError")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(
                        mapOf(
                            jsonKeyHandle to controlId,
                            "reportCallbackPoint" to callbackHandle,
                            "error" to safeError(e)
                        )
                    ).toString()
                )
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onReport(nodeState: NodeState?) {
            val p = createFlutterCallPath(deviceControllerHost, "ReportCallback/onReport")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(jsonKeyHandle to controlId, "reportCallbackPoint" to callbackHandle, "nodeState" to nodeState?.toJson())).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onDone() {
            val p = createFlutterCallPath(deviceControllerHost, "ReportCallback/onDone")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(jsonKeyHandle to controlId, "reportCallbackPoint" to callbackHandle)).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }
    }

    if (connectDevicePointer == JSONObject.NULL || connectDevicePointer == null) {
        control.getConnectedDevicePointer(nodeId, object : GetConnectedDeviceCallbackJni.GetConnectedDeviceCallback {

            override fun onDeviceConnected(devicePointer: Long) {
                control.readPathWithManagedCallback(reportCallback, devicePointer, attributePaths, eventPaths, isFabricFiltered, imTimeoutMs ?: 0, eventMin)
            }

            override fun onConnectionFailure(nodeId: Long, error: java.lang.Exception?) {
                reportCallback.onError(null, null, error ?: RuntimeException("onConnectionFailure"))
                reportCallback.onDone()
            }

        })
    } else {
        control.readPathWithManagedCallback(reportCallback, connectDevicePointer.toString().toLong(), attributePaths, eventPaths, isFabricFiltered, imTimeoutMs ?: 0, eventMin)
    }


    return createFlutterRequestResult(0, JSONObject())
}

fun write(params: String): String {

    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    val attributeListJson = jsonObject.optJSONArray("attributeList")
    var attributePaths: ArrayList<AttributeWriteRequest>? = null
    val callbackHandle = jsonObject.optNotNull("callbackHandle").toString()
    val nodeId = jsonObject.optNotNull("nodeId").toString().toLong()
    val imTimeoutMs = jsonObject.opt("imTimeoutMs")?.toString()?.toIntOrNull()
    val timedRequestTimeoutMs = jsonObject.opt("timedRequestTimeoutMs")?.toString()?.toIntOrNull()
    val connectDevicePointer = jsonObject.opt("connectContext")
    if (attributeListJson != null && attributeListJson != JSONObject.NULL) {
        attributePaths = ArrayList()
        for (i in 0 until attributeListJson.length()) {
            val obj = attributeListJson.optJSONObject(i)
            attributePaths.add(mapAttributeWriteRequest(obj))
        }
    }

    val wc = object : WriteAttributesCallback {
        override fun onError(attributePath: ChipAttributePath?, e: java.lang.Exception?) {
            val p = createFlutterCallPath(deviceControllerHost, "WriteAttributesCallback/onError")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(
                        jsonKeyHandle to controlId,
                        "writeAttributesCallbackPoint" to callbackHandle,
                        "error" to safeError(e),
                        "attributePath" to attributePath?.toJson()
                    ),
                    ).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onResponse(attributePath: ChipAttributePath?, status: Status?) {
            val p = createFlutterCallPath(deviceControllerHost, "WriteAttributesCallback/onResponse")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(
                        jsonKeyHandle to controlId,
                        "writeAttributesCallbackPoint" to callbackHandle,
                        "status" to status?.toJson(),
                        "attributePath" to attributePath?.toJson()
                    ),
                    ).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onDone() {
            val p = createFlutterCallPath(deviceControllerHost, "WriteAttributesCallback/onDone")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(jsonKeyHandle to controlId, "writeAttributesCallbackPoint" to callbackHandle)).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }
    }

    if (connectDevicePointer == JSONObject.NULL || connectDevicePointer == null) {
        control.getConnectedDevicePointer(nodeId, object : GetConnectedDeviceCallbackJni.GetConnectedDeviceCallback {
            override fun onDeviceConnected(devicePointer: Long) {
                control.writeWithManagedCallback(wc, devicePointer, attributePaths, timedRequestTimeoutMs ?: 0, imTimeoutMs ?: 0)
            }

            override fun onConnectionFailure(nodeId: Long, error: java.lang.Exception?) {
                wc.onError(null, error ?: RuntimeException("onConnectionFailure"))
                wc.onDone()
            }
        })
    } else {
        control.writeWithManagedCallback(wc, connectDevicePointer.toString().toLong(), attributePaths, timedRequestTimeoutMs ?: 0, imTimeoutMs ?: 0)
    }

    return createFlutterRequestResult(0, JSONObject())
}

fun connectedDevice(params: String): String {
    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    val nodeId = jsonObject.optNotNull("nodeId").toString().toLong()
    val callbackHandle = jsonObject.optNotNull("callbackHandle").toString()
    control.getConnectedDevicePointer(nodeId, object : GetConnectedDeviceCallbackJni.GetConnectedDeviceCallback {
        override fun onDeviceConnected(devicePointer: Long) {
            val p = createFlutterCallPath(deviceControllerHost, "ConnectedDeviceCallback/onDeviceConnected")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(mapOf(jsonKeyHandle to controlId, "callbackHandle" to callbackHandle, "context" to devicePointer)).toString())
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }

        override fun onConnectionFailure(nodeId: Long, error: java.lang.Exception?) {
            val p = createFlutterCallPath(deviceControllerHost, "ConnectedDeviceCallback/onConnectionFailure")
            try {
                FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                    p,
                    JSONObject(
                        mapOf(
                            jsonKeyHandle to controlId,
                            "callbackHandle" to callbackHandle,
                            "nodeId" to nodeId,
                            "error" to safeError(error)
                        )
                    ).toString()
                )
            } catch (e: Exception) {
                logDeviceControlException("Device control callback", e)
            }
        }
    })
    return createFlutterRequestResult(0, JSONObject())
}

fun releaseConnectContext(params: String): String {
    val jsonObject = JSONObject(params)
    val controlContext = jsonObject.optNotNull("connectContext").toString().toLong()
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    control.releaseConnectedDevicePointer(controlContext)
    return createFlutterRequestResult(0, JSONObject())
}

fun openPairingWindowWithPIN(params: String): String {
    val jsonObject = JSONObject(params)
    val controlContext = jsonObject.optNotNull("connectContext").toString().toLong()
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    val duration = jsonObject.optNotNull("duration").toString().toInt()
    val discriminator = jsonObject.optNotNull("discriminator").toString().toInt()
    val setupPIN = jsonObject.optNotNull("setupPIN").toString().toLong()
    val callbackHandle = jsonObject.optNotNull("callbackHandle").toString()
    val success = control.openPairingWindowWithPINCallback(
        controlContext,
        duration,
        1000,
        discriminator,
        setupPIN,
        object : chip.devicecontroller.OpenCommissioningCallback {
            override fun onError(status: Int, deviceId: Long) {
                val p =
                    createFlutterCallPath(deviceControllerHost, "OpenCommissioningCallback/onError")
                try {
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                        p,
                        JSONObject(
                            mapOf(
                                jsonKeyHandle to controlId,
                                "callbackHandle" to callbackHandle,
                                "status" to status,
                                "connectContext" to deviceId
                            )
                        ).toString()
                    )
                } catch (e: Exception) {
                    logDeviceControlException("Device control callback", e)
                }
            }

            override fun onSuccess(deviceId: Long, manualPairingCode: String?, qrCode: String?) {
                val p = createFlutterCallPath(
                    deviceControllerHost,
                    "OpenCommissioningCallback/onSuccess"
                )
                try {
                    FlutterMatterPlugin.externalChannel?.invokeMethodBlockGet(
                        p,
                        JSONObject(
                            mapOf(
                                jsonKeyHandle to controlId,
                                "callbackHandle" to callbackHandle,
                                "connectContext" to deviceId,
                                "manualPairingCode" to manualPairingCode,
                                "qrCode" to qrCode
                            )
                        ).toString()
                    )
                } catch (e: Exception) {
                    logDeviceControlException("Device control callback", e)
                }
            }
        })
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to success)))
}

fun unPairDevice(params: String): String {
    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    val nodeId = jsonObject.optNotNull("nodeId").toString().toLong()
    control.unpairDevice(nodeId)
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to true)))
}

fun getFabricIndex(params: String): String {
    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to control.getFabricIndex())))
}

fun unSubscribe(params: String): String {
    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    val nodeId = jsonObject.optNotNull("nodeId").toString().toLong()
    val fabricIndex = jsonObject.optNotNull("fabricIndex").toString().toInt()
    val subscriptionId = jsonObject.optNotNull("subscriptionId").toString().toLong()
    control.shutdownSubscriptions(fabricIndex, nodeId, subscriptionId)
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to true))) 
}

fun onCloseBleComplete(params: String): String {
    val jsonObject = JSONObject(params)
    val controlId = jsonObject.optNotNull(jsonKeyHandle).toString()
    val control = Objects.requireNonNull((getDeviceController(controlId)), "Not found control")!!
    control.onCloseBleComplete(0 /** Don't care this param */)
    return createFlutterRequestResult(0, JSONObject(mapOf("data" to true))) 
}
