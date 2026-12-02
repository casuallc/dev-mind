package com.devmind.knowledge.index;

import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.model.KnowledgeChunkEntity;
import com.devmind.knowledge.model.KnowledgeEntryEntity;
import com.devmind.knowledge.repo.KnowledgeChunkRepository;
import com.devmind.knowledge.repo.KnowledgeEntryRepository;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CAP-84 摄入管线：结构化分块落 DB、Lucene upsert 始终发生。CAP-116 起去向量化——
 * 无任何 embedding 端点参与（索引不依赖外部模型），分块/写库/Lucene 写失败才标 failed。
 */
class KnowledgeIndexServiceTest {

    private static final String CONTENT = """
            # 部署

            """ + "部署前先检查环境变量、数据库连接与磁盘余量，确认版本号一致后再执行发布脚本。".repeat(4) + """

            # 回滚

            """ + "回滚时先摘流量，再切换到上一个稳定版本，确认健康检查通过后再恢复流量。".repeat(4);

    private KnowledgeEntryRepository entryRepo;
    private KnowledgeChunkRepository chunkRepo;
    private KnowledgeSearchIndex searchIndex;
    private KnowledgeIndexService service;
    private KnowledgeEntryEntity entry;
    private final AtomicLong chunkSeq = new AtomicLong();

    @BeforeEach
    void setUp() {
        entryRepo = mock(KnowledgeEntryRepository.class);
        chunkRepo = mock(KnowledgeChunkRepository.class);
        searchIndex = mock(KnowledgeSearchIndex.class);
        KnowledgeProperties props = new KnowledgeProperties();
        props.getIndex().setChunkSize(160);
        props.getIndex().setChunkOverlap(20);
        service = new KnowledgeIndexService(entryRepo, chunkRepo,
                new KnowledgeIndexWriter(entryRepo, chunkRepo), searchIndex, props);

        entry = new KnowledgeEntryEntity();
        entry.setId(7L);
        entry.setKbId(3L);
        entry.setName("构建规范");
        entry.setDocType(KnowledgeEntryEntity.DOC_MAINT);
        entry.setStatus("active");
        entry.setContentMd(CONTENT);
        entry.setIndexStatus(KnowledgeEntryEntity.INDEX_PENDING);
        lenient().when(entryRepo.findById(7L)).thenReturn(Optional.of(entry));
        lenient().when(entryRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(chunkRepo.saveAll(anyList())).thenAnswer(inv -> {
            List<KnowledgeChunkEntity> list = inv.getArgument(0);
            list.forEach(c -> c.setId(chunkSeq.incrementAndGet()));
            return list;
        });
    }

    @Test
    void indexesStructuredChunksWithoutEmbeddingColumn() {
        service.indexEntry(7L);

        verify(chunkRepo).deleteByEntryId(7L);
        ArgumentCaptor<List<KnowledgeChunkEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(chunkRepo).saveAll(captor.capture());
        List<KnowledgeChunkEntity> chunks = captor.getValue();
        assertTrue(chunks.size() >= 2, "两个标题段落应切成多块");
        for (int i = 0; i < chunks.size(); i++) {
            KnowledgeChunkEntity c = chunks.get(i);
            assertEquals(3L, c.getKbId());
            assertEquals(7L, c.getEntryId());
            assertEquals(i, c.getChunkIndex());
            assertNull(c.getEmbedding(), "向量列自 CAP-84 起停写、CAP-116 起彻底无写入方");
            assertNotNull(c.getChunkHash());
            assertNotNull(c.getHeadingPath());
            assertEquals(c.getContent().length(), c.getTokenCount());
        }
        assertEquals(KnowledgeEntryEntity.INDEX_READY, entry.getIndexStatus());
        assertNull(entry.getIndexError());

        ArgumentCaptor<List<KnowledgeSearchIndex.Chunk>> luceneChunks = ArgumentCaptor.forClass(List.class);
        verify(searchIndex).upsert(any(), luceneChunks.capture());
        assertEquals(chunks.size(), luceneChunks.getValue().size(), "每个分块都要进 Lucene");
    }

    @Test
    void doesNotWriteLegacyLineageColumns() {
        // CAP-116：indexed_endpoint_id / indexed_model / indexed_dimensions 停写保留
        entry.setIndexedEndpointId(11L);
        entry.setIndexedModel("bge-m3");
        entry.setIndexedDimensions(1024);

        service.indexEntry(7L);

        assertEquals(11L, entry.getIndexedEndpointId(), "历史血缘值保留不动（防 rollback 丢数据），但不再重写");
        assertEquals(KnowledgeEntryEntity.INDEX_READY, entry.getIndexStatus());
    }

    @Test
    void luceneWriteFailureMarksFailed() {
        org.mockito.Mockito.doThrow(new IllegalStateException("index dir locked"))
                .when(searchIndex).upsert(any(), anyList());

        service.indexEntry(7L);

        assertEquals(KnowledgeEntryEntity.INDEX_FAILED, entry.getIndexStatus());
        assertTrue(entry.getIndexError().contains("locked"));
    }

    @Test
    void emptyContentMarksReadyAndClearsLuceneDocs() {
        entry.setContentMd("  ");

        service.indexEntry(7L);

        assertEquals(KnowledgeEntryEntity.INDEX_READY, entry.getIndexStatus());
        verify(chunkRepo).deleteByEntryId(7L);
        verify(chunkRepo, never()).saveAll(anyList());
        ArgumentCaptor<List<KnowledgeSearchIndex.Chunk>> chunks = ArgumentCaptor.forClass(List.class);
        verify(searchIndex).upsert(any(), chunks.capture());
        assertTrue(chunks.getValue().isEmpty(), "空正文要删掉旧 Lucene 文档");
    }

    @Test
    void sweepReindexesPendingAndLegacyDisabledEntries() {
        when(entryRepo.findByIndexStatusIn(anyList())).thenReturn(List.of(entry));

        service.sweepPending();

        ArgumentCaptor<List<String>> statuses = ArgumentCaptor.forClass(List.class);
        verify(entryRepo).findByIndexStatusIn(statuses.capture());
        assertTrue(statuses.getValue().contains(KnowledgeEntryEntity.INDEX_PENDING));
        assertTrue(statuses.getValue().contains(KnowledgeIndexService.LEGACY_INDEX_DISABLED),
                "CAP-116 前的历史 disabled 行也要一并清扫重排");
        assertEquals(KnowledgeEntryEntity.INDEX_READY, entry.getIndexStatus(), "清扫应索引存量条目");
        verify(searchIndex, atLeastOnce()).flush();
    }

    @Test
    void rebuildAllPagesByKeysetAndFlushes() {
        KnowledgeEntryEntity second = new KnowledgeEntryEntity();
        second.setId(8L);
        second.setKbId(3L);
        second.setName("第二篇");
        second.setStatus("active");
        second.setContentMd(CONTENT);
        when(entryRepo.findTop100ByKbIdAndIdGreaterThanOrderByIdAsc(3L, 0L))
                .thenReturn(List.of(entry, second));
        when(entryRepo.findById(8L)).thenReturn(Optional.of(second));

        service.rebuildAll(3L, null);

        verify(entryRepo).findTop100ByKbIdAndIdGreaterThanOrderByIdAsc(3L, 0L);
        verify(searchIndex).flush();
        assertEquals(KnowledgeEntryEntity.INDEX_READY, entry.getIndexStatus());
        assertEquals(KnowledgeEntryEntity.INDEX_READY, second.getIndexStatus());
    }
}
