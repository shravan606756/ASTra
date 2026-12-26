package com.shravan.astra.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import com.shravan.astra.dto.request.IndexRequest;
import com.shravan.astra.dto.response.IndexResponse;
import com.shravan.astra.service.IndexingService;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * REST controller exposing endpoints for indexing Java codebases from local filesystem paths
 * or remote Git repositories.
 */
@Tag(name = "Indexing", description = "Build searchable code indexes.")
@RestController
@RequestMapping("/api/v1/index")
public class IndexController {

    private final IndexingService indexingService;

    public IndexController(IndexingService indexingService) {
        this.indexingService = indexingService;
    }

    /**
     * Indexes a project from a local filesystem path.
     *
     * @param request the request containing {@code projectPath} and optional {@code repositoryId}
     * @return response indicating success or bad request
     * @throws IOException if reading local files fails
     */
    @Operation(summary = "Index local sources", description = "Read projectPath on the server.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Missing source or invalid repository identifier",
                    content = @Content(schema = @Schema(anyOf = {IndexResponse.class, java.util.Map.class}))),
            @ApiResponse(responseCode = "409", description = "Conflicting repository state",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @PostMapping("/local")
    public ResponseEntity<IndexResponse> indexLocal(@RequestBody IndexRequest request) throws IOException {
        if (request.getProjectPath() == null || request.getProjectPath().isBlank()) {
            return ResponseEntity.badRequest().body(new IndexResponse(
                    "ERROR",
                    "projectPath must be provided for local indexing",
                    0,
                    null
            ));
        }

        if (request.getRepositoryId() != null && !request.getRepositoryId().isBlank()) {
            LuceneGenerationStore.validateRepositoryId(request.getRepositoryId());
        }

        if (request.isIncludeGraph()) {
            IndexingService.IndexExecutionResult res = indexingService.indexProject(
                    request.getProjectPath(), request.getRepositoryId(), true);
            return ResponseEntity.ok(new IndexResponse(
                    "SUCCESS",
                    "Successfully indexed local project.",
                    res.indexedChunksCount(),
                    request.getRepositoryId(),
                    res.enrichmentStatus(),
                    res.enrichmentMessage()
            ));
        }
        int count = indexingService.indexProject(request.getProjectPath(), request.getRepositoryId());
        return ResponseEntity.ok(new IndexResponse(
                "SUCCESS",
                "Successfully indexed local project.",
                count,
                request.getRepositoryId()
        ));
    }

    /**
     * Acquires a remote Git repository via shallow clone and indexes its source files.
     * Supports targeting a specific branch via {@link IndexRequest#getBranch()}.
     *
     * @param request the request containing {@code gitUrl}, optional {@code branch}, and optional {@code repositoryId}
     * @return response indicating success or bad request
     * @throws IOException if repository cloning or file processing fails
     */
    @Operation(summary = "Index a Git repository", description = "Clone gitUrl and index the requested branch.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Missing source or invalid repository identifier",
                    content = @Content(schema = @Schema(anyOf = {IndexResponse.class, java.util.Map.class}))),
            @ApiResponse(responseCode = "409", description = "Conflicting repository state",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @PostMapping("/git")
    public ResponseEntity<IndexResponse> indexGit(@RequestBody IndexRequest request) throws IOException {
        if (request.getGitUrl() == null || request.getGitUrl().isBlank()) {
            return ResponseEntity.badRequest().body(new IndexResponse(
                    "ERROR",
                    "gitUrl must be provided for git indexing",
                    0,
                    null
            ));
        }

        if (request.getRepositoryId() != null && !request.getRepositoryId().isBlank()) {
            LuceneGenerationStore.validateRepositoryId(request.getRepositoryId());
        }

        if (request.isIncludeGraph()) {
            IndexingService.IndexExecutionResult res = indexingService.indexGitRepository(
                    request.getGitUrl(), request.getRepositoryId(), request.getBranch(), true);
            return ResponseEntity.ok(new IndexResponse(
                    "SUCCESS",
                    "Successfully indexed Git repository.",
                    res.indexedChunksCount(),
                    request.getRepositoryId(),
                    res.enrichmentStatus(),
                    res.enrichmentMessage()
            ));
        }
        int count = indexingService.indexGitRepository(request.getGitUrl(), request.getRepositoryId(), request.getBranch());
        return ResponseEntity.ok(new IndexResponse(
                "SUCCESS",
                "Successfully indexed Git repository.",
                count,
                request.getRepositoryId()
        ));
    }

    /**
     * Unified indexing endpoint that routes automatically to local or Git indexing based on
     * the presence of {@code gitUrl} or {@code projectPath}.
     *
     * @param request the indexing request
     * @return response indicating success or bad request
     * @throws IOException if indexing operations fail
     */
    @Operation(summary = "Index a codebase", description = "Use gitUrl when supplied, otherwise use projectPath.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Missing source or invalid repository identifier",
                    content = @Content(schema = @Schema(anyOf = {IndexResponse.class, java.util.Map.class}))),
            @ApiResponse(responseCode = "409", description = "Conflicting repository state",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @PostMapping
    public ResponseEntity<IndexResponse> indexUnified(@RequestBody IndexRequest request) throws IOException {
        if (request.getGitUrl() != null && !request.getGitUrl().isBlank()) {
            return indexGit(request);
        } else if (request.getProjectPath() != null && !request.getProjectPath().isBlank()) {
            return indexLocal(request);
        }
        return ResponseEntity.badRequest().body(new IndexResponse(
                "ERROR",
                "Either projectPath or gitUrl must be provided",
                0,
                null
        ));
    }
}

