package devPilot.backend.services.indexing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.stereotype.Service;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;

import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.Repository;
import devPilot.backend.exceptions.BadRequestException;
import devPilot.backend.exceptions.NotFoundException;
import devPilot.backend.repository.RepositoryRepository;
import devPilot.backend.services.UserService;
import devPilot.backend.services.ai.RagSettings;
import devPilot.backend.services.github.GitHubRateLimiter;
import devPilot.backend.services.github.GithubApiClient;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class IndexingService {
    private static final int MAX_GEMINI_BATCH_SIZE = 100;
    private static final int PROGRESS_EVERY_N_FILES = 5;
    private static final int MAX_EMBEDDING_RETRIES = 4;
    private static final long INITIAL_RATE_LIMIT_BACKOFF_MS = 15_000L;
    private static final long CANCEL_POLL_INTERVAL_MS = 500L;

    private final RepositoryRepository repositoryRepository;
    private final UserService userService;
    private final GithubApiClient gitHubApiClient;
    private final CodeFileFilter fileFilter;
    private final CodeChunker codeChunker;
    private final GitHubRateLimiter rateLimiter;
    private final VectorStore vectorStore;

    @Value("${app.indexing.max-file-bytes:102400}")
    private long maxFileBytes;

    @Value("${app.indexing.embedding-batch-size:50}")
    private int embeddingBatchSize;

    @Value("${app.indexing.embedding-delay-ms:2000}")
    private long embeddingDelayMs;

    private final ConcurrentHashMap<UUID, AtomicBoolean> cancellationTokens = new ConcurrentHashMap<>();

    public Repository startIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        if (repo.getIndexStatus() == IndexStatus.INDEXING) {
            throw new BadRequestException("Repository is already being indexed");
        }

        cancellationTokens.put(repoId, new AtomicBoolean(false));

        repo.setIndexStatus(IndexStatus.INDEXING);
        repo.setFilesProcessed(0);
        repo.setFilesTotal(0);
        repo.setChunkCount(0);
        repo.setErrorMessage(null);
        repo.setUpdatedAt(Instant.now());
        return repositoryRepository.save(repo);
    }

    public Repository cancelIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        if (repo.getIndexStatus() != IndexStatus.INDEXING) {
            throw new BadRequestException("Repository is not currently indexing");
        }

        AtomicBoolean token = cancellationTokens.get(repoId);
        if (token != null) {
            token.set(true);
        } else {
            // No active in-memory worker (e.g. leftover INDEXING state after restart): clean up vectors now.
            deleteExistingVectors(repoId.toString());
        }

        repo.setIndexStatus(IndexStatus.PENDING);
        repo.setFilesTotal(0);
        repo.setFilesProcessed(0);
        repo.setChunkCount(0);
        repo.setIndexedAt(null);
        repo.setErrorMessage(null);
        repo.setUpdatedAt(Instant.now());
        log.info("Cancelled indexing for repo {}", repo.getFullName());
        return repositoryRepository.save(repo);
    }

    @Async("indexingExecutor")
    public void indexAsync(UUID repoId, UUID userId) {
        AtomicBoolean cancelToken = cancellationTokens.computeIfAbsent(repoId, id -> new AtomicBoolean(false));
        try {
            doIndex(repoId, userId, cancelToken);
        } catch (Exception ex) {
            if (cancelToken.get() || isSuperseded(repoId, cancelToken)) {
                cleanupCancelled(repoId, cancelToken);
                return;
            }
            log.error("Indexing failed for repo {}", repoId, ex);
            markFailed(repoId, ex.getMessage(), cancelToken);
        } finally {
            cancellationTokens.remove(repoId, cancelToken);
        }
    }

    private void doIndex(UUID repoId, UUID userId, AtomicBoolean cancelToken) {
        if (isCancelledOrSuperseded(repoId, cancelToken)) {
            cleanupCancelled(repoId, cancelToken);
            return;
        }

        Repository repo = repositoryRepository.findById(repoId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));
        String token = userService.decryptAccessToken(userService.requiredById(userId));

        deleteExistingVectors(repoId.toString());

        if (isCancelledOrSuperseded(repoId, cancelToken)) {
            cleanupCancelled(repoId, cancelToken);
            return;
        }

        Map<String, Object> tree = gitHubApiClient.getRepoTree(
                token, repo.getOwner(), repo.getName(), repo.getDefaultBranch());
        if (isCancelledOrSuperseded(repoId, cancelToken)) {
            cleanupCancelled(repoId, cancelToken);
            return;
        }

        List<String> filePaths = listIndexableFiles(tree);
        updateProgress(repoId, filePaths.size(), 0, 0, IndexStatus.INDEXING, null, cancelToken);

        List<Document> batch = new ArrayList<>();
        int processed = 0;
        int totalChunks = 0;
        boolean hasSentEmbeddingBatch = false;

        for (String path : filePaths) {
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                cleanupCancelled(repoId, cancelToken);
                return;
            }

            try {
                String content = gitHubApiClient.getFileContent(
                        token, repo.getOwner(), repo.getName(), path);
                if (isCancelledOrSuperseded(repoId, cancelToken)) {
                    cleanupCancelled(repoId, cancelToken);
                    return;
                }
                List<Document> chunks = codeChunker.chunkFile(repoId.toString(), path, content);
                batch.addAll(chunks);
                totalChunks += chunks.size();
            } catch (Exception ex) {
                log.warn("Skipping file {} in {}: {}", path, repo.getFullName(), ex.getMessage());
            }

            hasSentEmbeddingBatch = flushBatch(batch, false, hasSentEmbeddingBatch, repoId, cancelToken);
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                cleanupCancelled(repoId, cancelToken);
                return;
            }

            processed++;
            if (processed % PROGRESS_EVERY_N_FILES == 0 || processed == filePaths.size()) {
                updateProgress(repoId, filePaths.size(), processed, totalChunks, IndexStatus.INDEXING, null, cancelToken);
            }
            rateLimiter.pause();
        }

        if (isCancelledOrSuperseded(repoId, cancelToken)) {
            cleanupCancelled(repoId, cancelToken);
            return;
        }

        flushBatch(batch, true, hasSentEmbeddingBatch, repoId, cancelToken);

        if (isCancelledOrSuperseded(repoId, cancelToken)) {
            cleanupCancelled(repoId, cancelToken);
            return;
        }

        markReady(repoId, filePaths.size(), processed, totalChunks, repo.getFullName(), cancelToken);
    }

    private boolean flushBatch(
            List<Document> batch,
            boolean flushAll,
            boolean hasSentBefore,
            UUID repoId,
            AtomicBoolean cancelToken) {
        int maxBatch = Math.max(1, Math.min(MAX_GEMINI_BATCH_SIZE, embeddingBatchSize));
        boolean sentAny = hasSentBefore;

        while ((!flushAll && batch.size() >= maxBatch) || (flushAll && !batch.isEmpty())) {
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                return sentAny;
            }
            if (sentAny && embeddingDelayMs > 0) {
                if (!sleepWhileCheckingCancel(embeddingDelayMs, repoId, cancelToken)) {
                    return sentAny;
                }
            }

            int count = Math.min(maxBatch, batch.size());
            List<Document> slice = new ArrayList<>(batch.subList(0, count));
            addWithRateLimitRetry(slice, repoId, cancelToken);
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                return sentAny;
            }

            batch.subList(0, count).clear();
            sentAny = true;
        }

        return sentAny;
    }

    private void addWithRateLimitRetry(List<Document> batch, UUID repoId, AtomicBoolean cancelToken) {
        long backoffMs = INITIAL_RATE_LIMIT_BACKOFF_MS;
        for (int attempt = 0; attempt <= MAX_EMBEDDING_RETRIES; attempt++) {
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                return;
            }
            try {
                vectorStore.add(batch);
                return;
            } catch (RuntimeException ex) {
                if (!isRateLimitException(ex) || attempt == MAX_EMBEDDING_RETRIES) {
                    throw ex;
                }
                log.warn("Embedding rate limit hit for repo {} (batch size {}), retrying in {} ms (attempt {}/{})",
                        repoId, batch.size(), backoffMs, attempt + 1, MAX_EMBEDDING_RETRIES);
                if (!sleepWhileCheckingCancel(backoffMs, repoId, cancelToken)) {
                    return;
                }
                backoffMs *= 2;
            }
        }
    }

    private boolean sleepWhileCheckingCancel(long totalMs, UUID repoId, AtomicBoolean cancelToken) {
        long remaining = totalMs;
        while (remaining > 0) {
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                return false;
            }
            long step = Math.min(CANCEL_POLL_INTERVAL_MS, remaining);
            try {
                Thread.sleep(step);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for embedding rate limit", e);
            }
            remaining -= step;
        }
        return !isCancelledOrSuperseded(repoId, cancelToken);
    }

    private static boolean isRateLimitException(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("429")
                        || lower.contains("resource_exhausted")
                        || lower.contains("too many requests")
                        || lower.contains("rate limit")
                        || lower.contains("quota")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isSuperseded(UUID repoId, AtomicBoolean cancelToken) {
        return cancellationTokens.get(repoId) != cancelToken;
    }

    private boolean isCancelledOrSuperseded(UUID repoId, AtomicBoolean cancelToken) {
        return cancelToken.get() || isSuperseded(repoId, cancelToken);
    }

    private void cleanupCancelled(UUID repoId, AtomicBoolean cancelToken) {
        if (isSuperseded(repoId, cancelToken)) {
            return;
        }
        deleteExistingVectors(repoId.toString());
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            if (repo.getIndexStatus() == IndexStatus.INDEXING) {
                repo.setIndexStatus(IndexStatus.PENDING);
                repo.setFilesTotal(0);
                repo.setFilesProcessed(0);
                repo.setChunkCount(0);
                repo.setIndexedAt(null);
                repo.setErrorMessage(null);
                repo.setUpdatedAt(Instant.now());
                repositoryRepository.save(repo);
            }
        });
    }


       @SuppressWarnings("unchecked")
    private List<String> listIndexableFiles(Map<String, Object> tree) {
        if (tree == null || tree.get("tree") == null) {
            return List.of();
        }

        List<Map<String, Object>> entries = (List<Map<String, Object>>) tree.get("tree");
        return entries.stream()
                .filter(entry -> "blob".equals(String.valueOf(entry.get("type"))))
                .filter(entry -> {
                    String path = String.valueOf(entry.get("path"));
                    long size = entry.get("size") instanceof Number n ? n.longValue() : 0L;
                    return fileFilter.isEligible(path, size, maxFileBytes);
                })
                .map(entry -> String.valueOf(entry.get("path")))
                .toList();
    }

     private void deleteExistingVectors(String repoId) {
        try {
            var filter = new FilterExpressionBuilder().eq(RagSettings.METADATA_REPO_ID, repoId).build();
            vectorStore.delete(filter);
        } catch (Exception ex) {
            log.warn("Could not delete existing vectors for repo {}: {}", repoId, ex.getMessage());
        }
    };

      @Transactional
    protected void updateProgress(
            UUID repoId,
            int total,
            int processed,
            int chunks,
            IndexStatus status,
            String error,
            AtomicBoolean cancelToken) {
        if (isCancelledOrSuperseded(repoId, cancelToken)) {
            return;
        }
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                return;
            }
            repo.setFilesTotal(total);
            repo.setFilesProcessed(processed);
            repo.setChunkCount(chunks);
            repo.setIndexStatus(status);
            repo.setErrorMessage(error);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

      @Transactional
    protected void markReady(UUID repoId, int totalFiles, int processedFiles, int totalChunks, String fullName, AtomicBoolean cancelToken) {
        if (isCancelledOrSuperseded(repoId, cancelToken)) {
            return;
        }
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                return;
            }
            repo.setIndexStatus(IndexStatus.READY);
            repo.setFilesTotal(totalFiles);
            repo.setFilesProcessed(processedFiles);
            repo.setChunkCount(totalChunks);
            repo.setIndexedAt(Instant.now());
            repo.setErrorMessage(null);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
        log.info("Indexed {} files ({} chunks) for {}", processedFiles, totalChunks, fullName);
    }

     @Transactional
    protected void markFailed(UUID repoId, String message, AtomicBoolean cancelToken) {
        if (isCancelledOrSuperseded(repoId, cancelToken)) {
            return;
        }
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            if (isCancelledOrSuperseded(repoId, cancelToken)) {
                return;
            }
            repo.setIndexStatus(IndexStatus.FAILED);
            repo.setErrorMessage(message != null && message.length() > 2000
                    ? message.substring(0, 2000)
                    : message);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

}
