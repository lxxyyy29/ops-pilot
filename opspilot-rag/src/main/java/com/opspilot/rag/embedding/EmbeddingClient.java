package com.opspilot.rag.embedding;

import java.util.List;

/**
 * 向量化抽象接口（固定输出 1024 维归一化向量，与 PG ops_knowledge_chunk.embedding VECTOR(1024) 严格对齐）
 */
public interface EmbeddingClient {

    float[] embed(String text);

    List<float[]> embedBatch(List<String> texts);

    String providerMode();
}
