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
   if(n.has("components")&&n.get("components").isObject()){
    n.get("components").fields().forEachRemaining(e->{
     JsonNode v=e.getValue();
     String st;
     if(v!=null&&v.isObject()){
      st=v.path("status").asText("UNKNOWN");
     }else if(v!=null&&v.isTextual()){
      st=v.asText("UNKNOWN");
     }else if(v!=null&&v.isBoolean()){
      st=v.asBoolean()?"UP":"DOWN";
     }else{
      st="UNKNOWN";
     }
     attrs.put("component."+e.getKey(),st.isBlank()?"UNKNOWN":st.trim());
    });
   }
   putArrayAttr(n,"down_components",attrs);
   putArrayAttr(n,"degraded_components",attrs);
   putArrayAttr(n,"active_faults",attrs);
   boolean up=status!=null&&(status.equalsIgnoreCase("UP")||status.equalsIgnoreCase("ok")||status.equalsIgnoreCase("healthy"));
   return List.of(new UniversalSignal(source(),service==null?"unknown":service,up?"INFO":"ERROR",
    "health="+(status==null?"UNKNOWN":status),text(n,"timestamp","time"),attrs));
  }catch(Exception e){return List.of(new UniversalSignal(source(),"unknown","ERROR","health payload unparsable",null,Map.of()));}}
 static void putArrayAttr(JsonNode n,String field,Map<String,String> attrs){
  JsonNode arr=n.get(field);
  if(arr!=null&&arr.isArray()&&!arr.isEmpty()){
   List<String> items=new ArrayList<>();
   arr.forEach(item->{if(item!=null&&item.isTextual()&&!item.asText().isBlank())items.add(item.asText().trim());});
   if(!items.isEmpty())attrs.put(field,String.join(",",items));
  }
 }
 static String text(JsonNode n,String...ks){for(String k:ks){JsonNode v=n.get(k);if(v!=null&&!v.isNull())return v.asText();}return null;}
}
