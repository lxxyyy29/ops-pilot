package com.opspilot.rag.ingest;

import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.rag.embedding.EmbeddingClient;
import com.opspilot.rag.embedding.OpenAiCompatibleEmbeddingClient;
import com.opspilot.rag.ingest.SopMarkdownSplitter.MarkdownChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * SOP 文档入库服务（严格运行于独立 PostgreSQL 事务管理器 pgRagTransactionManager）：
 * 1. 计算 Markdown SHA-256 source_hash，依赖 PG UNIQUE 索引防重复入库
 * 2. 标题层级递归切块 -> OpsChineseTokenizer 运维专有词典分词 -> 批量生成 1024 维向量
 * 3. 单 PG 事务内原子写入 ops_knowledge_doc + ops_knowledge_chunk（由生成列自动建 tsvector + GIN + HNSW）
 */
@Service
public class SopIngestService {

    private static final Logger log = LoggerFactory.getLogger(SopIngestService.class);

    private final JdbcTemplate pgRagJdbcTemplate;
    private final SopMarkdownSplitter splitter;
    private final OpsChineseTokenizer tokenizer;
    private final EmbeddingClient embeddingClient;

    public SopIngestService(
            @Qualifier("pgRagJdbcTemplate") JdbcTemplate pgRagJdbcTemplate,
            SopMarkdownSplitter splitter,
            OpsChineseTokenizer tokenizer,
            EmbeddingClient embeddingClient) {
        this.pgRagJdbcTemplate = pgRagJdbcTemplate;
        this.splitter = splitter;
        this.tokenizer = tokenizer;
        this.embeddingClient = embeddingClient;
    }

    public record IngestResult(
            long docId,
            String docTitle,
            String faultDomain,
            String sourceHash,
            String status,
            int chunkCount,
            String embeddingMode
    ) {
    }

    public record KnowledgeDocSummary(
            long id,
            String docTitle,
            String faultDomain,
            String sourceHash,
            String status,
            int chunkCount,
            String createTime
    ) {
    }

    @Transactional(transactionManager = "pgRagTransactionManager", rollbackFor = Exception.class)
    public IngestResult ingestMarkdown(String docTitle, FaultDomain faultDomain, String markdownContent) {
        if (docTitle == null || docTitle.isBlank() || markdownContent == null || markdownContent.isBlank()) {
            throw new BizException(ErrorCode.SOP_INGEST_FAILED, "SOP 文档标题与正文不能为空");
        }

        String domain = faultDomain != null ? faultDomain.name() : FaultDomain.UNKNOWN.name();
        String sourceHash = sha256Hex(markdownContent.trim());

        Long docId;
        try {
            docId = pgRagJdbcTemplate.queryForObject(
                    """
                    INSERT INTO ops_knowledge_doc (doc_title, fault_domain, source_hash, status, chunk_count)
                    VALUES (?, ?, ?, 'PARSING', 0)
                    RETURNING id
                    """,
                    Long.class,
                    docTitle.trim(),
                    domain,
                    sourceHash
            );
        } catch (DuplicateKeyException ex) {
            throw new BizException(ErrorCode.SOP_DUPLICATE_UPLOAD,
                    "相同内容的 SOP 文档已入库（sourceHash=" + sourceHash.substring(0, 12) + "...）");
        }

        if (docId == null) {
            throw new BizException(ErrorCode.SOP_INGEST_FAILED, "写入 ops_knowledge_doc 未返回主键值");
        }

        List<MarkdownChunk> chunks = splitter.split(docTitle.trim(), markdownContent);
        if (chunks.isEmpty()) {
            throw new BizException(ErrorCode.SOP_INGEST_FAILED, "SOP 文档切块结果为空");
        }

        List<String> textsToEmbed = chunks.stream()
                .map(c -> c.headingPath() + "\n" + c.content())
                .toList();
        List<float[]> vectors = embeddingClient.embedBatch(textsToEmbed);

        for (int i = 0; i < chunks.size(); i++) {
            MarkdownChunk chunk = chunks.get(i);
            String segmented = tokenizer.segment(chunk.headingPath() + " " + chunk.content());
            String vecLiteral = OpenAiCompatibleEmbeddingClient.toPgVectorLiteral(vectors.get(i));

            pgRagJdbcTemplate.update(
                    """
                    INSERT INTO ops_knowledge_chunk
                        (doc_id, fault_domain, heading_path, chunk_index, content, content_segmented, embedding)
                    VALUES (?, ?, ?, ?, ?, ?, CAST(? AS vector))
                    """,
                    docId,
                    domain,
                    chunk.headingPath(),
                    chunk.chunkIndex(),
                    chunk.content(),
                    segmented,
                    vecLiteral
            );
        }

        pgRagJdbcTemplate.update(
                """
                UPDATE ops_knowledge_doc
                SET status = 'READY',
                    chunk_count = ?,
                    update_time = NOW()
                WHERE id = ?
                """,
                chunks.size(),
                docId
        );

        log.info("SOP 文档入库完成(PG): docId={}, title={}, domain={}, chunks={}, embedMode={}",
                docId, docTitle, domain, chunks.size(), embeddingClient.providerMode());

        return new IngestResult(
                docId, docTitle.trim(), domain, sourceHash, "READY", chunks.size(), embeddingClient.providerMode());
    }

    public List<KnowledgeDocSummary> listDocs(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        List<Map<String, Object>> rows = pgRagJdbcTemplate.queryForList(
                """
                SELECT id, doc_title, fault_domain, source_hash, status, chunk_count, create_time
                FROM ops_knowledge_doc
                ORDER BY id DESC
                LIMIT ?
                """,
                safeLimit
        );
        return rows.stream().map(r -> new KnowledgeDocSummary(
                ((Number) r.get("id")).longValue(),
                String.valueOf(r.get("doc_title")),
                String.valueOf(r.get("fault_domain")),
                String.valueOf(r.get("source_hash")),
                String.valueOf(r.get("status")),
                ((Number) r.get("chunk_count")).intValue(),
                String.valueOf(r.get("create_time"))
        )).toList();
    }

    public void deleteDocById(long docId) {
        pgRagJdbcTemplate.update("DELETE FROM ops_knowledge_doc WHERE id = ?", docId);
    }

    public static String sha256Hex(String content) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
