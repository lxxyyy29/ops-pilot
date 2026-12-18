package com.opspilot.controller;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.common.model.Result;
import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.service.SignalIngestService;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
/** 通用接入：POST /api/ingest/{source} 归一并落库进证据链，返回信号 ID 与指纹。 */
@RestController @RequestMapping("/api/ingest")
public class GenericIngestController {
 private final Map<String,SignalAdapter> adapters; private final SignalIngestService service;
 public GenericIngestController(List<SignalAdapter> adapters,SignalIngestService service){
  this.adapters=adapters.stream().collect(Collectors.toMap(SignalAdapter::source,Function.identity()));this.service=service;}
 public record IngestResult(int accepted,List<Long> signalIds,List<String> fingerprints,List<Long> ticketIds){}
 @PostMapping("/{source}")
 public Result<IngestResult> ingest(@PathVariable String source,@RequestBody String payload){
  SignalAdapter a=adapters.get(source);
  if(a==null) throw new IllegalArgumentException("不支持的接入格式: "+source+"，可用: "+adapters.keySet());
  List<OpsSignal> saved=service.persist(a.parse(payload));
  return Result.ok(new IngestResult(saved.size(),saved.stream().map(OpsSignal::getId).toList(),saved.stream().map(OpsSignal::getFingerprint).distinct().toList(),saved.stream().map(OpsSignal::getTicketId).filter(java.util.Objects::nonNull).distinct().toList()));}
 @GetMapping("/signals")
 public Result<List<OpsSignal>> recent(@RequestParam String service,@RequestParam(defaultValue="50") int limit){
  return Result.ok(service.recent(service,limit));}
}
