package com.chamika.dashtune

import com.chamika.dashtune.data.MediaRepository
import com.chamika.dashtune.media.JellyfinMediaTree
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.RawResponse
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.DeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PatienceAwareApiClientTest {

    private val standard = mockk<ApiClient>(relaxed = true)
    private val patient = mockk<ApiClient>(relaxed = true)
    private val api = PatienceAwareApiClient(standard, patient)

    @Before
    fun setUp() {
        val response = RawResponse(ByteArray(0), 200, emptyMap())
        coEvery { standard.request(any(), any(), any(), any(), any()) } returns response
        coEvery { patient.request(any(), any(), any(), any(), any()) } returns response
    }

    @Test
    fun `an ordinary request keeps the short timeouts`() = runTest {
        api.request(pathTemplate = "/Items")

        coVerify(exactly = 1) { standard.request(any(), "/Items", any(), any(), any()) }
        coVerify(exactly = 0) { patient.request(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a patient request stays patient across a dispatcher switch`() = runTest {
        withContext(PatientRequests) {
            withContext(Dispatchers.IO) { api.request(pathTemplate = "/Items") }
        }

        coVerify(exactly = 1) { patient.request(any(), "/Items", any(), any(), any()) }
        coVerify(exactly = 0) { standard.request(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a new sign-in reaches both clients`() {
        val client = ClientInfo("DashTuneTest", "0.0")
        val device = DeviceInfo("test-device", "test")

        api.update("https://server", "token", client, device)

        verify { standard.update("https://server", "token", client, device) }
        verify { patient.update("https://server", "token", client, device) }
    }

    @Test
    fun `sync fetches patiently and a browse does not`() = runTest {
        val seen = mutableListOf<Boolean>()
        val tree = mockk<JellyfinMediaTree>(relaxed = true)
        every { tree.getActiveCategoryIds() } returns listOf("SECTION")
        coEvery { tree.getChildren(any()) } coAnswers {
            seen += requestsArePatient()
            emptyList()
        }
        val repository = MediaRepository(mockk(relaxed = true), tree, mockk(relaxed = true))

        repository.sync()
        assertEquals(listOf(true), seen)

        seen.clear()
        repository.getChildren("SECTION")
        assertFalse(seen.any { it })
        assertEquals(1, seen.size)
    }
}
