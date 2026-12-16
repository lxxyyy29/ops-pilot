package com.opspilot.rag.retrieval;

import com.opspilot.rag.retrieval.HybridSearchService.SearchHit;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 默认精排实现（按 RRF 融合分数截断返回 Top K）
 */
@Component
public class NoopReranker implements Reranker {

    @Override
    public List<SearchHit> rerank(String query, List<SearchHit> candidates, int topK) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        return candidates.stream().limit(Math.max(1, topK)).toList();
    }
}
