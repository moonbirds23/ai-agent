package com.zzp.aiagent.core;

import com.fasterxml.jackson.databind.*;
import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.exception.*;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.security.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Component @Profile("!test")
public class CorePictureClient {
    private final ObjectMapper json;private final URI base;private final String secret;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    public CorePictureClient(ObjectMapper json,@Value("${CORE_BASE_URL:http://localhost:8123}")String base,@Value("${INTERNAL_SERVICE_TOKEN:}")String secret){this.json=json;this.base=URI.create(base);this.secret=secret;}
    public JsonNode request(String path,String method,Object body){
        try{return response(send(path,method,body==null?new byte[0]:json.writeValueAsBytes(body),"application/json",null),1024*1024);}
        catch(BusinessException|LoginFailure error){throw error;}catch(Exception failure){throw unavailable();}
    }
    public List<GalleryPicture> authorize(List<Long> ids){
        if(ids==null || ids.isEmpty())return List.of();
        List<GalleryPicture> result=new ArrayList<>();
        for(int start=0;start<ids.size();start+=100){
            var data=request("/internal/v1/pictures/batch-authorize","POST",Map.of("pictureIds",ids.subList(start,Math.min(start+100,ids.size())),"operation","REFERENCE"));
            data.forEach(node->result.add(picture(node)));
        }
        return result;
    }
    public GalleryPicture get(Long id){return authorize(List.of(id)).stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));}
    public void requireSafeText(String content,String subjectRef,String key){
        JsonNode data;
        try{
            byte[] body=json.writeValueAsBytes(Map.of("scene","AI_PROMPT","subjectRef",subjectRef,
                    "content",content==null?"":content));
            data=response(send("/internal/v1/moderation/text","POST",body,"application/json",key),1024*1024);
        }catch(BusinessException|LoginFailure error){throw error;}catch(Exception failure){throw unavailable();}
        switch(data.path("decision").asText("ERROR")){
            case "PASS" -> { return; }
            case "REVIEW" -> throw new BusinessException(ErrorCode.CONTENT_REVIEW_REQUIRED);
            case "BLOCK" -> throw new BusinessException(ErrorCode.CONTENT_BLOCKED);
            default -> throw new BusinessException(ErrorCode.SAFETY_SERVICE_UNAVAILABLE);
        }
    }
    public void reportProfileStatus(Long pictureId,Long sourceVersion,String profileStatus,String vectorStatus){
        request("/internal/v1/pictures/"+pictureId+"/profile-status","POST",Map.of(
                "sourceVersion",sourceVersion,"profileStatus",profileStatus,"vectorStatus",vectorStatus));
    }
    /**
     * System-mode internal metadata read for asynchronous RabbitMQ consumers (no user Bearer token).
     */
    public GalleryPicture getSystemPictureMetadata(Long pictureId){
        try{
            var data=response(sendSystem("/internal/v1/system/pictures/"+pictureId+"/metadata","GET",new byte[0],"application/json"),1024*1024);
            return picture(data);
        }catch(BusinessException|LoginFailure error){throw error;}catch(Exception failure){throw unavailable();}
    }
    /**
     * System-mode internal image byte download for asynchronous RabbitMQ vision indexing.
     */
    public byte[] getSystemPictureContent(Long pictureId){
        try{
            var result=sendSystem("/internal/v1/system/pictures/"+pictureId+"/content","GET",new byte[0],"application/json");
            try(var input=result.body()){
                if(result.statusCode()==404)throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
                if(result.statusCode()==403)throw new BusinessException(ErrorCode.CONTENT_REVIEW_REQUIRED,"图片未通过安全审核");
                if(result.statusCode()!=200 || !result.headers().firstValue("Content-Type").orElse("").startsWith("image/"))
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
                byte[] bytes=input.readNBytes(20*1024*1024+1);
                ThrowUtils.throwIf(bytes.length>20*1024*1024,ErrorCode.IMAGE_TOO_LARGE);
                return bytes;
            }
        }catch(BusinessException|LoginFailure error){throw error;}catch(Exception failure){throw unavailable();}
    }
    /**
     * System-mode profile status callback after asynchronous RabbitMQ indexing.
     */
    public void reportSystemProfileStatus(Long pictureId,Long sourceVersion,String profileStatus,String vectorStatus){
        try{
            byte[] body=json.writeValueAsBytes(Map.of(
                    "sourceVersion",sourceVersion,"profileStatus",profileStatus,"vectorStatus",vectorStatus));
            response(sendSystem("/internal/v1/system/pictures/"+pictureId+"/profile-status","POST",body,"application/json"),1024*1024);
        }catch(BusinessException|LoginFailure error){throw error;}catch(Exception failure){throw unavailable();}
    }
    public byte[] content(Long id){
        try {
            var result=send("/internal/v1/pictures/"+id+"/content","GET",new byte[0],"application/json",null);
            try(var input=result.body()){
                if(result.statusCode()!=200 || !result.headers().firstValue("Content-Type").orElse("").startsWith("image/"))throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
                byte[] bytes=input.readNBytes(20*1024*1024+1);ThrowUtils.throwIf(bytes.length>20*1024*1024,ErrorCode.IMAGE_TOO_LARGE);return bytes;
            }
        }catch(BusinessException|LoginFailure error){throw error;}catch(Exception failure){throw unavailable();}
    }
    public GalleryPicture upload(byte[] bytes,String mime,String name,boolean generated,String key){
        return upload(bytes,mime,name,generated,key,Map.of());
    }
    public GalleryPicture upload(byte[] bytes,String mime,String name,boolean generated,String key,Map<String,String> provenance){
        String extension=switch(mime){case "image/png"->"png";case "image/jpeg"->"jpg";case "image/webp"->"webp";case "image/gif"->"gif";default->throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID);};
        ThrowUtils.throwIf(bytes.length>20*1024*1024 || bytes.length==0,ErrorCode.IMAGE_TOO_LARGE);
        String boundary="picture-"+UUID.randomUUID();
        try {
            var payload=new java.io.ByteArrayOutputStream();
            multipartField(payload,boundary,"name",name);
            if(generated && provenance!=null) for(var field:provenance.entrySet()) {
                if(field.getValue()!=null && !field.getValue().isBlank()) multipartField(payload,boundary,field.getKey(),field.getValue());
            }
            payload.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"picture."+extension+"\"\r\nContent-Type: "+mime+"\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            payload.write(bytes);payload.write(("\r\n--"+boundary+"--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] body=payload.toByteArray();String contentType="multipart/form-data; boundary="+boundary;
            if(!generated){var data=response(send("/api/v1/pictures","POST",body,contentType,key),1024*1024);return get(data.path("picture").path("id").asLong());}
            RuntimeException last=null;
            for(int attempt=0;attempt<2;attempt++){
                try{var data=response(send("/internal/v1/pictures/generated","POST",body,contentType,key),1024*1024);return get(data.asLong());}
                catch(BusinessException|LoginFailure failure){
                    last=failure;
                    Long recovered=generatedResult(key);if(recovered!=null)return get(recovered);
                    if(attempt==0)try{Thread.sleep(100);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw unavailable();}
                }
            }
            throw last;
        }catch(BusinessException|LoginFailure error){throw error;}catch(Exception failure){throw unavailable();}
    }
    public GalleryPicture uploadImported(byte[] bytes,String mime,String name,String provider,String assetId,String key){
        String extension=switch(mime){case "image/png"->"png";case "image/jpeg"->"jpg";case "image/webp"->"webp";case "image/gif"->"gif";default->throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID);};
        ThrowUtils.throwIf(bytes.length>10*1024*1024 || bytes.length==0,ErrorCode.IMAGE_TOO_LARGE);
        ThrowUtils.throwIf(name==null || name.contains("\r") || name.contains("\n") || provider==null || provider.contains("\r") || provider.contains("\n") || assetId==null || assetId.contains("\r") || assetId.contains("\n"),ErrorCode.PARAMS_ERROR);
        String boundary="picture-"+UUID.randomUUID();
        try{
            var payload=new java.io.ByteArrayOutputStream();
            multipartField(payload,boundary,"provider",provider);
            multipartField(payload,boundary,"assetId",assetId);
            multipartField(payload,boundary,"name",name);
            payload.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"picture."+extension+"\"\r\nContent-Type: "+mime+"\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            payload.write(bytes);payload.write(("\r\n--"+boundary+"--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var data=response(send("/internal/v1/pictures/imported","POST",payload.toByteArray(),"multipart/form-data; boundary="+boundary,key),1024*1024);
            return get(data.asLong());
        }catch(BusinessException|LoginFailure error){throw error;}catch(Exception failure){throw unavailable();}
    }
    private static void multipartField(java.io.ByteArrayOutputStream output,String boundary,String name,String value) throws java.io.IOException{
        output.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\""+name+"\"\r\n\r\n"+(value==null?"":value)+"\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private Long generatedResult(String key){
        try{
            var data=response(send("/internal/v1/pictures/generated/status","GET",new byte[0],"application/json",key),1024*1024);
            return "SUCCEEDED".equals(data.path("status").asText()) && data.path("pictureId").canConvertToLong()?data.path("pictureId").asLong():null;
        }catch(RuntimeException|java.io.IOException failure){return null;}
        catch(Exception failure){return null;}
    }
    public GalleryPicture picture(JsonNode node){try{return json.treeToValue(node,GalleryPicture.class);}catch(Exception e){throw unavailable();}}
    private HttpResponse<java.io.InputStream> send(String path,String method,byte[] bytes,String contentType,String key) throws Exception {
        UserExecutionContext.requireFreshUserId();var actor=UserExecutionContext.get();
        if(secret.isBlank())throw new LoginFailure(503);
        var builder=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(30))
                .header("Authorization","Bearer "+actor.token()).header("X-Internal-Token",secret)
                .header("X-Actor-User-Id",Long.toString(actor.userId())).header("Content-Type",contentType)
                .method(method,bytes.length==0?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(bytes));
        if(key!=null)builder.header("X-Idempotency-Key",key);
        injectTraceparent(builder);
        try{return http.send(builder.build(),HttpResponse.BodyHandlers.ofInputStream());}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw unavailable();}
    }
    private HttpResponse<java.io.InputStream> sendSystem(String path,String method,byte[] bytes,String contentType) throws Exception {
        if(secret.isBlank())throw new LoginFailure(503);
        var builder=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(30))
                .header("X-Internal-Token",secret)
                .header("X-System-Principal","ai-indexer")
                .header("Content-Type",contentType)
                .method(method,bytes.length==0?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(bytes));
        injectTraceparent(builder);
        try{return http.send(builder.build(),HttpResponse.BodyHandlers.ofInputStream());}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw unavailable();}
    }
    private static void injectTraceparent(HttpRequest.Builder builder){
        var ctx=io.opentelemetry.api.trace.Span.current().getSpanContext();
        if(ctx!=null && ctx.isValid()){
            String flags=ctx.isSampled()?"01":"00";
            builder.header("traceparent","00-"+ctx.getTraceId()+"-"+ctx.getSpanId()+"-"+flags);
        }
    }
    private JsonNode response(HttpResponse<java.io.InputStream> response,int limit) throws Exception {
        try(var input=response.body()){
            if(response.statusCode()==401)throw new LoginFailure(401);
            if(response.statusCode()!=200)throw unavailable();
            byte[] bytes=input.readNBytes(limit+1);if(bytes.length>limit)throw unavailable();
            var body=json.readTree(bytes);int code=body.path("code").asInt(-1);
            if(code==40400)throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            if(code==40900)throw new BusinessException(ErrorCode.CONFLICT_ERROR);
            if(code!=0)throw unavailable();return body.path("data");
        }
    }
    private BusinessException unavailable(){return new BusinessException(ErrorCode.SYSTEM_ERROR,"核心图片服务暂不可用");}
}
