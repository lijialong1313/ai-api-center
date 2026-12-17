package com.weacsoft.aiApiCenter.app.model;

import com.weacsoft.jaravel.vendor.database.BaseModel;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import gaarason.database.annotation.Column;
import gaarason.database.annotation.Primary;
import gaarason.database.annotation.Table;
import gaarason.database.appointment.OrderBy;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 系统设置项（需求 4：失败次数等阈值用 Setting 控制）。键值对存储。
 * <p>
 * 读取统一走 {@link com.weacsoft.aiApiCenter.app.service.SettingService}（带缓存），
 * 本模型只提供持久化与查询。
 */
@Repository
@Table(name = "settings")
public class Setting extends BaseModel<Setting, Long> {

    /** 健康检查：连续失败达到该次数后自动下线后端（需求 4） */
    public static final String KEY_GPU_FAIL_THRESHOLD = "gpu.health.fail_threshold";
    /** 健康检查：自动探测间隔（秒） */
    public static final String KEY_GPU_HEALTH_INTERVAL = "gpu.health.interval_seconds";

    @Primary
    @Column(name = "id")
    private Long id;

    @Column(name = "key")
    private String key;

    @Column(name = "value")
    private String value;

    @Column(name = "group")
    private String group;

    @Column(name = "description")
    private String description;

    @Column(name = "created_at", fill = TimestampFill.CreatedTimeStringFill.class)
    private String createdAt;

    @Column(name = "updated_at", fill = TimestampFill.UpdatedTimeStringFill.class)
    private String updatedAt;

    public static Setting self() {
        return BaseModel.self(Setting.class);
    }

    public static Setting findById(Long id) {
        if (id == null) {
            return null;
        }
        gaarason.database.contract.eloquent.Record<Setting, Long> record = Setting.self().find(id);
        return record == null ? null : record.toObject();
    }

    public static Setting findByKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        gaarason.database.contract.eloquent.Record<Setting, Long> record =
                Setting.self().newQuery().where("key", key).first();
        return record == null ? null : record.toObject();
    }

    public static List<Setting> all() {
        return Setting.self().newQuery()
                .orderBy("group", OrderBy.ASC)
                .orderBy("key", OrderBy.ASC)
                .get()
                .toObjectList();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getKey() { return key; }
    public void setKey(String key) { this.key = key; }
    public String getValue() { return value; }
    public void setValue(String value) { this.value = value; }
    public String getGroup() { return group; }
    public void setGroup(String group) { this.group = group; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }
    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }

    @Override
    public String toString() {
        return "Setting{id=" + id + ", key='" + key + "'}";
    }
}