package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnippetMetadataUpdateTest {

    private fun assertBadRequest(request: SnippetUIUpdateRequest) {
        val error = assertFailsWith<ResponseStatusException> { SnippetMetadataUpdate.from(request) }
        assertEquals(HttpStatus.BAD_REQUEST, error.statusCode)
    }

    @Test
    fun `a request without fields is rejected`() = assertBadRequest(SnippetUIUpdateRequest())

    @Test
    fun `blank name or content is rejected`() {
        assertBadRequest(SnippetUIUpdateRequest(name = "   "))
        assertBadRequest(SnippetUIUpdateRequest(content = " \n "))
    }

    @Test
    fun `content only does not touch the metadata`() {
        val update = SnippetMetadataUpdate.from(SnippetUIUpdateRequest(content = "println(1);"))
        assertTrue(update.isEmpty)
    }

    @Test
    fun `name is trimmed and description is kept when not sent`() {
        val update = SnippetMetadataUpdate.from(SnippetUIUpdateRequest(name = "  Hello  "))
        assertEquals("Hello", update.name)
        assertFalse(update.descriptionChanged)
    }

    @Test
    fun `an empty description clears it`() {
        val update = SnippetMetadataUpdate.from(SnippetUIUpdateRequest(description = "  "))
        assertNull(update.name)
        assertTrue(update.descriptionChanged)
        assertNull(update.description)
        assertFalse(update.isEmpty)
    }

    @Test
    fun `language and version are normalized without display changes`() {
        val update = SnippetMetadataUpdate.from(SnippetUIUpdateRequest(languageName = " PrintScript ", version = " 1.1 "))
        assertEquals("PrintScript", update.languageName)
        assertEquals("1.1", update.version)
        assertFalse(update.isEmpty)
        assertFalse(update.hasDisplayChanges)
    }

    @Test
    fun `blank language and unsupported version are rejected`() {
        assertBadRequest(SnippetUIUpdateRequest(languageName = "  "))
        assertBadRequest(SnippetUIUpdateRequest(version = "  "))
        assertBadRequest(SnippetUIUpdateRequest(version = "2.0"))
        assertBadRequest(SnippetUIUpdateRequest(name = "x".repeat(256)))
        assertBadRequest(SnippetUIUpdateRequest(content = "x".repeat(100001)))
    }
}
