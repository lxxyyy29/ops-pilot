package com.opspilot.controller;

import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.model.Result;
import com.opspilot.rag.ingest.SopIngestService;
import com.opspilot.rag.ingest.SopIngestService.IngestResult;
import com.opspilot.rag.ingest.SopIngestService.KnowledgeDocSummary;
import com.opspilot.rag.retrieval.HybridSearchService;
import com.opspilot.rag.retrieval.HybridSearchService.SearchResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * RAG SOP 知识库上传与中文混合检索调试接口（PostgreSQL 16 + pgvector + GIN）
 */
@RestController
@RequestMapping("/api/kb")
public class KnowledgeBaseController {

    private final SopIngestService ingestService;
    private final HybridSearchService hybridSearchService;

    public KnowledgeBaseController(
            SopIngestService ingestService,
            HybridSearchService hybridSearchService) {
        this.ingestService = ingestService;
        this.hybridSearchService = hybridSearchService;
    }

    public record UploadSopRequest(
            @NotBlank(message = "docTitle 不能为空") String docTitle,
            FaultDomain faultDomain,
            @NotBlank(message = "markdownContent 不能为空") String markdownContent
    ) {
    }

    @PostMapping("/docs")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<IngestResult> uploadDoc(@Valid @RequestBody UploadSopRequest request) {
        return Result.ok(ingestService.ingestMarkdown(
                request.docTitle(),
                request.faultDomain() != null ? request.faultDomain() : FaultDomain.UNKNOWN,
                request.markdownContent()
        ));
    }

    @GetMapping("/docs")
    public Result<List<KnowledgeDocSummary>> listDocs(@RequestParam(defaultValue = "30") int limit) {
        return Result.ok(ingestService.listDocs(limit));
    }

    @GetMapping("/search")
    public Result<SearchResponse> search(
            @RequestParam String query,
            @RequestParam(required = false) FaultDomain domain,
            @RequestParam(defaultValue = "5") int topK) {
        return Result.ok(hybridSearchService.hybridSearch(query, domain, topK));
    }
}
