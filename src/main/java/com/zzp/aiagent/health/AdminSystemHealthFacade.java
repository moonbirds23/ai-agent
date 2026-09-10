package com.zzp.aiagent.health;

import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class AdminSystemHealthFacade {
    private final PassiveDependencyHealthRegistry registry;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.boot.actuate.health.HealthEndpoint endpoint;

    public AdminSystemHealthFacade(PassiveDependencyHealthRegistry registry) {
        this.registry = registry;
    }

    /** Returns only the frozen, sanitized health fields. Authorization belongs to the admin controller. */
    public List<ComponentHealth> components() {
        java.util.ArrayList<ComponentHealth> values = new java.util.ArrayList<>(registry.snapshots());
        if(endpoint!=null){values.add(local("POSTGRESQL", "db"));values.add(local("REDIS", "redis"));}
        return java.util.List.copyOf(values);
    }

    public ComponentStatus aggregateStatus() {
        List<ComponentStatus> statuses = components().stream().map(ComponentHealth::status).toList();
        if (statuses.contains(ComponentStatus.DOWN)) return ComponentStatus.DOWN;
        if (statuses.contains(ComponentStatus.DEGRADED)) return ComponentStatus.DEGRADED;
        if (statuses.contains(ComponentStatus.UNKNOWN)) return ComponentStatus.UNKNOWN;
        return ComponentStatus.UP;
    }
    private ComponentHealth local(String component,String path){
        java.time.Instant now=java.time.Instant.now();
        if(endpoint==null)return new ComponentHealth(component,ComponentStatus.UNKNOWN,now,null,HealthErrorCategory.UNKNOWN,0);
        try{
            String code=endpoint.healthForPath(path).getStatus().getCode();
            ComponentStatus status="UP".equals(code)?ComponentStatus.UP:"DOWN".equals(code)||"OUT_OF_SERVICE".equals(code)?ComponentStatus.DOWN:ComponentStatus.UNKNOWN;
            return new ComponentHealth(component,status,now,status==ComponentStatus.UP?now:null,status==ComponentStatus.UP?null:HealthErrorCategory.UPSTREAM,0);
        }catch(RuntimeException failure){return new ComponentHealth(component,ComponentStatus.DOWN,now,null,HealthErrorCategory.CONNECTION,0);}
    }
}
