package com.example.gx_ordersystem.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.example.gx_ordersystem.entity.UserPref;
import com.example.gx_ordersystem.mapper.UserPrefMapper;
import com.example.gx_ordersystem.service.UserPrefService;
import org.springframework.stereotype.Service;

/**
 * 用户偏好设置业务逻辑层实现类
 * 继承 ServiceImpl<UserPrefMapper, UserPref>，自动注入 UserPrefMapper
 */
@Service
public class UserPrefServiceImpl extends ServiceImpl<UserPrefMapper, UserPref> implements UserPrefService {
}
