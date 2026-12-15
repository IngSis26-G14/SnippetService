package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import org.springframework.web.server.ResponseStatusException

class EngineVersionClientTests {
    private val builder = RestClient.builder()
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val client = PrintScriptServiceClient(builder, "http://engine")

    @Test
    fun `discovers engine release`() {
        server.expect(requestTo("http://engine/api/printscript/version"))
            .andExpect(method(HttpMethod.GET))
            .andRespond(withSuccess("""{"engineVersion":"1.1.5"}""", MediaType.APPLICATION_JSON))
        assertEquals("1.1.5", client.engineVersion())
        server.verify()
    }

    @Test
    fun `rejects mismatched validation engine`() {
        server.expect(requestTo("http://engine/api/printscript/validate"))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withSuccess("""{"valid":true,"errors":[]}""", MediaType.APPLICATION_JSON)
                .header("X-PrintScript-Engine-Version", "1.1.6"))
        val failure = assertThrows(ResponseStatusException::class.java) {
            client.validateForEngine("println(1);", "1.1", "1.1.5")
        }
        assertEquals(503, failure.statusCode.value())
        server.verify()
    }

    @Test
    fun `rejects missing validation engine header`() {
        server.expect(requestTo("http://engine/api/printscript/validate"))
            .andRespond(withSuccess("""{"valid":true,"errors":[]}""", MediaType.APPLICATION_JSON))
        assertThrows(ResponseStatusException::class.java) {
            client.validateForEngine("println(1);", "1.1", "1.1.5")
        }
        server.verify()
    }

    @Test
    fun `accepts invalid source as a validation result`() {
        server.expect(requestTo("http://engine/api/printscript/validate"))
            .andRespond(withSuccess("""{"valid":false,"errors":[{"message":"Invalid","rule":"syntax","line":1,"column":1}]}""", MediaType.APPLICATION_JSON)
                .header("X-PrintScript-Engine-Version", "1.1.5"))
        assertFalse(client.validateForEngine("invalid", "1.1", "1.1.5").valid)
        server.verify()
    }
}
