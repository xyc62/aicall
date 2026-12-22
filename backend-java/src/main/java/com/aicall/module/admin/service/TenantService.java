package com.aicall.module.admin.service;

import com.aicall.module.admin.entity.SysTenant;
import com.aicall.module.admin.mapper.SysTenantMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class TenantService {
    private final SysTenantMapper tenantMapper;

    public TenantService(SysTenantMapper tenantMapper) {
        this.tenantMapper = tenantMapper;
    }

    @Cacheable(value = "sysTenants", key = "#id", unless = "#result == null")
    public SysTenant findByIdCached(Long id) {
        if (id == null) return null;
        return tenantMapper.selectById(id);
    }

    @CacheEvict(value = "sysTenants", key = "#id")
    public void evictTenant(Long id) {
        // cache evicted by annotation
    }

    public SysTenant findByCode(String code) {
        if (code == null || code.isBlank()) return null;
        return tenantMapper.selectOne(new LambdaQueryWrapper<SysTenant>()
                .eq(SysTenant::getCode, code.trim()));
    }

    public List<SysTenant> listAll() {
        return tenantMapper.selectList(new LambdaQueryWrapper<SysTenant>().orderByAsc(SysTenant::getId));
    }

    public Map<Long, SysTenant> mapAll() {
        Map<Long, SysTenant> map = new HashMap<>();
        for (SysTenant t : listAll()) {
            map.put(t.getId(), t);
        }
        return map;
    }

    public boolean isTenantActive(SysTenant tenant) {
        if (tenant == null) return false;
        if (!"active".equalsIgnoreCase(tenant.getStatus())) return false;
        if (tenant.getExpireAt() != null && tenant.getExpireAt().isBefore(LocalDateTime.now())) {
            return false;
        }
        return true;
    }

    public int getMaxConcurrency(Long tenantId) {
        SysTenant t = findByIdCached(tenantId);
        if (t == null || t.getMaxConcurrency() == null || t.getMaxConcurrency() <= 0) {
            return 50;
        }
        return t.getMaxConcurrency();
    }
}
