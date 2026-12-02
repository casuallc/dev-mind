package com.devmind.knowledge.index;

import com.devmind.knowledge.chunk.TextChunker;
import com.devmind.knowledge.model.KnowledgeChunkEntity;
import com.devmind.knowledge.model.KnowledgeEntryEntity;
import com.devmind.knowledge.repo.KnowledgeChunkRepository;
import com.devmind.knowledge.repo.KnowledgeEntryRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * CAP-84 索引落库（短事务）：把结构化分块写进 knowledge_chunks 并维护 knowledge_entries
 * 的索引状态。CAP-116 起去向量化：不再写索引血缘（indexed_endpoint_id/indexed_model/
 * indexed_dimensions 停写保留），状态收敛 pending/ready/failed 三态。
 *
 * <p>事务边界收在这里，方法内只有纯写；分块/Lucene 写等重活在事务外。</p>
 */
@Component
public class KnowledgeIndexWriter {

    private final KnowledgeEntryRepository entryRepo;
    private final KnowledgeChunkRepository chunkRepo;

    public KnowledgeIndexWriter(KnowledgeEntryRepository entryRepo, KnowledgeChunkRepository chunkRepo) {
        this.entryRepo = entryRepo;
        this.chunkRepo = chunkRepo;
    }

    /**
     * 重写分块并把条目标为 ready（空正文条目同样 ready——没有可索引内容不是故障）。
     * 返回落库后的分块（含 id，供 Lucene chunkId 对齐）。
     */
    @Transactional
    public List<KnowledgeChunkEntity> writeChunks(long entryId, List<TextChunker.Chunk> pieces) {
        KnowledgeEntryEntity entry = entryRepo.findById(entryId).orElse(null);
        if (entry == null) {
            return List.of();
        }
        chunkRepo.deleteByEntryId(entryId);
        List<KnowledgeChunkEntity> chunks = new ArrayList<>(pieces.size());
        for (int i = 0; i < pieces.size(); i++) {
            TextChunker.Chunk piece = pieces.get(i);
            KnowledgeChunkEntity c = new KnowledgeChunkEntity();
            c.setKbId(entry.getKbId());
            c.setEntryId(entryId);
            c.setChunkIndex(i);
            c.setContent(piece.text());
            c.setTokenCount(piece.text().length());
            c.setHeadingPath(truncate(piece.headingPath(), 512));
            c.setStartOffset(piece.startOffset());
            c.setEndOffset(piece.endOffset());
            c.setChunkHash(sha256(piece.text()));
            chunks.add(c);
        }
        if (!chunks.isEmpty()) {
            chunkRepo.saveAll(chunks);
        }
        entry.setUpdatedAt(Instant.now());
        entry.setIndexStatus(KnowledgeEntryEntity.INDEX_READY);
        entry.setIndexError(null);
        entryRepo.save(entry);
        return chunks;
    }

    @Transactional
    public void markFailed(long entryId, String message) {
        entryRepo.findById(entryId).ifPresent(entry -> {
            entry.setIndexStatus(KnowledgeEntryEntity.INDEX_FAILED);
            entry.setIndexError(message == null ? null : truncate(message, 1000));
            entry.setUpdatedAt(Instant.now());
            entryRepo.save(entry);
        });
    }

    @Transactional
    public void markPending(long entryId) {
        entryRepo.findById(entryId).ifPresent(entry -> {
            entry.setIndexStatus(KnowledgeEntryEntity.INDEX_PENDING);
            entry.setIndexError(null);
            entry.setUpdatedAt(Instant.now());
            entryRepo.save(entry);
        });
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static String sha256(String content) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
