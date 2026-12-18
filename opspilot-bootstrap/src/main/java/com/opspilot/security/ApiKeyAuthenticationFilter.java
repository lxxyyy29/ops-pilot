package com.opspilot.security;
import com.opspilot.alert.entity.*;
import com.opspilot.alert.mapper.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;import java.nio.charset.StandardCharsets;import java.security.MessageDigest;import java.util.*;
/** API Key 鉴权：X-OpsPilot-Api-Key 头，库中只存 SHA-256 哈希；命中写 SecurityContext 并落调用审计。 */
@Component public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {
 private final OpsApiKeyMapper keyMapper; private final OpsApiAuditMapper auditMapper;
 public ApiKeyAuthenticationFilter(OpsApiKeyMapper k,OpsApiAuditMapper a){keyMapper=k;auditMapper=a;}
 protected void doFilterInternal(HttpServletRequest req,HttpServletResponse resp,FilterChain chain) throws ServletException,IOException{
  long start=System.currentTimeMillis(); OpsApiKey key=null; String raw=req.getHeader("X-OpsPilot-Api-Key");
  if(raw!=null&&!raw.isBlank()&&SecurityContextHolder.getContext().getAuthentication()==null){
   try{key=keyMapper.selectEnabledByHash(sha256(raw.trim()));}catch(Exception ignored){}
   if(key!=null){String role=key.getRole()==null?"VIEWER":key.getRole();
    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("apikey:"+key.getKeyName(),null,List.of(new SimpleGrantedAuthority("ROLE_"+role))));
    try{keyMapper.touch(key.getId());}catch(Exception ignored){}}}
  try{chain.doFilter(req,resp);}finally{
   if(key!=null){try{OpsApiAudit a=new OpsApiAudit();a.setApiKeyId(key.getId());a.setPrincipal("apikey:"+key.getKeyName());
    a.setMethod(req.getMethod());a.setPath(req.getRequestURI());a.setStatusCode(resp.getStatus());a.setCostMs(System.currentTimeMillis()-start);auditMapper.insert(a);}catch(Exception ignored){}}}}
 static String sha256(String s){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
}
