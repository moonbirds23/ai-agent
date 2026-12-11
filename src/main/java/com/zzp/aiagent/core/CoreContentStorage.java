package com.zzp.aiagent.core;

import com.zzp.aiagent.domain.storage.StoredObject;
import com.zzp.aiagent.manager.ObjectStorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.*;
import org.springframework.stereotype.Service;

/** Compatibility port for consumers; production object ownership is entirely in core. */
@Service @Primary @Profile("!test") @RequiredArgsConstructor
public class CoreContentStorage implements ObjectStorageService {
    private final CorePictureClient core;
    @Override public StoredObject upload(byte[] bytes,String key,String mime){throw new UnsupportedOperationException("Upload through core");}
    @Override public void delete(String key){throw new UnsupportedOperationException("Delete through core");}
    @Override public byte[] download(String key){return core.content(id(key));}
    @Override public String getUrl(String key){return "/api/v1/pictures/"+id(key)+"/content";}
    private Long id(String key){
        var match=java.util.regex.Pattern.compile("^gallery/[1-9][0-9]*/([1-9][0-9]*)/origin\\.[a-zA-Z0-9]+$").matcher(key);
        if(!match.matches())throw new IllegalArgumentException("Invalid core picture reference");
        return Long.valueOf(match.group(1));
    }
}
