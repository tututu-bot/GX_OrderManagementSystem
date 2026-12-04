package com.example.gx_ordersystem.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.gx_ordersystem.entity.UserPref;
import org.apache.ibatis.annotations.Mapper;

/**
 * 用户偏好设置数据访问层接口
 * 继承 BaseMapper<UserPref>，MyBatis-Plus 自动提供基础 CRUD 方法
 */
@Mapper
public interface UserPrefMapper extends BaseMapper<UserPref> {
}
