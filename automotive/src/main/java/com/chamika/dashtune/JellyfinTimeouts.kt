package com.chamika.dashtune

import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.RawResponse
import org.jellyfin.sdk.api.sockets.SocketApi
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.DeviceInfo
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * Marks a coroutine whose Jellyfin requests may take longer than a browse can wait. Library
 * sync runs under it: nobody is waiting on a sync, and the first requests of a drive often
 * need more than the 7s every other call is held to.
 */
object PatientRequests : AbstractCoroutineContextElement(PatientRequestsKey)

private object PatientRequestsKey : CoroutineContext.Key<PatientRequests>

/** True inside a coroutine running under [PatientRequests]. */
suspend fun requestsArePatient(): Boolean = coroutineContext[PatientRequestsKey] != null

/**
 * One API client with two sets of timeouts, picked per request by [PatientRequests]. The SDK
 * fixes timeouts per client, and the media tree is shared by browse and sync.
 */
class PatienceAwareApiClient(
    private val standard: ApiClient,
    private val patient: ApiClient,
) : ApiClient() {

    companion object {
        /** Short enough that no call outlives the session callback timeouts (issue #31). */
        val STANDARD_OPTIONS = HttpClientOptions(
            connectTimeout = 5.seconds,
            requestTimeout = 7.seconds,
            socketTimeout = 7.seconds,
        )

        val PATIENT_OPTIONS = HttpClientOptions(
            connectTimeout = 10.seconds,
            requestTimeout = 20.seconds,
            socketTimeout = 20.seconds,
        )
    }

    override val baseUrl: String? get() = standard.baseUrl
    override val accessToken: String? get() = standard.accessToken
    override val clientInfo: ClientInfo get() = standard.clientInfo
    override val deviceInfo: DeviceInfo get() = standard.deviceInfo
    override val httpClientOptions: HttpClientOptions get() = standard.httpClientOptions
    override val webSocket: SocketApi get() = standard.webSocket

    override fun update(
        baseUrl: String?,
        accessToken: String?,
        clientInfo: ClientInfo,
        deviceInfo: DeviceInfo,
    ) {
        standard.update(baseUrl, accessToken, clientInfo, deviceInfo)
        patient.update(baseUrl, accessToken, clientInfo, deviceInfo)
    }

    override suspend fun request(
        method: HttpMethod,
        pathTemplate: String,
        pathParameters: Map<String, Any?>,
        queryParameters: Map<String, Any?>,
        requestBody: Any?,
    ): RawResponse {
        val client = if (requestsArePatient()) patient else standard
        return client.request(method, pathTemplate, pathParameters, queryParameters, requestBody)
    }
}
