package com.zzp.aiagent.security;

import cn.dev33.satoken.stp.StpUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;

@Component
@Profile("!test")
public class CoreIdentityClient {
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final URI identityEndpoint;
    private final String internalToken;
    private final Duration refreshInterval;
    public CoreIdentityClient(ObjectMapper json, @Value("${CORE_BASE_URL:http://localhost:8123}") String coreUrl,
            @Value("${INTERNAL_SERVICE_TOKEN:}") String internalToken,
            @Value("${IDENTITY_REVALIDATION_INTERVAL_MS:1000}") long refreshIntervalMs) {
        this.json=json; this.identityEndpoint=URI.create(coreUrl+"/internal/v1/auth/identity"); this.internalToken=internalToken;
        this.refreshInterval=Duration.ofMillis(Math.max(0,refreshIntervalMs));
    }
    public VerifiedIdentity verify(String token) {
        if(token==null || token.isBlank()) throw new LoginFailure(401);
        if(internalToken.isBlank()) throw new LoginFailure(503);
        try {
            Object loginId=StpUtil.getLoginIdByToken(token);
            if(loginId==null) throw new LoginFailure(401);
            var request=HttpRequest.newBuilder(identityEndpoint).timeout(Duration.ofSeconds(5))
                    .header("Authorization","Bearer "+token).header("X-Internal-Token",internalToken).GET().build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()==401) throw new LoginFailure(401);
            if(response.statusCode()!=200) throw new LoginFailure(503);
            var body=json.readTree(response.body());
            if(body.path("code").asInt(-1)!=0) throw new LoginFailure(503);
            long userId=body.path("data").path("id").asLong(-1);
            if(userId<=0 || !String.valueOf(userId).equals(loginId.toString())) throw new LoginFailure(401);
            String role=body.path("data").path("role").asText("USER");
            return new VerifiedIdentity(userId,token,role,() -> verify(token),refreshInterval);
        } catch(LoginFailure failure) { throw failure; }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new LoginFailure(503); }
        catch(Exception failure) { throw new LoginFailure(503); }
    }
}
