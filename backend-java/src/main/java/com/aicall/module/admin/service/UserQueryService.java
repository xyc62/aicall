package com.aicall.module.admin.service;

import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

@Service
public class UserQueryService {
    private final SysUserMapper userMapper;

    public UserQueryService(SysUserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @Cacheable(value = "sysUsers", key = "#id", unless = "#result == null")
    public SysUser findByIdCached(Long id) {
        return userMapper.selectById(id);
    }

    @CacheEvict(value = "sysUsers", key = "#id")
    public void evictUser(Long id) {
        // cache evicted by annotation
    }

    public SysUser findByUsername(String username) {
        return userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, username));
    }

    public SysUser findByUsernameInTenant(Long tenantId, String username) {
        return userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getTenantId, tenantId)
                .eq(SysUser::getUsername, username));
    }

    public java.util.List<SysUser> findAllByUsername(String username) {
        return userMapper.selectList(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, username));
    }
}
