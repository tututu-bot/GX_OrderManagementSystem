package com.example.gx_ordersystem.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户偏好设置实体类
 * 对应数据库表: user_pref
 * 功能: 按「用户 + 配置键」保存用户自己的偏好，例如订单导出勾选了哪些字段
 *
 * 说明:
 * - (user_id, pref_key) 唯一，一个用户一个键只保留一条
 * - prefValue 存字符串，多值用逗号分隔
 */
@Data
@TableName("user_pref")
public class UserPref {

    /**
     * 设置ID，主键，自增
     * 数据库字段: id， INTEGER
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 用户ID，外键关联 sys_user 表
     * 数据库字段: user_id， INTEGER，NOT NULL
     */
    private Long userId;

    /**
     * 配置键
     * 数据库字段: pref_key， VARCHAR(50)，NOT NULL
     * 示例: order_export_columns
     */
    private String prefKey;

    /**
     * 配置值
     * 数据库字段: pref_value， VARCHAR(2000)
     * 示例: orderNo,customer,product,quantity,amount
     */
    private String prefValue;

    /**
     * 更新时间
     * 数据库字段: update_time， DATETIME
     */
    private LocalDateTime updateTime;
}
