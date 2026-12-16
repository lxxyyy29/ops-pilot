package com.opspilot.rag.retrieval;

import com.opspilot.common.enums.FaultDomain;
import com.opspilot.rag.embedding.EmbeddingClient;
import com.opspilot.rag.embedding.OpenAiCompatibleEmbeddingClient;
import com.opspilot.rag.ingest.OpsChineseTokenizer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL 16 + pgvector 中文混合检索引擎（对齐设计基线 §4.4）：
 * 1. 向量路：HNSW 余弦相似度召回 Top 20
 * 2. 全文路：Java OpsChineseTokenizer 分词 + PG GIN tsvector (ts_rank_cd) 召回 Top 20
 * 3. RRF 融合：Score(d) = 1/(60 + r_vec) + 1/(60 + r_fts) + 同域加权(+0.05) -> 经可插拔 Reranker 返回 Top K
 */
@Service
public class HybridSearchService {

    private static final int RECALL_TOP_N = 20;
    private static final double RRF_K = 60.0D;
    private static final double SAME_DOMAIN_BOOST = 0.05D;

    private final JdbcTemplate pgRagJdbcTemplate;
    private final OpsChineseTokenizer tokenizer;
    private final EmbeddingClient embeddingClient;
    private final Reranker reranker;

    public HybridSearchService(
            @Qualifier("pgRagJdbcTemplate") JdbcTemplate pgRagJdbcTemplate,
            OpsChineseTokenizer tokenizer,
            EmbeddingClient embeddingClient,
            Reranker reranker) {
        this.pgRagJdbcTemplate = pgRagJdbcTemplate;
        this.tokenizer = tokenizer;
        this.embeddingClient = embeddingClient;
        this.reranker = reranker;
    }

    public record SearchHit(
            long chunkId,
            long docId,
            String docTitle,
            String faultDomain,
            String headingPath,
            String content,
            Integer vectorRank,
            Double vectorScore,
            Integer ftsRank,
            Double ftsScore,
            double domainBoost,
            double rrfScore
    ) {
    }

    public record SearchResponse(
            String query,
            String segmentedQuery,
            String targetDomain,
            String embeddingMode,
            int vectorRecallCount,
            int ftsRecallCount,
            List<SearchHit> hits
    ) {
    }

    public SearchResponse hybridSearch(String query, FaultDomain targetDomain, int topK) {
        int safeTopK = Math.max(1, Math.min(topK, 20));
        if (query == null || query.isBlank()) {
            return new SearchResponse("", "", domainName(targetDomain), embeddingClient.providerMode(), 0, 0, List.of());
        }

        String tsQuery = tokenizer.buildSafeOrTsQuery(query);
        String segmentedQuery = tokenizer.segment(query);

        // 1. 向量路召回 Top 20（pgvector HNSW 余弦距离）
        List<RawCandidate> vecCandidates = recallByVector(query, RECALL_TOP_N);

        // 2. 中文全文路召回 Top 20（GIN tsvector + ts_rank_cd）
        List<RawCandidate> ftsCandidates = tsQuery.isBlank() ? List.of() : recallByFullText(tsQuery, RECALL_TOP_N);

        // 3. RRF 融合 + 同域软加权
        Map<Long, MutableHit> merged = new LinkedHashMap<>();
        for (int i = 0; i < vecCandidates.size(); i++) {
            RawCandidate c = vecCandidates.get(i);
            MutableHit hit = merged.computeIfAbsent(c.chunkId(), id -> new MutableHit(c));
            hit.vectorRank = i + 1;
            hit.vectorScore = c.score();
        }
        for (int i = 0; i < ftsCandidates.size(); i++) {
            RawCandidate c = ftsCandidates.get(i);
            MutableHit hit = merged.computeIfAbsent(c.chunkId(), id -> new MutableHit(c));
            hit.ftsRank = i + 1;
            hit.ftsScore = c.score();
        }

        String targetDomainStr = domainName(targetDomain);
        List<SearchHit> fused = new ArrayList<>(merged.size());
        for (MutableHit m : merged.values()) {
            double vecPart = m.vectorRank != null ? 1.0D / (RRF_K + m.vectorRank) : 0.0D;
            double ftsPart = m.ftsRank != null ? 1.0D / (RRF_K + m.ftsRank) : 0.0D;
            double boost = (targetDomain != null
                    && targetDomain != FaultDomain.UNKNOWN
                    && targetDomainStr.equalsIgnoreCase(m.base.faultDomain()))
                    ? SAME_DOMAIN_BOOST
                    : 0.0D;
            double rrf = vecPart + ftsPart + boost;

            fused.add(new SearchHit(
                    m.base.chunkId(),
                    m.base.docId(),
                    m.base.docTitle(),
                    m.base.faultDomain(),
                    m.base.headingPath(),
                    m.base.content(),
                    m.vectorRank,
                    m.vectorScore,
                    m.ftsRank,
                    m.ftsScore,
                    boost,
                    round6(rrf)
            ));
        }

        fused.sort(Comparator.comparingDouble(SearchHit::rrfScore).reversed());
        List<SearchHit> finalHits = reranker.rerank(query, fused, safeTopK);

        return new SearchResponse(
                query,
                segmentedQuery,
                targetDomainStr,
                embeddingClient.providerMode(),
                vecCandidates.size(),
                ftsCandidates.size(),
                finalHits
        );
    }

    /**
     * 纯向量基线检索（专用于离线评测对比 Pure Vector Recall@5 vs Hybrid RRF Recall@5）
     */
    public List<SearchHit> vectorOnlySearch(String query, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<RawCandidate> vecCandidates = recallByVector(query, Math.max(1, topK));
        List<SearchHit> hits = new ArrayList<>(vecCandidates.size());
        for (int i = 0; i < vecCandidates.size(); i++) {
            RawCandidate c = vecCandidates.get(i);
            hits.add(new SearchHit(
                    c.chunkId(), c.docId(), c.docTitle(), c.faultDomain(), c.headingPath(), c.content(),
                    i + 1, round6(c.score()), null, null, 0.0D, round6(c.score())
            ));
        }
        return hits;
    }

    private List<RawCandidate> recallByVector(String query, int limit) {
        float[] queryVec = embeddingClient.embed(query);
        String vecLiteral = OpenAiCompatibleEmbeddingClient.toPgVectorLiteral(queryVec);
        List<Map<String, Object>> rows = pgRagJdbcTemplate.queryForList(
                """
                SELECT c.id AS chunk_id,
                       c.doc_id,
                       d.doc_title,
                       c.fault_domain,
                       c.heading_path,
                       c.content,
                       (1 - (c.embedding <=> CAST(? AS vector))) AS score
                FROM ops_knowledge_chunk c
                JOIN ops_knowledge_doc d ON d.id = c.doc_id
                WHERE d.status = 'READY'
                  AND c.embedding IS NOT NULL
                ORDER BY c.embedding <=> CAST(? AS vector)
                LIMIT ?
                """,
                vecLiteral, vecLiteral, limit
        );
        return mapCandidates(rows);
    }

    private List<RawCandidate> recallByFullText(String tsQuery, int limit) {
        List<Map<String, Object>> rows = pgRagJdbcTemplate.queryForList(
                """
                SELECT c.id AS chunk_id,
                       c.doc_id,
                       d.doc_title,
                       c.fault_domain,
                       c.heading_path,
                       c.content,
                       ts_rank_cd(c.tsv, to_tsquery('simple', ?)) AS score
                FROM ops_knowledge_chunk c
                JOIN ops_knowledge_doc d ON d.id = c.doc_id
                WHERE d.status = 'READY'
                  AND c.tsv @@ to_tsquery('simple', ?)
                ORDER BY score DESC
                LIMIT ?
                """,
                tsQuery, tsQuery, limit
        );
        return mapCandidates(rows);
    }

    private List<RawCandidate> mapCandidates(List<Map<String, Object>> rows) {
        List<RawCandidate> result = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            result.add(new RawCandidate(
                    ((Number) r.get("chunk_id")).longValue(),
                    ((Number) r.get("doc_id")).longValue(),
                    String.valueOf(r.get("doc_title")),
                    String.valueOf(r.get("fault_domain")),
                    r.get("heading_path") != null ? String.valueOf(r.get("heading_path")) : "",
                    String.valueOf(r.get("content")),
                    r.get("score") instanceof Number n ? n.doubleValue() : 0.0D
            ));
        }
        return result;
    }

    private record RawCandidate(
            long chunkId,
            long docId,
            String docTitle,
            String faultDomain,
            String headingPath,
            String content,
            double score
    ) {
    }

    private static final class MutableHit {
        final RawCandidate base;
        Integer vectorRank;
        Double vectorScore;
        Integer ftsRank;
        Double ftsScore;

        MutableHit(RawCandidate base) {
            this.base = base;
        }
    }

    private static String domainName(FaultDomain domain) {
        return domain != null ? domain.name() : FaultDomain.UNKNOWN.name();
    }

    private static double round6(double v) {
        return Math.round(v * 1_000_000.0D) / 1_000_000.0D;
    }
}
