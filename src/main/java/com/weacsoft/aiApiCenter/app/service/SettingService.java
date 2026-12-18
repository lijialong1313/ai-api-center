package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.jaravel.vendor.database.TimestampFill;
import com.weacsoft.aiApiCenter.app.model.Setting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 系统设置服务（需求 4：失败次数等阈值用 Setting 控制）。
 * <p>
 * 进程内缓存 {@code settings} 表的键值；写入后 {@link #invalidate()} 清缓存，
 * 读取方下一轮即见新值。带类型化读取方法（int 阈值、秒数间隔）与默认值兜底。
 */
@Service
public class SettingService {

    private static final Logger log = LoggerFactory.getLogger(SettingService.class);

    /** 默认：连续失败 3 次自动下线 */
    public static final int DEFAULT_GPU_FAIL_THRESHOLD = 3;
    /** 默认：自动健康检查间隔 60 秒 */
    public static final int DEFAULT_GPU_HEALTH_INTERVAL_SECONDS = 60;

    private final Map<String, String> cache = new ConcurrentHashMap<>();
    private volatile boolean loaded = false;

    /** 读取字符串设置（带默认值） */
    public synchronized String getString(String key, String defaultValue) {
        ensureLoaded();
        String v = cache.get(key);
        return (v == null || v.isBlank()) ? defaultValue : v;
    }

    /** 读取整数设置（解析失败退回默认值） */
    public synchronized int getInt(String key, int defaultValue) {
        String v = getString(key, null);
        if (v == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            log.warn("[setting] 设置 {} 值 '{}' 非整数，退回默认 {}", key, v, defaultValue);
            return defaultValue;
        }
    }

    /** 连续健康检查失败达到该次数后自动下线后端（需求 4） */
    public int gpuFailThreshold() {
        int t = getInt(Setting.KEY_GPU_FAIL_THRESHOLD, DEFAULT_GPU_FAIL_THRESHOLD);
        return t < 1 ? DEFAULT_GPU_FAIL_THRESHOLD : t;
    }

    /** 自动健康检查间隔（秒） */
    public int gpuHealthIntervalSeconds() {
        int s = getInt(Setting.KEY_GPU_HEALTH_INTERVAL, DEFAULT_GPU_HEALTH_INTERVAL_SECONDS);
        return s < 5 ? DEFAULT_GPU_HEALTH_INTERVAL_SECONDS : s;
    }

    /** 全部设置项（后台列表用） */
    public List<Setting> list() {
        return Setting.all();
    }

    /** 写入设置（upsert）；写后清缓存 */
    public synchronized Setting put(String key, String value, String group, String description) {
        Setting s = Setting.findByKey(key);
        if (s == null) {
            s = new Setting();
            s.setKey(key);
            s.setCreatedAt(TimestampFill.nowString());
        }
        s.setValue(value);
        if (group != null) {
            s.setGroup(group);
        }
        if (description != null) {
            s.setDescription(description);
        }
        s.setUpdatedAt(TimestampFill.nowString());
        Setting saved = s.save();
        // value 可空：ConcurrentHashMap 不接受 null，归一为空串（getString 对空串走默认值）
        cache.put(key, value == null ? "" : value);
        log.info("[setting] 写入设置: {}={}", key, value);
        return saved;
    }

    /** 删除设置 */
    public synchronized boolean delete(Long id) {
        Setting s = Setting.findById(id);
        if (s == null) {
            return false;
        }
        Setting.self().newQuery().where("id", id).delete();
        cache.remove(s.getKey());
        log.info("[setting] 删除设置: {}", s.getKey());
        return true;
    }

    /** 清缓存（下次读取回源） */
    public synchronized void invalidate() {
        cache.clear();
        loaded = false;
    }

    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        cache.clear();
        for (Setting s : Setting.all()) {
            // settings.value 列可空：NULL 值行使 ConcurrentHashMap.put 抛 NPE，且异常发生在
            // loaded=true 之前 → 每次读取都 NPE、缓存永不就绪、该服务瘫痪。NULL 归一为空串，
            // getString 对空串走默认值分支，语义不变。
            if (s.getKey() != null) {
                cache.put(s.getKey(), s.getValue() == null ? "" : s.getValue());
            }
        }
        loaded = true;
    }
}