package one.wabbit.web.nasadonki

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import one.wabbit.web.common.Etiquette
import one.wabbit.web.common.RetryAction
import one.wabbit.web.common.RetryPolicy
import one.wabbit.web.common.Schedule
import one.wabbit.web.common.Timeouts
import one.wabbit.web.common.applyEtiquette
import one.wabbit.web.common.applyTimeouts
import one.wabbit.web.common.parseRetryAfterHeader
import one.wabbit.web.common.runWithRetry
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val NasaDonkiJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        isLenient = true
        coerceInputValues = true
    }

/** Default NASA DONKI API base URL used by [NasaDonkiApi.Config]. */
const val NASA_DONKI_BASE_URL: String = "https://api.nasa.gov/DONKI"

/**
 * NASA's public demo key.
 *
 * This is suitable for examples and smoke checks but is rate-limited aggressively and should be
 * replaced with a real key for any sustained usage.
 */
const val NASA_DONKI_DEMO_API_KEY: String = "DEMO_KEY"

/** Instrument descriptor used throughout DONKI event payloads. */
@Serializable
data class NasaDonkiInstrument(
    val displayName: String? = null,
)

/** Lightweight reference to another DONKI activity related to the current event. */
@Serializable
data class NasaDonkiLinkedEvent(
    val activityID: String? = null,
)

/** Reference to an alert or notification emitted for an event. */
@Serializable
data class NasaDonkiNotificationReference(
    val messageID: String? = null,
    val messageIssueTime: String? = null,
    val messageURL: String? = null,
)

/** Single Kp observation included in a DONKI geomagnetic storm payload. */
@Serializable
data class NasaDonkiKpIndex(
    val observedTime: String? = null,
    val kpIndex: Double? = null,
    val source: String? = null,
)

/** Predicted or observed impact entry inside a WSA-Enlil simulation. */
@Serializable
data class NasaDonkiEnlilImpact(
    val isGlancingBlow: Boolean? = null,
    val location: String? = null,
    val arrivalTime: String? = null,
)

/** IPS event embedded in a WSA-Enlil simulation result. */
@Serializable
data class NasaDonkiEnlilIpsEntry(
    val activityID: String? = null,
    val location: String? = null,
    val eventTime: String? = null,
    val instruments: List<NasaDonkiInstrument> = emptyList(),
)

/**
 * One CME input used by a WSA-Enlil simulation.
 *
 * DONKI has shipped both `halfAngle` and the misspelled `halfAngel`, plus both `cmeID` and
 * `cmeid`, so this model keeps both wire forms and exposes normalized accessors.
 */
@Serializable
data class NasaDonkiWsaEnlilCmeInput(
    @SerialName("cmeStartTime") val cmeStartTime: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val speed: Double? = null,
    @SerialName("halfAngle") val halfAngle: Double? = null,
    @SerialName("halfAngel") val halfAngel: Double? = null,
    @SerialName("time21_5") val time21_5: String? = null,
    @SerialName("cmeID") val cmeId: String? = null,
    @SerialName("cmeid") val cmeIdLegacy: String? = null,
) {
    /** Preferred half-angle value across both legacy and current DONKI field spellings. */
    val normalizedHalfAngle: Double? get() = halfAngle ?: halfAngel

    /** Preferred CME identifier across both legacy and current DONKI field spellings. */
    val normalizedCmeId: String? get() = cmeId ?: cmeIdLegacy
}

/** WSA-Enlil simulation record returned by the DONKI simulation endpoint and CME analyses. */
@Serializable
data class NasaDonkiEnlilSimulation(
    val simulationID: String? = null,
    val modelCompletionTime: String? = null,
    val au: Double? = null,
    val cmeInputs: List<NasaDonkiWsaEnlilCmeInput> = emptyList(),
    val estimatedShockArrivalTime: String? = null,
    val estimatedDuration: Double? = null,
    @SerialName("rmin_re") val rminRe: Double? = null,
    @SerialName("kp_18") val kp18: Double? = null,
    @SerialName("kp_90") val kp90: Double? = null,
    @SerialName("kp_135") val kp135: Double? = null,
    @SerialName("kp_180") val kp180: Double? = null,
    val isEarthGB: Boolean? = null,
    val isEarthMinorImpact: Boolean? = null,
    val link: String? = null,
    val impactList: List<NasaDonkiEnlilImpact> = emptyList(),
    val ipsList: List<NasaDonkiEnlilIpsEntry> = emptyList(),
    val cmeIDs: List<String> = emptyList(),
)

/** Coronal mass ejection analysis record from `/CMEAnalysis`. */
@Serializable
data class NasaDonkiCmeAnalysis(
    @SerialName("time21_5") val time21_5: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val halfAngle: Double? = null,
    val speed: Double? = null,
    val type: String? = null,
    val isMostAccurate: Boolean? = null,
    @SerialName("associatedCMEID") val associatedCmeId: String? = null,
    val note: String? = null,
    val catalog: String? = null,
    val featureCode: String? = null,
    val imageType: String? = null,
    val measurementTechnique: String? = null,
    val levelOfData: Int? = null,
    val tilt: Double? = null,
    val minorHalfWidth: Double? = null,
    val speedMeasuredAtHeight: Double? = null,
    val submissionTime: String? = null,
    val link: String? = null,
    val enlilList: List<NasaDonkiEnlilSimulation> = emptyList(),
)

/** Coronal mass ejection record from `/CME`. */
@Serializable
data class NasaDonkiCme(
    val activityID: String? = null,
    val catalog: String? = null,
    val startTime: String? = null,
    val instruments: List<NasaDonkiInstrument> = emptyList(),
    val sourceLocation: String? = null,
    val activeRegionNum: Int? = null,
    val note: String? = null,
    val submissionTime: String? = null,
    val versionId: Int? = null,
    val link: String? = null,
    val cmeAnalyses: List<NasaDonkiCmeAnalysis> = emptyList(),
    val linkedEvents: List<NasaDonkiLinkedEvent> = emptyList(),
    val sentNotifications: List<NasaDonkiNotificationReference> = emptyList(),
)

/** Geomagnetic storm record from `/GST`. */
@Serializable
data class NasaDonkiGeomagneticStorm(
    val gstID: String? = null,
    val startTime: String? = null,
    val allKpIndex: List<NasaDonkiKpIndex> = emptyList(),
    val link: String? = null,
    val linkedEvents: List<NasaDonkiLinkedEvent> = emptyList(),
    val submissionTime: String? = null,
    val versionId: Int? = null,
    val sentNotifications: List<NasaDonkiNotificationReference> = emptyList(),
)

/** Interplanetary shock record from `/IPS`. */
@Serializable
data class NasaDonkiInterplanetaryShock(
    val catalog: String? = null,
    val activityID: String? = null,
    val location: String? = null,
    val eventTime: String? = null,
    val submissionTime: String? = null,
    val versionId: Int? = null,
    val link: String? = null,
    val instruments: List<NasaDonkiInstrument> = emptyList(),
    val linkedEvents: List<NasaDonkiLinkedEvent> = emptyList(),
    val sentNotifications: List<NasaDonkiNotificationReference> = emptyList(),
)

/** Solar flare record from `/FLR`. */
@Serializable
data class NasaDonkiSolarFlare(
    val flrID: String? = null,
    val catalog: String? = null,
    val instruments: List<NasaDonkiInstrument> = emptyList(),
    val beginTime: String? = null,
    val peakTime: String? = null,
    val endTime: String? = null,
    val classType: String? = null,
    val sourceLocation: String? = null,
    val activeRegionNum: Int? = null,
    val note: String? = null,
    val submissionTime: String? = null,
    val versionId: Int? = null,
    val link: String? = null,
    val linkedEvents: List<NasaDonkiLinkedEvent> = emptyList(),
    val sentNotifications: List<NasaDonkiNotificationReference> = emptyList(),
)

/** Solar energetic particle event record from `/SEP`. */
@Serializable
data class NasaDonkiSolarEnergeticParticle(
    val sepID: String? = null,
    val eventTime: String? = null,
    val instruments: List<NasaDonkiInstrument> = emptyList(),
    val submissionTime: String? = null,
    val versionId: Int? = null,
    val link: String? = null,
    val linkedEvents: List<NasaDonkiLinkedEvent> = emptyList(),
    val sentNotifications: List<NasaDonkiNotificationReference> = emptyList(),
)

/** Magnetopause crossing event record from `/MPC`. */
@Serializable
data class NasaDonkiMagnetopauseCrossing(
    val mpcID: String? = null,
    val eventTime: String? = null,
    val instruments: List<NasaDonkiInstrument> = emptyList(),
    val submissionTime: String? = null,
    val versionId: Int? = null,
    val link: String? = null,
    val linkedEvents: List<NasaDonkiLinkedEvent> = emptyList(),
    val sentNotifications: List<NasaDonkiNotificationReference> = emptyList(),
)

/** Radiation belt enhancement event record from `/RBE`. */
@Serializable
data class NasaDonkiRadiationBeltEnhancement(
    val rbeID: String? = null,
    val eventTime: String? = null,
    val instruments: List<NasaDonkiInstrument> = emptyList(),
    val submissionTime: String? = null,
    val versionId: Int? = null,
    val link: String? = null,
    val linkedEvents: List<NasaDonkiLinkedEvent> = emptyList(),
    val sentNotifications: List<NasaDonkiNotificationReference> = emptyList(),
)

/** High-speed stream event record from `/HSS`. */
@Serializable
data class NasaDonkiHighSpeedStream(
    val hssID: String? = null,
    val eventTime: String? = null,
    val instruments: List<NasaDonkiInstrument> = emptyList(),
    val submissionTime: String? = null,
    val versionId: Int? = null,
    val link: String? = null,
    val linkedEvents: List<NasaDonkiLinkedEvent> = emptyList(),
    val sentNotifications: List<NasaDonkiNotificationReference> = emptyList(),
)

/** Notification payload from `/notifications`. */
@Serializable
data class NasaDonkiNotification(
    val messageType: String? = null,
    val messageID: String? = null,
    val messageURL: String? = null,
    val messageIssueTime: String? = null,
    val messageBody: String? = null,
)

@Serializable
private data class NasaDonkiErrorBody(
    val code: String? = null,
    val message: String? = null,
)

@Serializable
private data class NasaDonkiErrorEnvelope(
    val error: NasaDonkiErrorBody? = null,
)

/**
 * Shared request type for DONKI endpoints that only accept a date range plus optional passthrough
 * parameters.
 */
data class NasaDonkiDateRangeRequest(
    val startDate: String? = null,
    val endDate: String? = null,
    val extraParameters: Map<String, String> = emptyMap(),
) {
    init {
        require(startDate == null || startDate.isNotBlank()) { "startDate must not be blank if provided" }
        require(endDate == null || endDate.isNotBlank()) { "endDate must not be blank if provided" }
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.all { it.isNotBlank() }) { "extra parameter values must not be blank" }
    }
}

/** Shared request type for DONKI endpoints that accept `catalog` and `version` filters. */
data class NasaDonkiCatalogVersionRequest(
    val startDate: String? = null,
    val endDate: String? = null,
    val catalog: String? = null,
    val version: String? = null,
    val extraParameters: Map<String, String> = emptyMap(),
) {
    init {
        require(startDate == null || startDate.isNotBlank()) { "startDate must not be blank if provided" }
        require(endDate == null || endDate.isNotBlank()) { "endDate must not be blank if provided" }
        require(catalog == null || catalog.isNotBlank()) { "catalog must not be blank if provided" }
        require(version == null || version.isNotBlank()) { "version must not be blank if provided" }
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.all { it.isNotBlank() }) { "extra parameter values must not be blank" }
    }
}

/** Request model for the `/IPS` endpoint. */
data class NasaDonkiIpsRequest(
    val startDate: String? = null,
    val endDate: String? = null,
    val location: String? = null,
    val catalog: String? = null,
    val version: String? = null,
    val extraParameters: Map<String, String> = emptyMap(),
) {
    init {
        require(startDate == null || startDate.isNotBlank()) { "startDate must not be blank if provided" }
        require(endDate == null || endDate.isNotBlank()) { "endDate must not be blank if provided" }
        require(location == null || location.isNotBlank()) { "location must not be blank if provided" }
        require(catalog == null || catalog.isNotBlank()) { "catalog must not be blank if provided" }
        require(version == null || version.isNotBlank()) { "version must not be blank if provided" }
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.all { it.isNotBlank() }) { "extra parameter values must not be blank" }
    }
}

/** Request model for the `/FLR` endpoint. */
data class NasaDonkiFlareRequest(
    val startDate: String? = null,
    val endDate: String? = null,
    val catalog: String? = null,
    val classFilters: List<String> = emptyList(),
    val version: String? = null,
    val extraParameters: Map<String, String> = emptyMap(),
) {
    init {
        require(startDate == null || startDate.isNotBlank()) { "startDate must not be blank if provided" }
        require(endDate == null || endDate.isNotBlank()) { "endDate must not be blank if provided" }
        require(catalog == null || catalog.isNotBlank()) { "catalog must not be blank if provided" }
        require(classFilters.all { it.isNotBlank() }) { "classFilters must not contain blanks" }
        require(version == null || version.isNotBlank()) { "version must not be blank if provided" }
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.all { it.isNotBlank() }) { "extra parameter values must not be blank" }
    }
}

/** Request model for the `/CMEAnalysis` endpoint. */
data class NasaDonkiCmeAnalysisRequest(
    val startDate: String? = null,
    val endDate: String? = null,
    val mostAccurateOnly: Boolean? = null,
    val completeEntryOnly: Boolean? = null,
    val speed: Int? = null,
    val halfAngle: Int? = null,
    val catalog: String? = null,
    val keyword: String? = null,
    val feature: String? = null,
    val extraParameters: Map<String, String> = emptyMap(),
) {
    init {
        require(startDate == null || startDate.isNotBlank()) { "startDate must not be blank if provided" }
        require(endDate == null || endDate.isNotBlank()) { "endDate must not be blank if provided" }
        require(speed == null || speed >= 0) { "speed must be non-negative if provided" }
        require(halfAngle == null || halfAngle >= 0) { "halfAngle must be non-negative if provided" }
        require(catalog == null || catalog.isNotBlank()) { "catalog must not be blank if provided" }
        require(keyword == null || keyword.isNotBlank()) { "keyword must not be blank if provided" }
        require(feature == null || feature.isNotBlank()) { "feature must not be blank if provided" }
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.all { it.isNotBlank() }) { "extra parameter values must not be blank" }
    }
}

/** Request model for the `/notifications` endpoint. */
data class NasaDonkiNotificationsRequest(
    val startDate: String? = null,
    val endDate: String? = null,
    val type: String? = null,
    val extraParameters: Map<String, String> = emptyMap(),
) {
    init {
        require(startDate == null || startDate.isNotBlank()) { "startDate must not be blank if provided" }
        require(endDate == null || endDate.isNotBlank()) { "endDate must not be blank if provided" }
        require(type == null || type.isNotBlank()) { "type must not be blank if provided" }
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.all { it.isNotBlank() }) { "extra parameter values must not be blank" }
    }
}

/** Error ADT for NASA DONKI transport, rate-limit, and decoding failures. */
sealed class NasaDonkiApiError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Caller supplied an invalid request or configuration value. */
    class InvalidInput(message: String) : NasaDonkiApiError(message)

    /** Non-rate-limited HTTP failure returned by NASA. */
    class Http(
        val url: String,
        val status: Int,
        val detail: String?,
        val code: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : NasaDonkiApiError("HTTP $status from $url${code.withCodeSuffix()}${detail.withDetailSuffix()}${bodySample.withBodySuffix()}", cause)

    /** Rate-limit failure returned by NASA, including the parsed envelope when available. */
    class RateLimit(
        val url: String,
        val retryAfter: String?,
        val detail: String?,
        val code: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : NasaDonkiApiError("Rate limit exceeded for $url${code.withCodeSuffix()}${detail.withDetailSuffix()}${bodySample.withBodySuffix()}", cause)

    /** Network or client-level failure before a valid HTTP response could be processed. */
    class Network(
        val url: String,
        cause: Throwable,
    ) : NasaDonkiApiError("Network failure talking to $url: ${cause::class.simpleName}: ${cause.message}", cause)

    /** Response body could not be decoded into the expected DONKI schema. */
    class Parse(
        val url: String,
        val bodySample: String,
        cause: Throwable,
    ) : NasaDonkiApiError(
            "Failed to parse NASA DONKI response from $url: ${cause::class.simpleName}: ${cause.message}; body sample: ${bodySample.take(256)}",
            cause,
        )
}

/** Retry policy type used by [NasaDonkiApi.Config]. */
typealias NasaDonkiRetryPolicy = RetryPolicy<NasaDonkiApiError>

/** Default retry policy for transient DONKI failures such as network errors and rate limits. */
fun defaultNasaDonkiRetryPolicy(): NasaDonkiRetryPolicy {
    val schedule =
        Schedule.retries(
            maxRetries = 4,
            baseDelay = 250.milliseconds,
            maxDelay = 5.seconds,
            jitterFactor = 0.2,
        )

    return RetryPolicy(schedule) { error, _ ->
        when (error) {
            is NasaDonkiApiError.Network -> RetryAction.Retry()
            is NasaDonkiApiError.RateLimit -> RetryAction.Retry(parseRetryAfterHeader(error.retryAfter) ?: 2.seconds)
            is NasaDonkiApiError.Http ->
                if (error.status in setOf(500, 502, 503, 504)) RetryAction.Retry() else RetryAction.Stop
            is NasaDonkiApiError.InvalidInput,
            is NasaDonkiApiError.Parse -> RetryAction.Stop
        }
    }
}

/**
 * Typed client for NASA's DONKI space weather event APIs.
 *
 * DONKI is best used as event provenance and historical research data rather than a primary live
 * forecast source. This client exposes the current public endpoint set from NASA's API catalog and
 * keeps transport concerns explicit via [Config].
 */
interface NasaDonkiApi {
    /** Per-request trace callback payload emitted after each HTTP attempt. */
    data class RequestTrace(
        val endpoint: String,
        val url: String,
        val status: Int?,
        val duration: Duration?,
        val responseBody: String?,
        val error: NasaDonkiApiError?,
    )

    /** Runtime configuration for [KtorNasaDonkiApi]. */
    data class Config(
        val baseUrl: String = NASA_DONKI_BASE_URL,
        val apiKey: String = NASA_DONKI_DEMO_API_KEY,
        val etiquette: Etiquette = Etiquette("one.wabbit.web.nasa-donki/0.1"),
        val timeouts: Timeouts = Timeouts(request = 30.seconds, connect = 30.seconds, socket = 30.seconds),
        val retryPolicy: NasaDonkiRetryPolicy? = defaultNasaDonkiRetryPolicy(),
        val onRequestTrace: ((RequestTrace) -> Unit)? = null,
    ) {
        init {
            require(baseUrl.isNotBlank()) { "baseUrl must not be blank" }
            require(apiKey.isNotBlank()) { "apiKey must not be blank" }
        }
    }

    /** Effective client configuration. */
    val config: Config

    /** Returns coronal mass ejection events from `/CME`. */
    suspend fun getCmes(request: NasaDonkiDateRangeRequest = NasaDonkiDateRangeRequest()): List<NasaDonkiCme>

    /** Returns coronal mass ejection analyses from `/CMEAnalysis`. */
    suspend fun getCmeAnalyses(request: NasaDonkiCmeAnalysisRequest = NasaDonkiCmeAnalysisRequest()): List<NasaDonkiCmeAnalysis>

    /** Returns geomagnetic storm events from `/GST`. */
    suspend fun getGeomagneticStorms(request: NasaDonkiCatalogVersionRequest = NasaDonkiCatalogVersionRequest()): List<NasaDonkiGeomagneticStorm>

    /** Returns interplanetary shock events from `/IPS`. */
    suspend fun getInterplanetaryShocks(request: NasaDonkiIpsRequest = NasaDonkiIpsRequest()): List<NasaDonkiInterplanetaryShock>

    /** Returns solar flare events from `/FLR`. */
    suspend fun getSolarFlares(request: NasaDonkiFlareRequest = NasaDonkiFlareRequest()): List<NasaDonkiSolarFlare>

    /** Returns solar energetic particle events from `/SEP`. */
    suspend fun getSolarEnergeticParticles(request: NasaDonkiCatalogVersionRequest = NasaDonkiCatalogVersionRequest()): List<NasaDonkiSolarEnergeticParticle>

    /** Returns magnetopause crossings from `/MPC`. */
    suspend fun getMagnetopauseCrossings(request: NasaDonkiCatalogVersionRequest = NasaDonkiCatalogVersionRequest()): List<NasaDonkiMagnetopauseCrossing>

    /** Returns radiation belt enhancement events from `/RBE`. */
    suspend fun getRadiationBeltEnhancements(request: NasaDonkiCatalogVersionRequest = NasaDonkiCatalogVersionRequest()): List<NasaDonkiRadiationBeltEnhancement>

    /** Returns high-speed stream events from `/HSS`. */
    suspend fun getHighSpeedStreams(request: NasaDonkiCatalogVersionRequest = NasaDonkiCatalogVersionRequest()): List<NasaDonkiHighSpeedStream>

    /** Returns WSA-Enlil simulation runs from `/WSAEnlilSimulations`. */
    suspend fun getWsaEnlilSimulations(request: NasaDonkiDateRangeRequest = NasaDonkiDateRangeRequest()): List<NasaDonkiEnlilSimulation>

    /** Returns DONKI alert and report notifications from `/notifications`. */
    suspend fun getNotifications(request: NasaDonkiNotificationsRequest = NasaDonkiNotificationsRequest()): List<NasaDonkiNotification>
}

/** Ktor-backed [NasaDonkiApi] implementation. */
class KtorNasaDonkiApi(
    private val httpClient: HttpClient,
    override val config: NasaDonkiApi.Config = NasaDonkiApi.Config(),
) : NasaDonkiApi {
    init {
        requireNotNull(httpClient.pluginOrNull(HttpTimeout)) {
            "HttpClient must install HttpTimeout"
        }
    }

    override suspend fun getCmes(request: NasaDonkiDateRangeRequest): List<NasaDonkiCme> =
        fetchJsonList(
            endpoint = "GET /CME",
            path = "/CME",
            parameters = request.asParameters(),
            serializer = NasaDonkiCme.serializer(),
        )

    override suspend fun getCmeAnalyses(request: NasaDonkiCmeAnalysisRequest): List<NasaDonkiCmeAnalysis> =
        fetchJsonList(
            endpoint = "GET /CMEAnalysis",
            path = "/CMEAnalysis",
            parameters = request.asParameters(),
            serializer = NasaDonkiCmeAnalysis.serializer(),
        )

    override suspend fun getGeomagneticStorms(request: NasaDonkiCatalogVersionRequest): List<NasaDonkiGeomagneticStorm> =
        fetchJsonList(
            endpoint = "GET /GST",
            path = "/GST",
            parameters = request.asParameters(),
            serializer = NasaDonkiGeomagneticStorm.serializer(),
        )

    override suspend fun getInterplanetaryShocks(request: NasaDonkiIpsRequest): List<NasaDonkiInterplanetaryShock> =
        fetchJsonList(
            endpoint = "GET /IPS",
            path = "/IPS",
            parameters = request.asParameters(),
            serializer = NasaDonkiInterplanetaryShock.serializer(),
        )

    override suspend fun getSolarFlares(request: NasaDonkiFlareRequest): List<NasaDonkiSolarFlare> =
        fetchJsonList(
            endpoint = "GET /FLR",
            path = "/FLR",
            parameters = request.asParameters(),
            serializer = NasaDonkiSolarFlare.serializer(),
        )

    override suspend fun getSolarEnergeticParticles(request: NasaDonkiCatalogVersionRequest): List<NasaDonkiSolarEnergeticParticle> =
        fetchJsonList(
            endpoint = "GET /SEP",
            path = "/SEP",
            parameters = request.asParameters(),
            serializer = NasaDonkiSolarEnergeticParticle.serializer(),
        )

    override suspend fun getMagnetopauseCrossings(request: NasaDonkiCatalogVersionRequest): List<NasaDonkiMagnetopauseCrossing> =
        fetchJsonList(
            endpoint = "GET /MPC",
            path = "/MPC",
            parameters = request.asParameters(),
            serializer = NasaDonkiMagnetopauseCrossing.serializer(),
        )

    override suspend fun getRadiationBeltEnhancements(request: NasaDonkiCatalogVersionRequest): List<NasaDonkiRadiationBeltEnhancement> =
        fetchJsonList(
            endpoint = "GET /RBE",
            path = "/RBE",
            parameters = request.asParameters(),
            serializer = NasaDonkiRadiationBeltEnhancement.serializer(),
        )

    override suspend fun getHighSpeedStreams(request: NasaDonkiCatalogVersionRequest): List<NasaDonkiHighSpeedStream> =
        fetchJsonList(
            endpoint = "GET /HSS",
            path = "/HSS",
            parameters = request.asParameters(),
            serializer = NasaDonkiHighSpeedStream.serializer(),
        )

    override suspend fun getWsaEnlilSimulations(request: NasaDonkiDateRangeRequest): List<NasaDonkiEnlilSimulation> =
        fetchJsonList(
            endpoint = "GET /WSAEnlilSimulations",
            path = "/WSAEnlilSimulations",
            parameters = request.asParameters(),
            serializer = NasaDonkiEnlilSimulation.serializer(),
        )

    override suspend fun getNotifications(request: NasaDonkiNotificationsRequest): List<NasaDonkiNotification> =
        fetchJsonList(
            endpoint = "GET /notifications",
            path = "/notifications",
            parameters = request.asParameters(),
            serializer = NasaDonkiNotification.serializer(),
        )

    private suspend fun <T> fetchJsonList(
        endpoint: String,
        path: String,
        parameters: Map<String, String>,
        serializer: KSerializer<T>,
    ): List<T> {
        val response = fetchText(endpoint = endpoint, path = path, parameters = parameters)
        return decodeList(response.url, response.body, serializer)
    }

    private suspend fun fetchText(
        endpoint: String,
        path: String,
        parameters: Map<String, String>,
    ): NasaDonkiTextResponse {
        val url = config.baseUrl.removeSuffix("/") + path
        val policy = config.retryPolicy

        val executeRequest: suspend () -> NasaDonkiTextResponse = {
            val start = TimeSource.Monotonic.markNow()
            try {
                val response =
                    httpClient.get(url) {
                        expectSuccess = false
                        accept(ContentType.Application.Json)
                        applyTimeouts(config.timeouts)
                        applyEtiquette(config.etiquette)
                        applyDonkiParameters(
                            buildMap {
                                put("api_key", config.apiKey)
                                putAll(parameters)
                            },
                        )
                    }
                val duration = start.elapsedNow()
                val bodyText = response.bodyAsText()
                val requestUrl = response.call.request.url.toString()

                if (!response.status.isSuccess()) {
                    val detail = parseErrorEnvelope(bodyText)
                    val error =
                        if (response.status.value == 429 || detail.code == "OVER_RATE_LIMIT") {
                            NasaDonkiApiError.RateLimit(
                                url = requestUrl,
                                retryAfter = response.headers[HttpHeaders.RetryAfter],
                                detail = detail.message,
                                code = detail.code,
                                bodySample = bodyText.take(512),
                            )
                        } else {
                            NasaDonkiApiError.Http(
                                url = requestUrl,
                                status = response.status.value,
                                detail = detail.message,
                                code = detail.code,
                                bodySample = bodyText.take(512),
                            )
                        }
                    emitTrace(endpoint, requestUrl, response.status.value, duration, bodyText, error)
                    throw error
                }

                emitTrace(endpoint, requestUrl, response.status.value, duration, bodyText, null)
                NasaDonkiTextResponse(requestUrl, bodyText)
            } catch (error: CancellationException) {
                throw error
            } catch (error: NasaDonkiApiError) {
                throw error
            } catch (error: Exception) {
                val wrapped = NasaDonkiApiError.Network(url, error)
                emitTrace(endpoint, url, null, start.elapsedNow(), null, wrapped)
                throw wrapped
            }
        }

        return if (policy == null) {
            executeRequest()
        } else {
            runWithRetry(policy) { executeRequest() }
        }
    }

    private fun <T> decodeList(
        url: String,
        body: String,
        serializer: KSerializer<T>,
    ): List<T> =
        try {
            NasaDonkiJson.decodeFromString(ListSerializer(serializer), body)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw NasaDonkiApiError.Parse(url, body.take(512), error)
        }

    private fun emitTrace(
        endpoint: String,
        url: String,
        status: Int?,
        duration: Duration?,
        responseBody: String?,
        error: NasaDonkiApiError?,
    ) {
        config.onRequestTrace?.invoke(
            NasaDonkiApi.RequestTrace(
                endpoint = endpoint,
                url = url,
                status = status,
                duration = duration,
                responseBody = responseBody?.take(4096),
                error = error,
            ),
        )
    }
}

private data class NasaDonkiTextResponse(
    val url: String,
    val body: String,
)

private data class ParsedDonkiError(
    val code: String?,
    val message: String?,
)

private fun HttpRequestBuilder.applyDonkiParameters(parameters: Map<String, String>) {
    parameter("api_key", parameters["api_key"] ?: error("api_key is required"))
    parameters.forEach { (name, value) ->
        if (name != "api_key") parameter(name, value)
    }
}

private fun NasaDonkiDateRangeRequest.asParameters(): Map<String, String> =
    buildMap {
        startDate?.let { put("startDate", it) }
        endDate?.let { put("endDate", it) }
        putAll(extraParameters)
    }

private fun NasaDonkiCatalogVersionRequest.asParameters(): Map<String, String> =
    buildMap {
        startDate?.let { put("startDate", it) }
        endDate?.let { put("endDate", it) }
        catalog?.let { put("catalog", it) }
        version?.let { put("version", it) }
        putAll(extraParameters)
    }

private fun NasaDonkiIpsRequest.asParameters(): Map<String, String> =
    buildMap {
        startDate?.let { put("startDate", it) }
        endDate?.let { put("endDate", it) }
        location?.let { put("location", it) }
        catalog?.let { put("catalog", it) }
        version?.let { put("version", it) }
        putAll(extraParameters)
    }

private fun NasaDonkiFlareRequest.asParameters(): Map<String, String> =
    buildMap {
        startDate?.let { put("startDate", it) }
        endDate?.let { put("endDate", it) }
        catalog?.let { put("catalog", it) }
        if (classFilters.isNotEmpty()) put("class", classFilters.joinToString(","))
        version?.let { put("version", it) }
        putAll(extraParameters)
    }

private fun NasaDonkiCmeAnalysisRequest.asParameters(): Map<String, String> =
    buildMap {
        startDate?.let { put("startDate", it) }
        endDate?.let { put("endDate", it) }
        mostAccurateOnly?.let { put("mostAccurateOnly", it.toString()) }
        completeEntryOnly?.let { put("completeEntryOnly", it.toString()) }
        speed?.let { put("speed", it.toString()) }
        halfAngle?.let { put("halfAngle", it.toString()) }
        catalog?.let { put("catalog", it) }
        keyword?.let { put("keyword", it) }
        feature?.let { put("feature", it) }
        putAll(extraParameters)
    }

private fun NasaDonkiNotificationsRequest.asParameters(): Map<String, String> =
    buildMap {
        startDate?.let { put("startDate", it) }
        endDate?.let { put("endDate", it) }
        type?.let { put("type", it) }
        putAll(extraParameters)
    }

private fun parseErrorEnvelope(body: String): ParsedDonkiError =
    try {
        val parsed = NasaDonkiJson.decodeFromString<NasaDonkiErrorEnvelope>(body)
        ParsedDonkiError(code = parsed.error?.code, message = parsed.error?.message)
    } catch (_: Exception) {
        ParsedDonkiError(code = null, message = null)
    }

private fun String?.withDetailSuffix(): String = this?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""

private fun String?.withCodeSuffix(): String = this?.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""

private fun String?.withBodySuffix(): String = this?.takeIf { it.isNotBlank() }?.let { "; body sample: ${it.take(256)}" } ?: ""
