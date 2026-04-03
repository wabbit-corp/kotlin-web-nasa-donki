package one.wabbit.web.nasadonki

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class NasaDonkiApiSpec {
    @Test
    fun `cme feed decodes nested analyses and enlil links`() = runTest {
        lateinit var seenRequest: HttpRequestData
        val client =
            testClient { request ->
                seenRequest = request
                respondJson(
                    """
                    [
                      {
                        "activityID": "2026-03-01T02:48:00-CME-001",
                        "catalog": "M2M_CATALOG",
                        "startTime": "2026-03-01T02:48Z",
                        "instruments": [{"displayName": "SOHO: LASCO/C2"}],
                        "sourceLocation": "N10E80",
                        "note": "Test CME",
                        "submissionTime": "2026-03-01T15:29Z",
                        "versionId": 1,
                        "link": "https://example.test/cme",
                        "cmeAnalyses": [
                          {
                            "isMostAccurate": true,
                            "time21_5": "2026-03-01T14:42Z",
                            "latitude": 0.0,
                            "longitude": -80.0,
                            "halfAngle": 25.0,
                            "speed": 296.0,
                            "type": "S",
                            "featureCode": "LE",
                            "measurementTechnique": "SWPC_CAT",
                            "enlilList": [
                              {
                                "modelCompletionTime": "2026-03-01T16:37Z",
                                "au": 2.0,
                                "kp_18": 3.5,
                                "isEarthGB": false,
                                "cmeIDs": ["2026-03-01T02:48:00-CME-001"]
                              }
                            ]
                          }
                        ],
                        "linkedEvents": [{"activityID": "2026-03-01T06:07:00-FLR-001"}]
                      }
                    ]
                    """.trimIndent(),
                )
            }

        val api =
            KtorNasaDonkiApi(
                client,
                config = NasaDonkiApi.Config(apiKey = "test-key", retryPolicy = null),
            )
        val response = api.getCmes(NasaDonkiDateRangeRequest(startDate = "2026-03-01", endDate = "2026-03-16"))
        val cme = response.single()

        assertEquals("/DONKI/CME", seenRequest.url.encodedPath)
        assertEquals("test-key", seenRequest.url.parameters["api_key"])
        assertEquals("2026-03-01", seenRequest.url.parameters["startDate"])
        assertEquals("2026-03-16", seenRequest.url.parameters["endDate"])
        assertEquals("2026-03-01T02:48:00-CME-001", cme.activityID)
        assertEquals("SOHO: LASCO/C2", cme.instruments.single().displayName)
        assertEquals(25.0, cme.cmeAnalyses.single().halfAngle)
        assertEquals(3.5, cme.cmeAnalyses.single().enlilList.single().kp18)
        assertEquals("2026-03-01T06:07:00-FLR-001", cme.linkedEvents.single().activityID)
    }

    @Test
    fun `cme analysis request encodes documented filters`() = runTest {
        lateinit var seenRequest: HttpRequestData
        val client =
            testClient { request ->
                seenRequest = request
                respondJson(
                    """
                    [
                      {
                        "associatedCMEID": "2026-03-01T02:48:00-CME-001",
                        "time21_5": "2026-03-01T14:42Z",
                        "latitude": 0.0,
                        "longitude": -80.0,
                        "halfAngle": 30.0,
                        "speed": 500.0,
                        "catalog": "ALL",
                        "keyword": "swpc_annex"
                      }
                    ]
                    """.trimIndent(),
                )
            }

        val api =
            KtorNasaDonkiApi(
                client,
                config = NasaDonkiApi.Config(apiKey = "test-key", retryPolicy = null),
            )

        val response =
            api.getCmeAnalyses(
                NasaDonkiCmeAnalysisRequest(
                    startDate = "2026-03-01",
                    endDate = "2026-03-16",
                    mostAccurateOnly = true,
                    completeEntryOnly = true,
                    speed = 500,
                    halfAngle = 30,
                    catalog = "ALL",
                    keyword = "swpc_annex",
                ),
            )

        assertEquals("/DONKI/CMEAnalysis", seenRequest.url.encodedPath)
        assertEquals("true", seenRequest.url.parameters["mostAccurateOnly"])
        assertEquals("true", seenRequest.url.parameters["completeEntryOnly"])
        assertEquals("500", seenRequest.url.parameters["speed"])
        assertEquals("30", seenRequest.url.parameters["halfAngle"])
        assertEquals("ALL", seenRequest.url.parameters["catalog"])
        assertEquals("swpc_annex", seenRequest.url.parameters["keyword"])
        assertEquals("2026-03-01T02:48:00-CME-001", response.single().associatedCmeId)
    }

    @Test
    fun `event feeds decode variant payloads and request parameters`() = runTest {
        val seenPaths = mutableListOf<String>()
        val client =
            testClient { request ->
                seenPaths += request.url.toString()
                when (request.url.encodedPath) {
                    "/DONKI/GST" ->
                        respondJson(
                            """
                            [
                              {
                                "gstID": "2026-03-13T21:00:00-GST-001",
                                "startTime": "2026-03-13T21:00Z",
                                "allKpIndex": [{"observedTime": "2026-03-14T00:00Z", "kpIndex": 5.67, "source": "NOAA"}],
                                "linkedEvents": [{"activityID": "2026-03-13T07:06:00-IPS-001"}]
                              }
                            ]
                            """.trimIndent(),
                        )
                    "/DONKI/IPS" ->
                        respondJson(
                            """
                            [
                              {
                                "catalog": "SWRC_CATALOG",
                                "activityID": "2026-03-13T07:06:00-IPS-001",
                                "location": "Earth",
                                "eventTime": "2026-03-13T07:06Z",
                                "instruments": [{"displayName": "DSCOVR: Plasma"}]
                              }
                            ]
                            """.trimIndent(),
                        )
                    "/DONKI/notifications" ->
                        respondJson(
                            """
                            [
                              {
                                "messageType": "GST",
                                "messageID": "20260314-AL-001",
                                "messageURL": "https://example.test/alert",
                                "messageIssueTime": "2026-03-14T00:03Z",
                                "messageBody": "Geomagnetic storm underway."
                              }
                            ]
                            """.trimIndent(),
                        )
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorNasaDonkiApi(
                client,
                config = NasaDonkiApi.Config(apiKey = "test-key", retryPolicy = null),
            )

        val storms =
            api.getGeomagneticStorms(
                NasaDonkiCatalogVersionRequest(
                    startDate = "2026-03-01",
                    endDate = "2026-03-16",
                    catalog = "ALL",
                    version = "1",
                ),
            )
        val shocks =
            api.getInterplanetaryShocks(
                NasaDonkiIpsRequest(
                    startDate = "2026-03-01",
                    endDate = "2026-03-16",
                    location = "Earth",
                    catalog = "SWRC_CATALOG",
                    version = "1",
                ),
            )
        val notifications =
            api.getNotifications(
                NasaDonkiNotificationsRequest(
                    startDate = "2026-03-01",
                    endDate = "2026-03-16",
                    type = "GST",
                ),
            )

        assertContains(seenPaths[0], "catalog=ALL")
        assertContains(seenPaths[0], "version=1")
        assertContains(seenPaths[1], "location=Earth")
        assertContains(seenPaths[1], "catalog=SWRC_CATALOG")
        assertContains(seenPaths[2], "type=GST")
        assertEquals(5.67, storms.single().allKpIndex.single().kpIndex)
        assertEquals("Earth", shocks.single().location)
        assertEquals("Geomagnetic storm underway.", notifications.single().messageBody)
    }

    @Test
    fun `wsa enlil simulation handles legacy halfAngel typo and ips list`() = runTest {
        val client =
            testClient {
                respondJson(
                    """
                    [
                      {
                        "simulationID": "2026-03-01T16:37:00-ENLIL-001",
                        "modelCompletionTime": "2026-03-01T16:37Z",
                        "au": 2.0,
                        "cmeInputs": [
                          {
                            "cmeStartTime": "2026-03-01T02:48Z",
                            "latitude": 0.0,
                            "longitude": -80.0,
                            "speed": 296.0,
                            "halfAngel": 25.0,
                            "time21_5": "2026-03-01T14:42Z",
                            "cmeid": "2026-03-01T02:48:00-CME-001"
                          }
                        ],
                        "ipsList": [
                          {
                            "activityID": "2026-03-13T07:06:00-IPS-001",
                            "location": "Earth",
                            "eventTime": "2026-03-13T07:06Z"
                          }
                        ],
                        "impactList": [
                          {
                            "isGlancingBlow": false,
                            "location": "Earth",
                            "arrivalTime": "2026-03-13T21:00Z"
                          }
                        ]
                      }
                    ]
                    """.trimIndent(),
                )
            }

        val api = KtorNasaDonkiApi(client, config = NasaDonkiApi.Config(retryPolicy = null))
        val simulation = api.getWsaEnlilSimulations().single()
        val input = simulation.cmeInputs.single()

        assertEquals(25.0, input.normalizedHalfAngle)
        assertEquals("2026-03-01T02:48:00-CME-001", input.normalizedCmeId)
        assertEquals("Earth", simulation.ipsList.single().location)
        assertEquals("2026-03-13T21:00Z", simulation.impactList.single().arrivalTime)
    }

    @Test
    fun `http error extracts nasa error envelope and emits trace`() = runTest {
        val traces = mutableListOf<NasaDonkiApi.RequestTrace>()
        val client =
            testClient {
                respondJson(
                    """{"error":{"code":"OVER_RATE_LIMIT","message":"Try again later"}}""",
                    status = HttpStatusCode.TooManyRequests,
                )
            }

        val api =
            KtorNasaDonkiApi(
                client,
                config =
                    NasaDonkiApi.Config(
                        retryPolicy = null,
                        onRequestTrace = traces::add,
                    ),
            )

        val error =
            assertFailsWith<NasaDonkiApiError.RateLimit> {
                api.getSolarFlares()
            }

        assertEquals("OVER_RATE_LIMIT", error.code)
        assertContains(error.message.orEmpty(), "Try again later")
        assertEquals(1, traces.size)
        assertEquals(429, traces.single().status)
        assertNotNull(traces.single().error)
    }

    @Test
    fun `network parse errors preserve body sample`() = runTest {
        val client =
            testClient {
                respondJson("""{"this":"is not a list"}""")
            }

        val api = KtorNasaDonkiApi(client, config = NasaDonkiApi.Config(retryPolicy = null))
        val error =
            assertFailsWith<NasaDonkiApiError.Parse> {
                api.getNotifications()
            }

        assertContains(error.bodySample, "\"this\":\"is not a list\"")
    }

    private fun testClient(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClient =
        HttpClient(MockEngine(handler)) {
            install(HttpTimeout)
        }

    private fun MockRequestHandleScope.respondJson(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpResponseData =
        respond(
            content = body,
            status = status,
            headers =
                headersOf(
                    HttpHeaders.ContentType,
                    ContentType.Application.Json.toString(),
                ),
        )
}
