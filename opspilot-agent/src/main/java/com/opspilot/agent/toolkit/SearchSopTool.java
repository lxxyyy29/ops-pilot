package com.opspilot.agent.toolkit;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.rag.retrieval.HybridSearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

@Component
public class SearchSopTool {

    private static final Logger log = LoggerFactory.getLogger(SearchSopTool.class);

    private final HybridSearchService hybridSearchService;

    public SearchSopTool(HybridSearchService hybridSearchService) {
        this.hybridSearchService = hybridSearchService;
    }

    public ToolDefinition definition() {
        return new ToolDefinition(
                "SearchSop",
                "在排障知识库中搜索 SOP 和历史故障经验。参数: query(搜索词). 遇到未知故障时，建议首先使用此工具查询相关排障指南。",
                FaultDomain.UNKNOWN,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "query", Map.of("type", "string", "description", "要搜索的故障症状、关键词或异常信息。")
                        ),
                        "required", List.of("query")
                ),
                buildExecutor()
        );
    }

    private Function<JsonNode, Object> buildExecutor() {
        return argsNode -> {
            if (argsNode == null || !argsNode.has("query")) {
                return Map.of("error", "MISSING_PARAM", "message", "缺少必填参数 query");
            }
            String query = argsNode.get("query").asText();
            // 在实际调用中，拦截器或者上下文注入可以帮助我们获取 targetDomain，
            // 但 ToolDefinition executor 的签名只接收 argsNode，
            // 我们可以默认搜索 UNKNOWN（即跨域搜索），或者如果能从 AgentContext ThreadLocal 中取也可以，
            // 这里为了简单，搜索全量
            try {
                HybridSearchService.SearchResponse response = hybridSearchService.hybridSearch(query, FaultDomain.UNKNOWN, 3);
                
                List<Map<String, Object>> results = response.hits().stream().map(hit -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("docTitle", hit.docTitle());
                    map.put("heading", hit.headingPath());
                    map.put("content", hit.content());
                    return map;
                }).toList();
                
                return Map.of(
                        "query", query,
                        "matchCount", results.size(),
                        "results", results
                );
            } catch (Exception ex) {
                log.error("SearchSopTool 执行异常", ex);
                return Map.of("error", "SEARCH_FAILED", "message", ex.getMessage());
            }
        };
    }
}