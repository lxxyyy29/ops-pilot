package com.opspilot.adapter;
import com.fasterxml.jackson.databind.*;
import com.opspilot.common.spi.*;
import org.springframework.stereotype.Component;
import java.util.*;
/** 健康探活适配器：兼容 Spring Actuator /health、k8s probe、通用 {status:UP/DOWN}，语言无关。 */
@Component public class HealthSignalAdapter implements SignalAdapter{
 private final ObjectMapper mapper; public HealthSignalAdapter(ObjectMapper m){mapper=m;}
 public String source(){return "health";}
 public List<UniversalSignal> parse(String payload){
  try{JsonNode n=mapper.readTree(payload);
   String status=text(n,"status","state","health");
   String service=text(n,"service","service.name","app","name");
   Map<String,String> attrs=new HashMap<>();
   if(n.has("components")) n.get("components").fields().forEachRemaining(e->attrs.put("component."+e.getKey(),e.getValue().path("status").asText("UNKNOWN")));
   boolean up=status!=null&&(status.equalsIgnoreCase("UP")||status.equalsIgnoreCase("ok")||status.equalsIgnoreCase("healthy"));
   return List.of(new UniversalSignal(source(),service==null?"unknown":service,up?"INFO":"ERROR",
    "health="+(status==null?"UNKNOWN":status),text(n,"timestamp","time"),attrs));
  }catch(Exception e){return List.of(new UniversalSignal(source(),"unknown","ERROR","health payload unparsable",null,Map.of()));}}
 static String text(JsonNode n,String...ks){for(String k:ks){JsonNode v=n.get(k);if(v!=null&&!v.isNull())return v.asText();}return null;}
}
