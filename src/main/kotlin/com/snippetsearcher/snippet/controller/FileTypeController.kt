package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.filetype.FileTypeResponse
import com.snippetsearcher.snippet.repository.LanguageRepository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Supported languages and their file extension, used by the UI to create and upload snippets. */
@RestController
@RequestMapping("/file-types")
class FileTypeController(
    private val languageRepository: LanguageRepository,
) {

    @GetMapping
    fun getFileTypes(): List<FileTypeResponse> =
        languageRepository.findAll()
            .sortedBy { it.name }
            .map { FileTypeResponse(language = it.name, extension = extensionOf(it.name)) }

    // The language table has no extension column yet (see models/Language.kt)
    private fun extensionOf(language: String): String =
        when (language.lowercase()) {
            "printscript" -> "ps"
            else -> language.lowercase()
        }
}
