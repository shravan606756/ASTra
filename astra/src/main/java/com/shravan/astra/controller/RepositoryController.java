package com.shravan.astra.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import com.shravan.astra.service.RepositoryManagementService;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * REST endpoints for managing indexed repositories.
 */
@Tag(name = "Repositories", description = "Manage repository indexes.")
@RestController
@RequestMapping("/api/v1/repositories")
public class RepositoryController {

    private final RepositoryManagementService repositoryManagementService;

    public RepositoryController(RepositoryManagementService repositoryManagementService) {
        this.repositoryManagementService = repositoryManagementService;
    }

    @Operation(summary = "List repositories", description = "Return indexed repository identifiers.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Invalid input",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @GetMapping
    public ResponseEntity<List<String>> listRepositories() {
        return ResponseEntity.ok(repositoryManagementService.listRepositories());
    }

    @Operation(summary = "Remove a repository", description = "Delete the repository index.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Index removed",
                    content = @Content),
            @ApiResponse(responseCode = "400", description = "Invalid input",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "404", description = "Repository not found",
                    content = @Content),
            @ApiResponse(responseCode = "409", description = "Repository deletion conflicts with indexing",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> removeRepository(@PathVariable("id") String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank for repository deletion");
        }
        boolean removed = repositoryManagementService.removeRepository(repositoryId.trim());
        if (removed) {
            return ResponseEntity.noContent().build();
        } else {
            return ResponseEntity.notFound().build();
        }
    }

    @Operation(summary = "Get repository statistics", description = "Return index statistics for the repository.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Invalid input",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @GetMapping("/{id}/stats")
    public ResponseEntity<com.shravan.astra.dto.response.RepositoryStatsDTO> getRepositoryStats(@PathVariable("id") String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank");
        }
        return ResponseEntity.ok(repositoryManagementService.getRepositoryStats(repositoryId.trim()));
    }

    @Operation(summary = "Check index usability", description = "Report whether the repository has a usable index.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK", useReturnTypeSchema = true),
            @ApiResponse(responseCode = "400", description = "Invalid input",
                    content = @Content(schema = @Schema(type = "object"))),
            @ApiResponse(responseCode = "500", description = "Internal server error",
                    content = @Content(schema = @Schema(type = "object")))
    })
    @GetMapping("/{id}/usable")
    public ResponseEntity<Boolean> isRepositoryUsable(@PathVariable("id") String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank");
        }
        return ResponseEntity.ok(repositoryManagementService.hasUsableIndex(repositoryId.trim()));
    }
}
