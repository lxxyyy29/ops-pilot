package com.opspilot.rag.retrieval;

import com.opspilot.rag.retrieval.HybridSearchService.SearchHit;

import java.util.List;

/**
 * 可插拔精排接口（默认 NoopReranker，后续可无痛接入 BGE-Reranker / Cohere Rerank）
 */
public interface Reranker {

    List<SearchHit> rerank(String query, List<SearchHit> candidates, int topK);
}
