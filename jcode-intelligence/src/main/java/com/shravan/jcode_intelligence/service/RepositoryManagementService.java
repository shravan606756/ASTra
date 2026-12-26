package com.shravan.jcode_intelligence.service;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Manages indexed repositories inside the vector store.
 */
public interface RepositoryManagementService {

    /**
     * Lists all distinct repository IDs currently indexed.
     */
    List<String> listRepositories();

    /**
     * Removes all vectors associated with a specific repository ID.
     * @return true if vectors were removed, false if none existed.
     */
    boolean removeRepository(String repositoryId);

    /**
     * Saves statistics for a repository after indexing completes.
     */
    void saveRepositoryStats(String repositoryId, com.shravan.jcode_intelligence.model.IndexingStatistics stats);

    /**
     * Returns statistics about the indexed chunks for a repository.
     */
    com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO getRepositoryStats(String repositoryId);

    /**
     * Returns whether the specified repository currently has a usable, consistent index
     * (either populated vectors in {@code vector_store} or a ready sparse generation, and
     * not marked {@code INCONSISTENT} in {@code repository_statistics}).
     */
    default boolean hasUsableIndex(String repositoryId) {
        return false;
    }

    /**
     * Marks a repository as inconsistent in repository_statistics when stores diverge or indexing fails.
     */
    default void markRepositoryInconsistent(String repositoryId, String reason) {
        // Default no-op for backward compatibility with existing test implementations
    }

    /**
     * Deletes existing vector store records for the specified repository ID.
     * @return count of deleted vector rows
     */
    default int deleteRepositoryVectors(String repositoryId) {
        return 0;
    }

    /**
     * Deletes specific vector store records by their IDs.
     * @param vectorIds collection of vector record UUIDs to delete
     * @return count of deleted vector rows
     */
    default int deleteVectorsByIds(Collection<String> vectorIds) {
        return 0;
    }

    /**
     * Retrieves all existing vector record IDs currently associated with the specified repository.
     *
     * @param repositoryId repository identifier
     * @return set of vector record ID strings (empty set if none found)
     */
    default Set<String> getRepositoryVectorIds(String repositoryId) {
        return Collections.emptySet();
    }

    /**
     * Retags the generation ID in vector store metadata for specific vector IDs back to an active generation.
     * Used on streaming job failure to restore overwritten pre-existing rows.
     *
     * @param vectorIds    collection of vector record UUIDs to retag
     * @param generationId generation ID to restore (or null to remove generationId)
     * @return count of updated vector rows
     */
    default int retagVectorGeneration(Collection<String> vectorIds, String generationId) {
        return 0;
    }

    /**
     * Indicates whether this implementation supports staging new dense rows under temporary generation keys
     * and atomically promoting them after sparse publication commits.
     */
    default boolean supportsStagedVectorPromotion() {
        return false;
    }

    /**
     * Records durable pending promotion after dense persistence and before sparse publication.
     * This also covers generations whose new dense document set is empty.
     */
    default void markStagedVectorPromotionPending(String repositoryId, String stagedGenerationId) {
    }

    /**
     * Returns distinct repository IDs that currently have uncommitted staged dense vector rows
     * or durable pending-promotion markers awaiting startup recovery.
     */
    default Set<String> findRepositoriesWithPendingDensePromotions() {
        return Collections.emptySet();
    }

    /**
     * Discovers repositories awaiting pending dense-vector promotion, returning {@link Optional#empty()}
     * when discovery failed so callers fall back to a per-repository startup scan instead of
     * treating failed lookups as an empty set.
     */
    default Optional<Set<String>> findRepositoriesWithPendingDensePromotionsIfComplete() {
        return Optional.ofNullable(findRepositoriesWithPendingDensePromotions());
    }

    /**
     * Promotes staged dense vector rows for {@code (repositoryId, stagedGenerationId)} into their target
     * deterministic IDs after sparse publication succeeds.
     */
    default int promoteStagedVectors(String repositoryId, String stagedGenerationId) {
        return 0;
    }

    /**
     * Discards uncommitted staged dense vector rows for {@code (repositoryId, stagedGenerationId)}
     * without disturbing live rows of previous generations.
     */
    default int discardStagedVectors(String repositoryId, String stagedGenerationId) {
        return 0;
    }
}
