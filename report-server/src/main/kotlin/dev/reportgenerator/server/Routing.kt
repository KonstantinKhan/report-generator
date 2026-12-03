package dev.reportgenerator.server

import dev.reportgenerator.domain.PdmNodeId
import dev.reportgenerator.domain.PdmNodeStructureClient
import dev.reportgenerator.layout.DefaultFontRegistry
import dev.reportgenerator.layout.PdfBoxTextMeasurer
import dev.reportgenerator.layout.layOut
import dev.reportgenerator.layout.layOutStandaloneTemplate
import dev.reportgenerator.loodsman.MetadataCache
import dev.reportgenerator.loodsman.RefreshResult
import io.github.konstantinkhan.loodsman.LoodsmanApiException
import dev.reportgenerator.renderpdf.renderToPdf
import dev.reportgenerator.rendersvg.render as renderToSvg
import dev.reportgenerator.reports.specification.specification
import dev.reportgenerator.reports.specification.SpecificationDataException
import dev.reportgenerator.reports.specification.groupSpecification
import dev.reportgenerator.reports.specification.loadSpecificationListStructure
import dev.reportgenerator.reports.specification.loadSpecificationStructure
import dev.reportgenerator.reports.specification.specificationList
import dev.reportgenerator.reports.specification.toGroupSpecificationData
import dev.reportgenerator.reports.specification.toSpecificationData
import dev.reportgenerator.reports.specification.toSpecificationListData
import dev.reportgenerator.reports.purchaseditems.PurchasedItemsDataException
import dev.reportgenerator.reports.purchaseditems.loadPurchasedItemsStructure
import dev.reportgenerator.reports.purchaseditems.purchasedItemsReport
import dev.reportgenerator.reports.purchaseditems.toPurchasedItemsData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentDisposition
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.util.UUID

@Serializable
data class SpecificationResponse(val id: String, val path: String)

@Serializable
data class PurchasedItemsResponse(
    val id: String,
    /** Backward-compatible primary output: PDF, or the first SVG when format=svg. */
    val path: String,
    val format: String,
    val pdfPath: String? = null,
    val svgPaths: List<String> = emptyList(),
)

internal enum class ReportOutputFormat { PDF, SVG, BOTH }

internal fun reportOutputFormat(value: String?): ReportOutputFormat? = when (value?.lowercase() ?: "pdf") {
    "pdf" -> ReportOutputFormat.PDF
    "svg" -> ReportOutputFormat.SVG
    "both" -> ReportOutputFormat.BOTH
    else -> null
}

@Serializable
data class ErrorResponse(val error: String)

@Serializable
data class MetadataRefreshResponse(val status: String, val version: Long)

/** Обновление метаданных не удалось; старый снимок сохранён. Маппится в 502 через StatusPages. */
class MetadataRefreshException(cause: Throwable) :
    RuntimeException(cause.message ?: "metadata refresh failed", cause)

fun Application.reportServerModule(
    structureClient: PdmNodeStructureClient,
    outputDir: File,
    fonts: DefaultFontRegistry,
    metadata: MetadataCache,
) {
    install(ContentNegotiation) {
        json()
    }

    install(StatusPages) {
        // report-loodsman throws LoodsmanApiException for upstream Loodsman failures (document
        // not found, upstream unavailable, etc). Map it to 502 Bad Gateway.
        exception<LoodsmanApiException> { call, cause ->
            call.application.log.error("Upstream Loodsman error", cause)
            call.respond(HttpStatusCode.BadGateway, ErrorResponse(cause.message ?: "upstream error"))
        }
        // Product data that cannot be turned into a specification (missing quantity, missing designation, ...)
        // is an upstream data problem, not a server bug: 502 as before the migration.
        exception<SpecificationDataException> { call, cause ->
            call.application.log.warn("Invalid product data for specification: ${cause.message}")
            call.respond(HttpStatusCode.BadGateway, ErrorResponse(cause.message ?: "invalid product data"))
        }
        exception<PurchasedItemsDataException> { call, cause ->
            call.application.log.warn("Invalid product data for purchased-items report: ${cause.message}")
            call.respond(HttpStatusCode.BadGateway, ErrorResponse(cause.message ?: "invalid product data"))
        }
        exception<MetadataRefreshException> { call, cause ->
            call.respond(HttpStatusCode.BadGateway, ErrorResponse(cause.message ?: "metadata refresh failed"))
        }
        // Fallback for network-level failures not wrapped in LoodsmanApiException.
        exception<IOException> { call, cause ->
            call.application.log.error("Upstream I/O error", cause)
            call.respond(HttpStatusCode.BadGateway, ErrorResponse(cause.message ?: "upstream error"))
        }
        exception<Throwable> { call, cause ->
            call.application.log.error("Unhandled error while processing request", cause)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse("internal error"))
        }
    }

    val textMeasurer = PdfBoxTextMeasurer(fonts.registry, fonts::resolve)

    routing {
        get("/health") {
            call.respondText("OK")
        }

        // Plugin downloads the generated PDF here and saves it itself under the user's own
        // Loodsman session, so the server never writes to Loodsman on the user's behalf.
        get("/reports/{id}") {
            val id = call.parameters["id"]
            // Only canonical UUIDs are accepted: the id becomes a file name, so anything else
            // (e.g. "../x") must never reach the filesystem.
            val uuid = id?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (uuid == null || uuid.toString() != id.lowercase()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("report id must be a UUID"))
                return@get
            }

            val file = File(outputDir, "$uuid.pdf")
            if (!file.isFile) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("report not found: $uuid"))
                return@get
            }

            val bytes = withContext(Dispatchers.IO) { file.readBytes() }
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "$uuid.pdf").toString(),
            )
            call.respondBytes(bytes, ContentType.Application.Pdf)
        }

        get("/reports/{id}/pages/{page}.svg") {
            val id = call.parameters["id"]
            val uuid = id?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val page = call.parameters["page"]?.toIntOrNull()
            if (uuid == null || uuid.toString() != id.lowercase() || page == null || page <= 0) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("report id must be a UUID and page must be positive"))
                return@get
            }
            val file = File(outputDir, "$uuid-page-$page.svg")
            if (!file.isFile) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("SVG page not found: $uuid/$page"))
                return@get
            }
            val bytes = withContext(Dispatchers.IO) { file.readBytes() }
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, file.name).toString(),
            )
            call.respondBytes(bytes, ContentType.parse("image/svg+xml"))
        }

        post("/specifications/{versionId}") {
            val versionId = call.parameters["versionId"]?.toIntOrNull()
            if (versionId == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("versionId must be an integer"))
                return@post
            }

            val customerRepresentative = call.request.queryParameters["customerRepresentative"]
                ?.toBooleanStrictOrNull() ?: true

            val id = UUID.randomUUID().toString()
            val structure = structureClient.loadSpecificationStructure(PdmNodeId(versionId))
            val file = withContext(Dispatchers.IO) {
                val data = structure.toSpecificationData()

                val document = specification(data, customerRepresentative = customerRepresentative)
                val laidOut = layOut(document, textMeasurer, fonts::resolve)
                val pdfBytes = renderToPdf(laidOut, fonts.registry)

                outputDir.mkdirs()
                File(outputDir, "$id.pdf").apply { writeBytes(pdfBytes) }
            }

            call.respond(HttpStatusCode.OK, SpecificationResponse(id = id, path = file.absolutePath))
        }

        // Групповая спецификация: the same data source as the specification, the executions as columns (landscape sheet).
        post("/group-specifications/{versionId}") {
            val versionId = call.parameters["versionId"]?.toIntOrNull()
            if (versionId == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("versionId must be an integer"))
                return@post
            }

            val customerRepresentative = call.request.queryParameters["customerRepresentative"]
                ?.toBooleanStrictOrNull() ?: true

            val id = UUID.randomUUID().toString()
            val structure = structureClient.loadSpecificationStructure(PdmNodeId(versionId))
            val file = withContext(Dispatchers.IO) {
                val data = structure.toGroupSpecificationData()

                val document = groupSpecification(data, customerRepresentative = customerRepresentative)
                val laidOut = layOut(document, textMeasurer, fonts::resolve)
                val pdfBytes = renderToPdf(laidOut, fonts.registry)

                outputDir.mkdirs()
                File(outputDir, "$id.pdf").apply { writeBytes(pdfBytes) }
            }

            call.respond(HttpStatusCode.OK, SpecificationResponse(id = id, path = file.absolutePath))
        }

        // Ведомость спецификаций: the whole product structure at any depth, one row per object, the parents in "Куда входит"
        // (A3 landscape sheet). The structure is loaded with its own query (the documents of every object).
        post("/specification-lists/{versionId}") {
            val versionId = call.parameters["versionId"]?.toIntOrNull()
            if (versionId == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("versionId must be an integer"))
                return@post
            }

            val customerRepresentative = call.request.queryParameters["customerRepresentative"]
                ?.toBooleanStrictOrNull() ?: true

            val id = UUID.randomUUID().toString()
            val structure = structureClient.loadSpecificationListStructure(PdmNodeId(versionId))
            val file = withContext(Dispatchers.IO) {
                val data = structure.toSpecificationListData()

                val document = specificationList(data, customerRepresentative = customerRepresentative)
                val laidOut = layOut(document, textMeasurer, fonts::resolve)
                val pdfBytes = renderToPdf(laidOut, fonts.registry)

                outputDir.mkdirs()
                File(outputDir, "$id.pdf").apply { writeBytes(pdfBytes) }
            }

            call.respond(HttpStatusCode.OK, SpecificationResponse(id = id, path = file.absolutePath))
        }

        post("/purchased-items/{versionId}") {
            val versionId = call.parameters["versionId"]?.toIntOrNull()
            if (versionId == null || versionId <= 0) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("versionId must be a positive integer"))
                return@post
            }

            val outputFormat = reportOutputFormat(call.request.queryParameters["format"])
            if (outputFormat == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("format must be pdf, svg or both"))
                return@post
            }
            val customerRepresentative = call.request.queryParameters["customerRepresentative"]
                ?.toBooleanStrictOrNull() ?: false
            val id = UUID.randomUUID().toString()
            val structure = structureClient.loadPurchasedItemsStructure(PdmNodeId(versionId))
            val files = withContext(Dispatchers.IO) {
                val document = purchasedItemsReport(
                    structure.toPurchasedItemsData(), customerRepresentative = customerRepresentative,
                )
                val laidOut = layOutStandaloneTemplate(document, textMeasurer, fonts::resolve)
                outputDir.mkdirs()
                val pdf = if (outputFormat != ReportOutputFormat.SVG) {
                    File(outputDir, "$id.pdf").apply { writeBytes(renderToPdf(laidOut, fonts.registry)) }
                } else null
                val svg = if (outputFormat != ReportOutputFormat.PDF) {
                    renderToSvg(laidOut, fonts.registry).mapIndexed { index, page ->
                        File(outputDir, "$id-page-${index + 1}.svg").apply { writeText(page, Charsets.UTF_8) }
                    }
                } else emptyList()
                pdf to svg
            }
            val (pdf, svg) = files
            call.respond(HttpStatusCode.OK, PurchasedItemsResponse(
                id = id,
                path = pdf?.absolutePath ?: svg.first().absolutePath,
                format = outputFormat.name.lowercase(),
                pdfPath = pdf?.absolutePath,
                svgPaths = svg.map { it.absolutePath },
            ))
        }

        // Admin endpoint without authentication by decision of the user. Returns 502 with the reason on failure;
        // the previous metadata snapshot stays in place.
        post("/admin/metadata/refresh") {
            val force = call.parameters["force"]?.toBooleanStrictOrNull() ?: false
            when (val result = metadata.refresh(force = force)) {
                is RefreshResult.Updated -> {
                    call.application.log.info("Metadata refresh force=$force: updated ${result.oldVersion} -> ${result.newVersion}")
                    call.respond(HttpStatusCode.OK, MetadataRefreshResponse(status = "updated", version = result.newVersion))
                }
                is RefreshResult.Unchanged -> {
                    call.application.log.info("Metadata refresh force=$force: unchanged, version ${result.version}")
                    call.respond(HttpStatusCode.OK, MetadataRefreshResponse(status = "unchanged", version = result.version))
                }
                is RefreshResult.Failed -> {
                    call.application.log.info("Metadata refresh force=$force: failed: ${result.cause.message}")
                    throw MetadataRefreshException(result.cause)
                }
            }
        }
    }
}
