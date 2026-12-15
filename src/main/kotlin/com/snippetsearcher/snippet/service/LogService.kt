package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.log.LintStatus
import com.snippetsearcher.snippet.dto.log.LogDto
import com.snippetsearcher.snippet.dto.log.TestExecutionResult
import com.snippetsearcher.snippet.dto.validation.ValidationError
import com.snippetsearcher.snippet.models.Data
import com.snippetsearcher.snippet.models.Log
import com.snippetsearcher.snippet.models.Snippet
import com.snippetsearcher.snippet.models.Test
import com.snippetsearcher.snippet.repository.DataRepository
import com.snippetsearcher.snippet.repository.LogRepository
import com.snippetsearcher.snippet.repository.TagRepository
import org.springframework.stereotype.Service
import java.time.LocalDateTime
import java.util.UUID
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
class LogService(
    private val logRepository: LogRepository,
    private val tagRepository: TagRepository,
    private val dataRepository: DataRepository,
) {
    // Resultado de la validación de un snippet
    fun logValidation(
        snippet: Snippet,
        errors: List<ValidationError>,
    ): Log {
        val tag =
            tagRepository.findByName("validation")
                ?: throw IllegalStateException("Tag 'validation' not found. Please seed the database.")

        val log =
            Log(
                id = UUID.randomUUID(),
                tag = tag,
                snippet = snippet,
                test = null,
                date = LocalDateTime.now(),
            )

        val savedLog = logRepository.save(log)

        val status = if (errors.isEmpty()) "valid" else "invalid"
        saveData(savedLog, "status", status)

        errors.forEachIndexed { index, error ->
            saveData(savedLog, "error_${index}_message", error.message)
            saveData(savedLog, "error_${index}_rule", error.rule)
            error.line?.let { saveData(savedLog, "error_${index}_line", it.toString()) }
            error.column?.let { saveData(savedLog, "error_${index}_column", it.toString()) }
        }

        return savedLog
    }

    @Transactional
    fun logEngineValidation(
        snippet: Snippet,
        errors: List<ValidationError>,
        engineVersion: String,
    ): Log {
        val tag =
            tagRepository.findByName("validation")
                ?: throw IllegalStateException("Tag 'validation' not found. Please seed the database.")

        val log =
            Log(
                id = UUID.randomUUID(),
                tag = tag,
                snippet = snippet,
                test = null,
                date = LocalDateTime.now(),
                sourceRevision = snippet.sourceRevision,
            )

        val savedLog = logRepository.saveAndFlush(log)

        val status = if (errors.isEmpty()) "valid" else "invalid"
        saveData(savedLog, "status", status)
        saveData(savedLog, "engine_version", engineVersion)

        errors.forEachIndexed { index, error ->
            saveData(savedLog, "error_${index}_message", error.message)
            saveData(savedLog, "error_${index}_rule", error.rule)
            error.line?.let { saveData(savedLog, "error_${index}_line", it.toString()) }
            error.column?.let { saveData(savedLog, "error_${index}_column", it.toString()) }
        }

        return savedLog
    }

    // Resultado del formateo de un snippet
    @Transactional
    fun logFormatting(
        snippet: Snippet,
        formattedCode: String,
        rulesApplied: String,
        configSnapshot: AnalysisConfigSnapshot,
    ): Log {

        val tag =
            tagRepository.findByName("format")
                ?: throw IllegalStateException(
                    "Tag 'format' not found. Please seed the database."
                )

        val log = Log(
            id = UUID.randomUUID(),
            tag = tag,
            snippet = snippet,
            test = null,
            date = LocalDateTime.now(),
            sourceRevision = snippet.sourceRevision,
            configRevision = configSnapshot.revision,
            configOwnerId = configSnapshot.ownerId,
        )

        val savedLog = logRepository.save(log)

        saveData(savedLog, "formatted_code", formattedCode)
        saveData(savedLog, "rules_applied", rulesApplied)
        saveData(savedLog, "status", "success")

        return savedLog
    }

    // Resultado de la ejecución de un test
    @Transactional
    fun logTestExecution(
        test: Test,
        actualOutput: String,
        expectedOutput: String,
        passed: Boolean,
        durationMs: Long? = null,
    ): Log {
        val tag =
            tagRepository.findByName("test_execution")
                ?: throw IllegalStateException("Tag 'test_execution' not found. Please seed the database.")

        val log =
            Log(
                id = UUID.randomUUID(),
                tag = tag,
                snippet = test.snippet,
                test = test,
                date = LocalDateTime.now(),
            )

        val savedLog = logRepository.save(log)

        saveData(savedLog, "status", if (passed) "passed" else "failed")
        saveData(savedLog, "actual_output", actualOutput)
        saveData(savedLog, "expected_output", expectedOutput)
        durationMs?.let { saveData(savedLog, "duration_ms", it.toString()) }

        return savedLog
    }

    // Resultado de la ejecución interactiva de un snippet
    fun logSnippetExecution(
        snippet: Snippet,
        output: String,
        inputs: String,
        status: String,
    ): Log {
        val tag =
            tagRepository.findByName("snippet_execution")
                ?: throw IllegalStateException("Tag 'snippet_execution' not found. Please seed the database.")

        val log =
            Log(
                id = UUID.randomUUID(),
                tag = tag,
                snippet = snippet,
                test = null,
                date = LocalDateTime.now(),
            )

        val savedLog = logRepository.save(log)

        saveData(savedLog, "output", output)
        saveData(savedLog, "inputs", inputs)
        saveData(savedLog, "status", status)

        return savedLog
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getLatestLintStatus(
        snippetId: UUID,
        ownerId: String,
        sourceRevision: UUID? = null,
    ): LintStatus {

        val latestLog = logRepository.findCurrentLintLog(
            snippetId,
            ownerId,
            sourceRevision,
        )

        if (latestLog == null) {

            return LintStatus(
                snippetId = snippetId,
                status = "pending",
                lastLintDate = null,
                errors = emptyList(),
            )
        }

        val dataEntries =
            dataRepository.findByLogId(latestLog.id)

        val dataMap =
            dataEntries.associate { it.name to it.data }

        val status = dataMap["status"] ?: "pending"

        val errors = parseErrorsFromData(dataMap)

        return LintStatus(
            snippetId = snippetId,
            status = status,
            lastLintDate = latestLog.date,
            errors = errors,
        )
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getFormattedVersion(
        snippetId: UUID,
        ownerId: String,
        sourceRevision: UUID? = null,
    ): String? {

        val latestLog = logRepository.findCurrentFormatLog(
            snippetId,
            ownerId,
            sourceRevision,
        ) ?: return null

        val dataEntries =
            dataRepository.findByLogId(latestLog.id)

        return dataEntries
            .find { it.name == "formatted_code" }
            ?.data
    }

    // Traer el historial de ejecuciones de tests para un test específico
    fun getTestExecutionHistory(testId: UUID): List<TestExecutionResult> {
        val logs = logRepository.findByTestId(testId)

        return logs.map { log ->
            val dataEntries = dataRepository.findByLogId(log.id)
            val dataMap = dataEntries.associate { it.name to it.data }

            TestExecutionResult(
                logId = log.id,
                testId = testId,
                status = dataMap["status"] ?: "unknown",
                actualOutput = dataMap["actual_output"] ?: "",
                expectedOutput = dataMap["expected_output"] ?: "",
                durationMs = dataMap["duration_ms"]?.toLongOrNull(),
                executedAt = log.date,
            )
        }
    }

    // Traer todos los logs de un snippet, opcionalmente filtrados por tag
    fun getSnippetLogs(
        snippetId: UUID,
        tagName: String? = null,
    ): List<LogDto> {
        val logs =
            if (tagName != null) {
                logRepository.findBySnippetIdAndTagName(snippetId, tagName)
            } else {
                logRepository.findBySnippetIdOrderByDateDesc(snippetId)
            }

        return logs.map { log ->
            val dataEntries = dataRepository.findByLogId(log.id)
            val dataMap = dataEntries.associate { it.name to it.data }

            LogDto(
                id = log.id,
                tagName = log.tag.name,
                snippetId = log.snippet?.id,
                testId = log.test?.id,
                date = log.date,
                data = dataMap,
            )
        }
    }

    // Genera un entry de Data
    private fun saveData(
        log: Log,
        name: String,
        value: String,
    ) {
        val data =
            Data(
                id = UUID.randomUUID(),
                log = log,
                name = name,
                data = value,
            )
        dataRepository.save(data)
    }

    // Valida y parsea los errores desde el mapa de datos
    private fun parseErrorsFromData(dataMap: Map<String, String>): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()
        var index = 0

        while (dataMap.containsKey("error_${index}_message")) {
            val error =
                ValidationError(
                    message = dataMap["error_${index}_message"] ?: "",
                    rule = dataMap["error_${index}_rule"] ?: "unknown",
                    line = dataMap["error_${index}_line"]?.toIntOrNull(),
                    column = dataMap["error_${index}_column"]?.toIntOrNull(),
                )
            errors.add(error)
            index++
        }

        return errors
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun getSnippetIdsByCompliance(
        ownersBySnippetId: Map<UUID, String>,
        compliance: String,
    ): List<UUID> {

        if (compliance == "all") {

            return ownersBySnippetId.keys.toList()
        }

        return ownersBySnippetId.entries
            .filter { (snippetId, ownerId) ->

                val lintStatus = getLatestLintStatus(
                    snippetId,
                    ownerId,
                )

                lintStatus.status == compliance
            }
            .map { it.key }
    }

    @Transactional
    fun logLinting(
        snippet: Snippet,
        violations: List<ValidationError>,
        configSnapshot: AnalysisConfigSnapshot,
    ): Log {

        val tag =
            tagRepository.findByName("lint")
                ?: throw IllegalStateException(
                    "Tag 'lint' not found"
                )

        val log = Log(
            id = UUID.randomUUID(),
            tag = tag,
            snippet = snippet,
            test = null,
            date = LocalDateTime.now(),
            sourceRevision = snippet.sourceRevision,
            configRevision = configSnapshot.revision,
            configOwnerId = configSnapshot.ownerId,
        )

        val savedLog = logRepository.save(log)

        val status = if (violations.isEmpty()) {
            "valid"
        } else {
            "invalid"
        }

        saveData(savedLog, "status", status)

        violations.forEachIndexed { index, error ->

            saveData(
                savedLog,
                "error_${index}_message",
                error.message,
            )

            saveData(
                savedLog,
                "error_${index}_rule",
                error.rule,
            )

            error.line?.let {
                saveData(
                    savedLog,
                    "error_${index}_line",
                    it.toString(),
                )
            }

            error.column?.let {
                saveData(
                    savedLog,
                    "error_${index}_column",
                    it.toString(),
                )
            }
        }

        return savedLog
    }
}
